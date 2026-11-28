package com.aistudio.proxyhelper.termux

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.aistudio.proxyhelper.data.DEFAULT_PROXY_REPO_URL
import com.aistudio.proxyhelper.data.ProxySettings
import com.aistudio.proxyhelper.data.TermuxAction
import com.aistudio.proxyhelper.net.LogCollector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class TermuxDispatchResult { SentToTermux, DispatchFailed }

sealed class TermuxCommandOutcome {
    data class Exited(val exitCode: Int) : TermuxCommandOutcome()
    data object ExternalAppsDisabled : TermuxCommandOutcome()
    data class TermuxError(val err: Int, val message: String) : TermuxCommandOutcome()
    data object Unconfirmed : TermuxCommandOutcome()
}

data class TavernDispatchHandle(
    val dispatched: Boolean,
    val result: Deferred<TermuxCommandOutcome>? = null,
    val cancelWait: () -> Unit = {}
)

object TermuxBridge {

    const val TERMUX_PACKAGE = "com.termux"
    const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    private const val SERVICE_RUN_COMMAND = "com.termux.app.RunCommandService"
    private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
    private const val ACTION_TERMUX_CMD_RESULT = "com.aistudio.proxyhelper.ACTION_TERMUX_CMD_RESULT"
    private const val SCHEME_TERMUX_CMD = "aistudio-termux-cmd"
    private const val TAVERN_COMMAND_LABEL = "启动酒馆"

    private val TAVERN_START_SCRIPT = """
        umask 077
        command -v flock >/dev/null 2>&1 || exit 70
        state="${'$'}HOME/.local/state/aistudio-proxy-helper"
        mkdir -p -- "${'$'}state" || exit 70
        exec 9>"${'$'}state/tavern-start.lock" || exit 70
        flock -n -E 75 9
        lock_result=${'$'}?
        if [ "${'$'}lock_result" -eq 75 ]; then
            exit 75
        fi
        [ "${'$'}lock_result" -eq 0 ] || exit 70
        bash -c "${'$'}1" </dev/null >/dev/null 2>&1 9>&-
        result=${'$'}?
        [ "${'$'}result" -eq 0 ] || exit 71
    """.trimIndent()

    private val pendingCommandResults = ConcurrentHashMap<String, CompletableDeferred<TermuxCommandOutcome>>()
    private val receiverRegistered = AtomicBoolean(false)
    private val nextPendingCode = AtomicInteger(1000)

    private val commandResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.data?.schemeSpecificPart ?: return
            val deferred = pendingCommandResults.remove(id) ?: return
            val result = intent.getBundleExtra("result")
            val outcome = when {
                result == null -> TermuxCommandOutcome.Unconfirmed
                result.getInt("err", Activity.RESULT_OK) != Activity.RESULT_OK -> {
                    val err = result.getInt("err", Activity.RESULT_OK)
                    val errmsg = result.getString("errmsg").orEmpty()
                    if (errmsg.contains("allow-external-apps")) {
                        TermuxCommandOutcome.ExternalAppsDisabled
                    } else {
                        TermuxCommandOutcome.TermuxError(err, errmsg)
                    }
                }
                result.containsKey("exitCode") ->
                    TermuxCommandOutcome.Exited(result.getInt("exitCode"))
                else -> TermuxCommandOutcome.Unconfirmed
            }
            deferred.complete(outcome)
        }
    }

    private const val TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash"
    private const val TERMUX_HOME = "/data/data/com.termux/files/home"

    // 回传进行中的最新输出；退出时另外上传末段日志并保留业务进程的退出码。
    private const val PROGRESS_TEE =
        " >(last=-3; while IFS= read -r line; do " +
            "if (( SECONDS - last >= 3 )); then last=\$SECONDS; " +
            "printf '%s\\n' \"\$line\" | curl --noproxy '*' -s -m 2 --data-binary @- " +
            "http://127.0.0.1:8099/log >/dev/null; fi; done)"
    private fun captureOutput(command: String, progress: Boolean = false): String {
        val progressPipe = if (progress) PROGRESS_TEE else ""
        return "($command) 2>&1 | tee ~/.aistudio_last.log$progressPipe; rc=\${PIPESTATUS[0]}; " +
            "tail -c 65536 ~/.aistudio_last.log | curl --noproxy '*' -s -m 5 --data-binary @- " +
            "http://127.0.0.1:8099/log >/dev/null 2>&1; exit \"\$rc\""
    }

    private const val ENV_PROBE_BODY =
        "echo \"PY=\$(command -v python || echo MISSING)\"; " +
            "echo \"PYVER=\$(python -V 2>&1 || echo MISSING)\"; " +
            "echo \"UV=\$(command -v uv || echo MISSING)\""

    private const val TERMUX_APK_URL =
        "https://github.com/termux/termux-app/releases/download/v0.118.3/termux-app_v0.118.3%2Bgithub-debug_universal.apk"
    private const val MAINTAINED_BRANCH = "termux-server"
    private const val MAINTAINED_COMMIT = "ac9c16467a4ac46761a7bd12c664003c0de14657"
    private const val MAINTAINED_INSTALL_KEY = "aistudio.fixed-deploy"
    const val URL_AISTUDIO = "https://aistudio.google.com/"

    // 国内可访问的浏览器与扩展下载渠道
    const val URL_EDGE_ANDROID = "https://www.microsoft.com/zh-cn/edge/download"
    const val URL_COOKIE_EDITOR_EDGE =
        "https://microsoftedge.microsoft.com/addons/detail/cookieeditor/neaplmfkghagebokkhpjpoebhdledlfi?hl=zh-CN"
    const val URL_FIREFOX_ANDROID = "https://www.mozilla.org/zh-CN/firefox/android/"
    const val URL_FIREFOX_PLAY_STORE =
        "https://play.google.com/store/apps/details?id=org.mozilla.firefox"
    const val URL_FIREFOX_ARCHIVE = "https://archive.mozilla.org/pub/fenix/releases/"
    const val URL_COOKIE_EDITOR = "https://addons.mozilla.org/zh-CN/firefox/addon/cookie-editor/"
    // 安卓版火狐要从 AMO 的 android 专区进，桌面页在手机上只会给 .xpi 下载
    const val URL_COOKIE_EDITOR_FIREFOX_ANDROID =
        "https://addons.mozilla.org/zh-CN/android/addon/cookie-editor/"
    const val PACKAGE_EDGE = "com.microsoft.emmx"
    const val PACKAGE_EDGE_BETA = "com.microsoft.emmx.beta"
    const val PACKAGE_EDGE_CANARY = "com.microsoft.emmx.canary"
    const val PACKAGE_FIREFOX = "org.mozilla.firefox"
    const val PACKAGE_FIREFOX_BETA = "org.mozilla.firefox_beta"
    const val PACKAGE_FIREFOX_NIGHTLY = "org.mozilla.fenix"
    const val PACKAGE_FENNEC = "org.mozilla.fennec_fdroid"
    const val PACKAGE_LEMUR = "com.lemurbrowser.exts"

    /**
     * Build the command shared by Termux dispatch and manual copying.
     */
    fun buildCommand(action: TermuxAction, settings: ProxySettings, restoreRuntime: Boolean = false): String {
        val runtime = if (restoreRuntime) SilentKeepaliveCommands.AUTO_START + "; " else ""
        val dirExpr = normalizeDirExpr(settings.installDir)
        val repoUrl = settings.repoUrl.trim()
        val maintainedSource = repoUrl.trimEnd('/').removeSuffix(".git")
            .equals(DEFAULT_PROXY_REPO_URL.removeSuffix(".git"), ignoreCase = true)
        val repoQuoted = shellQuote(repoUrl)
        val maintainedRepo = shellQuote(DEFAULT_PROXY_REPO_URL)
        val maintainedRef = "refs/remotes/origin/$MAINTAINED_BRANCH"
        val port = settings.port.coerceIn(1024, 65535)
        val proxyFlag = settings.proxyUrl.trim().takeIf { it.isNotBlank() }?.let {
            " --proxy ${shellQuote(it)}"
        } ?: ""

        val envExports = buildEnvExports(settings, port)

        val isPinnedInstall = "git -C \"\$repo\" config --local --get $MAINTAINED_INSTALL_KEY >/dev/null 2>&1"
        val verifyPinnedInstall =
            "[ \"\$(git -C \"\$repo\" config --local --get remote.origin.url)\" = $maintainedRepo ] && " +
                "[ \"\$(git -C \"\$repo\" rev-parse --verify HEAD)\" = $MAINTAINED_COMMIT ] && " +
                "git -C \"\$repo\" merge-base --is-ancestor $MAINTAINED_COMMIT $maintainedRef"
        val verifyOrFail = "$verifyPinnedInstall || { echo '[部署] 维护版来源或提交核验失败' >&2; exit 1; }"

        val ensureRepoBlock = buildString {
            append("pkg update -y && pkg install -y git && ")
            append("repo=$dirExpr && ")
            append("while [ \"\${repo%/}\" != \"\$repo\" ] && [ \"\$repo\" != / ]; do repo=\${repo%/}; done && ")
            append("if [ -d \"\$repo/.git\" ]; then ")
            append("if $isPinnedInstall; then $verifyOrFail; ")
            append("else (git -C \"\$repo\" pull --ff-only || true); fi; ")
            append("else ")
            if (maintainedSource && action == TermuxAction.INSTALL_AND_START) {
                // 在目标目录旁完成检出和核验，再以不覆盖的方式放入正式目录。
                append("[ ! -e \"\$repo\" ] && [ ! -L \"\$repo\" ] || ")
                append("{ echo '[部署] 目标目录已存在，请使用原安装或选择新的安装目录' >&2; exit 1; }; ")
                append("(parent=\$(dirname -- \"\$repo\") && mkdir -p -- \"\$parent\" && ")
                append("stage=\$(mktemp -d -- \"\$parent/.aistudio-deploy.XXXXXXXX\") && ")
                append("trap 'rm -r -- \"\$stage\"' EXIT && ")
                append("git clone --single-branch --branch $MAINTAINED_BRANCH -- $maintainedRepo \"\$stage/repo\" && ")
                append("git -C \"\$stage/repo\" merge-base --is-ancestor $MAINTAINED_COMMIT $maintainedRef && ")
                append("git -C \"\$stage/repo\" checkout --detach $MAINTAINED_COMMIT && ")
                append("(repo=\"\$stage/repo\"; $verifyOrFail) && ")
                append("git -C \"\$stage/repo\" config --local $MAINTAINED_INSTALL_KEY true && ")
                append("mv -T -n -- \"\$stage/repo\" \"\$repo\" && [ ! -e \"\$stage/repo\" ]) || ")
                append("{ echo '[部署] 维护版下载、核验或放入目标目录失败' >&2; exit 1; }; ")
            } else if (maintainedSource) {
                append("echo '[部署] 首次安装维护版请使用一键部署反代' >&2; exit 1; ")
            } else {
                append("git clone -- $repoQuoted \"\$repo\" || exit 1; ")
            }
            append("fi && cd -- \"\$repo\"")
        }

        return when (action) {
            TermuxAction.ENABLE_EXTERNAL_APPS -> "(set -e; mkdir -p \"\$HOME/.termux\"; cfg=\"\$HOME/.termux/termux.properties\"; src=\"\$cfg\"; [ -f \"\$src\" ] || src=/dev/null; tmp=\$(mktemp \"\$HOME/.termux/termux.properties.XXXXXX\"); trap 'rm -f \"\$tmp\"' EXIT; awk '!/^[[:space:]]*allow-external-apps([[:space:]]*[:=]|[[:space:]]+|\$)/ { print } END { print \"allow-external-apps = true\" }' \"\$src\" > \"\$tmp\"; mv -f \"\$tmp\" \"\$cfg\"; termux-reload-settings)"

            TermuxAction.INSTALL_AND_START -> {
                "$runtime$envExports && $ensureRepoBlock && bash install.sh --start --port $port$proxyFlag"
            }

            TermuxAction.INSTALL_ONLY -> {
                "$envExports && $ensureRepoBlock && bash install.sh$proxyFlag"
            }

            TermuxAction.START_SERVICE -> {
                val stopBlock = buildStopByPortBlock(port)
                "[ -d $dirExpr ] || exit 1; $stopBlock; " +
                    "if [ \"\$_stop_ok\" -eq 1 ]; then sleep 1; fi; " +
                    buildProxyStartCoreBody(dirExpr, envExports, port, restoreRuntime)
            }

            TermuxAction.STOP_SERVICE -> {
                val stopBlock = buildStopByPortBlock(port)
                "$stopBlock; " +
                    "if [ \"\$_cleanup_failed\" -eq 1 ]; then " +
                    "curl -s -m 2 -X POST --data-binary '[停服] 执行失败：无法结束反代进程' http://127.0.0.1:8099/log >/dev/null 2>&1 || true; " +
                    "exit 1; " +
                    "else " +
                    "curl -s -m 2 -X POST --data-binary '[停服] 停止命令已执行完成' http://127.0.0.1:8099/log >/dev/null 2>&1 || true; " +
                    "fi"
            }

            TermuxAction.UPDATE_AND_REBUILD -> {
                "repo=$dirExpr; [ -d \"\$repo/.git\" ] && " +
                    "cd -- \"\$repo\" && $envExports && repo=. && " +
                    "if $isPinnedInstall; then $verifyOrFail; else git pull --ff-only; fi && " +
                    "bash install.sh --rebuild$proxyFlag"
            }
        }
    }

    /**
     * 按监听端口精确查找并结束进程；取不到端口 PID 时退回按可执行名精确匹配（pkill -x），
     * 避免使用会匹配到 bash -lc 自身命令行的 pkill -f / pgrep -f。
     */
    private fun buildStopByPortBlock(port: Int): String {
        val hexPort = "%04X".format(port)
        return "_pids=\"\"; " +
            "if command -v lsof >/dev/null 2>&1; then " +
            "_pids=\$(lsof -t -nP -iTCP:$port -sTCP:LISTEN 2>/dev/null || true); " +
            "fi; " +
            "if [ -z \"\$_pids\" ] && command -v fuser >/dev/null 2>&1; then " +
            "_pids=\$(fuser -n tcp $port 2>/dev/null || true); " +
            "fi; " +
            "if [ -z \"\$_pids\" ] && command -v ss >/dev/null 2>&1; then " +
            "_pids=\$(ss -ltnp \"sport = :$port\" 2>/dev/null | grep -o 'pid=[0-9]*' | cut -d= -f2 || true); " +
            "fi; " +
            "if [ -z \"\$_pids\" ] && [ -r /proc/net/tcp ]; then " +
            "_inodes=\$(awk 'FNR>1 && \$4==\"0A\" {split(\$2,a,\":\"); if (toupper(a[2])==\"$hexPort\") print \$10}' /proc/net/tcp /proc/net/tcp6 2>/dev/null | tr '\\n' '|' | sed 's/|\$//'); " +
            "if [ -n \"\$_inodes\" ]; then " +
            "for _p in /proc/[0-9]*; do " +
            "_pid=\${_p#/proc/}; " +
            "if ls -l \"\$_p/fd\" 2>/dev/null | grep -qE \"socket:\\[(\$_inodes)\\]\"; then " +
            "_pids=\"\$_pids \$_pid\"; " +
            "fi; " +
            "done; " +
            "fi; " +
            "fi; " +
            "_clean_pids=\"\"; " +
            "for _pid in \$_pids; do " +
            "case \"\$_pid\" in ''|*[!0-9]*) continue ;; esac; " +
            "if [ \"\$_pid\" != \"\$\$\" ] && [ \"\$_pid\" != \"\$PPID\" ]; then " +
            "_clean_pids=\"\$_clean_pids \$_pid\"; " +
            "fi; " +
            "done; " +
            "_stop_ok=0; _cleanup_failed=0; " +
            "if [ -n \"\$_clean_pids\" ]; then " +
            "for _pid in \$_clean_pids; do " +
            "if kill -0 \"\$_pid\" 2>/dev/null; then " +
            "if kill \"\$_pid\" 2>/dev/null; then _stop_ok=1; else _cleanup_failed=1; fi; " +
            "fi; " +
            "done; " +
            "pkill -x 'waa-signer' 2>/dev/null || true; " +
            "else " +
            "for _name in uvicorn waa-signer python python3 python3.11 python3.12 python3.13; do " +
            "if pgrep -x \"\$_name\" >/dev/null 2>&1; then " +
            "if pkill -x \"\$_name\" 2>/dev/null; then _stop_ok=1; else _cleanup_failed=1; fi; " +
            "fi; " +
            "done; " +
            "fi"
    }

    fun runInTermux(
        context: Context,
        action: TermuxAction,
        settings: ProxySettings,
        requestId: String = ""
    ): TermuxDispatchResult {
        val command = buildCommand(action, settings, restoreRuntime = true)

        val script = when (action) {
            TermuxAction.INSTALL_AND_START -> {
                val signal = "curl --noproxy '*' -s -m 3 http://127.0.0.1:8099/deploy/$requestId --data-binary"
                val captured = captureOutput(command, progress = true)
                "$signal started >/dev/null; ( $captured ); rc=\$?; " +
                    "$signal \"\$rc\" >/dev/null; exit \"\$rc\""
            }
            TermuxAction.START_SERVICE -> "( ${captureOutput(command)} ); rc=\$?; " +
                "if [ \"\$rc\" -ne 0 ]; then curl --noproxy '*' -s -m 3 --data-binary '[启动] 启动失败' " +
                "http://127.0.0.1:8099/log >/dev/null; fi; exit \"\$rc\""
            else -> command
        }

        return if (dispatchCommand(context, script, action.runInBackground)) {
            TermuxDispatchResult.SentToTermux
        } else {
            TermuxDispatchResult.DispatchFailed
        }
    }

    /**
     * 非破坏性反代启动路径：复用启动核心与 B03 保活注入，不执行按端口/进程名停服清理，
     * 并在后台执行以免抢占当前反代页。
     */
    fun startProxyWithoutStop(
        context: Context,
        settings: ProxySettings
    ): TermuxDispatchResult {
        val dirExpr = normalizeDirExpr(settings.installDir)
        val port = settings.port.coerceIn(1024, 65535)
        val envExports = buildEnvExports(settings, port)
        val core = "[ -d $dirExpr ] || exit 1; " +
            buildProxyStartCoreBody(dirExpr, envExports, port, restoreRuntime = true)
        val script = "( ${captureOutput(core)} ); rc=\$?; " +
            "if [ \"\$rc\" -ne 0 ]; then curl --noproxy '*' -s -m 3 --data-binary '[启动] 启动失败' " +
            "http://127.0.0.1:8099/log >/dev/null; fi; exit \"\$rc\""
        return if (dispatchCommand(context, script, background = true)) {
            TermuxDispatchResult.SentToTermux
        } else {
            TermuxDispatchResult.DispatchFailed
        }
    }

    private fun buildEnvExports(settings: ProxySettings, port: Int): String = buildList {
        settings.proxyUrl.trim().takeIf { it.isNotBlank() }?.let {
            val q = shellQuote(it)
            add("export AISTUDIO_PROXY=$q")
            add("export HTTP_PROXY=$q")
            add("export HTTPS_PROXY=$q")
        }
        settings.webPassword.trim().takeIf { it.isNotBlank() }?.let {
            add("export AISTUDIO_WEB_PASSWORD=${shellQuote(it)}")
        }
        add("export AISTUDIO_PORT=$port")
    }.joinToString(" && ")

    private fun buildProxyStartCoreBody(
        dirExpr: String,
        envExports: String,
        port: Int,
        restoreRuntime: Boolean
    ): String {
        val runtime = if (restoreRuntime) SilentKeepaliveCommands.AUTO_START + "; " else ""
        return "${runtime}cd $dirExpr && $envExports && bash start.sh --port $port"
    }

    fun copyAndOpenTermux(
        context: Context,
        action: TermuxAction,
        settings: ProxySettings
    ): Boolean {
        val command = buildCommand(action, settings)
        copyToClipboard(context, action.title, command)
        return openTermux(context)
    }

    fun downloadTermux(context: Context) {
        if (!openUrl(context, TERMUX_APK_URL)) {
            Toast.makeText(context, "无法打开下载链接，请检查是否安装浏览器。", Toast.LENGTH_LONG).show()
        }
    }

    fun copyToClipboard(context: Context, label: String, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun readFromClipboard(context: Context): String {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ""
        val clip = clipboard.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return clip.getItemAt(0).coerceToText(context)?.toString() ?: ""
    }

    fun openTermux(context: Context): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE)
            ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(launchIntent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 打开系统默认浏览器；返回是否真的拉起了 Activity（失败不抛异常，交给调用方给提示）。 */
    fun openUrl(context: Context, url: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            LogCollector.append("[浏览器] 打开 $url 失败：${e.javaClass.simpleName} ${e.message ?: ""}")
            false
        }
    }

    /** 先解析一次，确认这个包真的能打开该 URL，避免 startActivity 静默失败后无声回退。 */
    fun canOpenUrl(context: Context, url: String, packageName: String? = null): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            packageName?.takeIf { it.isNotBlank() }?.let { setPackage(it) }
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(0)
                ).isNotEmpty()
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
            }
        }.getOrDefault(false)
    }

    /** 指定用某个浏览器打开链接（如 Edge / 火狐），避免被系统默认浏览器截走；失败则回退系统默认打开。 */
    fun openUrlInPackage(context: Context, url: String, packageName: String?): Boolean {
        if (!packageName.isNullOrBlank()) {
            if (canOpenUrl(context, url, packageName)) {
                val targeted = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = runCatching { context.startActivity(targeted) }.isSuccess
                if (ok) return true
                LogCollector.append("[浏览器] 定向打开 $packageName 失败，回退默认浏览器")
            } else {
                LogCollector.append("[浏览器] $packageName 无法解析 $url，回退默认浏览器")
            }
        }
        openUrl(context, url)
        return false
    }

    /** 执行任意 shell 命令（供 AI 助手排障使用），输出会回传到 App 日志。 */
    fun runRawCommand(context: Context, command: String): Boolean {
        if (command.isBlank()) return false
        return dispatchCommand(context, captureOutput(command), background = true)
    }

    /** 发一次环境探测；返回带回调句柄，既支持 B01 日志回传也可快速识别 allow-external-apps 拒绝。 */
    fun runEnvProbeWithStatus(context: Context, requestId: String): TavernDispatchHandle {
        val wrapped = "($ENV_PROBE_BODY) | curl --noproxy '*' -fsS -m 4 --data-binary @- " +
            "http://127.0.0.1:8099/probe/$requestId"
        return dispatchTrackedBackgroundCommand(
            context = context,
            arguments = arrayOf("-lc", wrapped),
            requestId = requestId,
            label = null
        )
    }

    fun dispatchTavernStart(
        context: Context,
        commandSnapshot: String,
        requestId: String
    ): TavernDispatchHandle {
        return dispatchTrackedBackgroundCommand(
            context = context,
            arguments = arrayOf("-c", TAVERN_START_SCRIPT, "b04-tavern", commandSnapshot),
            requestId = requestId,
            label = TAVERN_COMMAND_LABEL
        )
    }

    private fun dispatchTrackedBackgroundCommand(
        context: Context,
        arguments: Array<String>,
        requestId: String,
        label: String?
    ): TavernDispatchHandle {
        val app = context.applicationContext
        ensureCommandResultReceiverRegistered(app)
        val deferred = CompletableDeferred<TermuxCommandOutcome>()
        pendingCommandResults[requestId] = deferred
        val resultIntent = Intent(ACTION_TERMUX_CMD_RESULT).apply {
            setPackage(app.packageName)
            data = Uri.fromParts(SCHEME_TERMUX_CMD, requestId, null)
        }
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(
            app,
            nextPendingCode.getAndIncrement(),
            resultIntent,
            PendingIntent.FLAG_ONE_SHOT or mutable
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, SERVICE_RUN_COMMAND)
            putExtra(EXTRA_COMMAND_PATH, TERMUX_BASH)
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TERMUX_HOME)
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_SESSION_ACTION, "2")
            if (label != null) putExtra(EXTRA_COMMAND_LABEL, label)
            putExtra(EXTRA_PENDING_INTENT, callback)
        }
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent)
            else app.startService(intent)
        }.getOrNull() != null
        if (!started) {
            pendingCommandResults.remove(requestId)
            callback.cancel()
            return TavernDispatchHandle(dispatched = false)
        }
        return TavernDispatchHandle(
            dispatched = true,
            result = deferred,
            cancelWait = {
                pendingCommandResults.remove(requestId)
                callback.cancel()
            }
        )
    }

    private fun ensureCommandResultReceiverRegistered(app: Context) {
        if (receiverRegistered.compareAndSet(false, true)) {
            val filter = IntentFilter(ACTION_TERMUX_CMD_RESULT).apply {
                addDataScheme(SCHEME_TERMUX_CMD)
            }
            ContextCompat.registerReceiver(
                app,
                commandResultReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }
    }

    suspend fun runRuntimeCommand(context: Context, script: String, timeoutMillis: Long): TermuxRuntimeResult {
        if (context.checkSelfPermission(PERMISSION_RUN_COMMAND) != PackageManager.PERMISSION_GRANTED) {
            return TermuxRuntimeResult(accessUnavailable = true)
        }
        val requestId = UUID.randomUUID().toString()
        val result = CompletableDeferred<TermuxRuntimeResult>()
        val intent = Intent(context, TermuxResultReceiver::class.java).apply {
            data = Uri.fromParts("aistudio-runtime", requestId, null)
        }
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_ONE_SHOT or mutable)
        TermuxResultReceiver.pending[requestId] = result
        try {
            if (!dispatchCommand(context, script, background = true, callback = callback)) {
                return TermuxRuntimeResult(accessUnavailable = true)
            }
            return withTimeoutOrNull(timeoutMillis) { result.await() } ?: TermuxRuntimeResult()
        } finally {
            TermuxResultReceiver.pending.remove(requestId)
            callback.cancel()
        }
    }

    private fun dispatchCommand(
        context: Context,
        script: String,
        background: Boolean,
        callback: PendingIntent? = null
    ): Boolean {
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, SERVICE_RUN_COMMAND)
            putExtra(EXTRA_COMMAND_PATH, TERMUX_BASH)
            val arguments = if (callback == null) arrayOf("-lc", script)
            else arrayOf("--noprofile", "--norc", "-c", script)
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TERMUX_HOME)
            putExtra(EXTRA_BACKGROUND, background)
            putExtra(EXTRA_SESSION_ACTION, if (background) "2" else "0")
            callback?.let { putExtra(EXTRA_PENDING_INTENT, it) }
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }.getOrNull() != null
    }

    /** 尝试直接打开指定包名的 App（如已安装的火狐）。 */
    fun launchPackage(context: Context, packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun normalizeDirExpr(raw: String): String {
        val trimmed = raw.trim().ifBlank { "\$HOME/aistudio-api" }
        return when {
            trimmed == "~" -> "\"\$HOME\""
            trimmed == "\$HOME" -> "\"\$HOME\""
            trimmed.startsWith("~/") || trimmed.startsWith("\$HOME/") ->
                "\"\$HOME\"/" + shellQuote(trimmed.substringAfter('/'))
            else -> shellQuote(trimmed)
        }
    }

    private fun shellQuote(value: String): String {
        return "'${value.replace("'", "'\"'\"'")}'"
    }
}
