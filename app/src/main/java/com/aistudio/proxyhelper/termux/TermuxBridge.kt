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
import com.aistudio.proxyhelper.data.RuntimeAction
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

enum class TermuxDependencyCommand(val shellCommand: String) {
    UPDATE("pkg update -y && pkg upgrade -y"),
    PYTHON("pkg install -y python"),
    UV("pkg install -y uv")
}

sealed class TermuxCommandOutcome {
    data class Exited(val exitCode: Int) : TermuxCommandOutcome()
    data object ExternalAppsDisabled : TermuxCommandOutcome()
    data class TermuxError(val err: Int, val message: String) : TermuxCommandOutcome()
    data object Unconfirmed : TermuxCommandOutcome()
}

data class TermuxDispatchHandle(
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

    private val pendingCommandResults = ConcurrentHashMap<String, CompletableDeferred<TermuxCommandOutcome>>()
    private val receiverRegistered = AtomicBoolean(false)
    private val nextPendingCode = AtomicInteger(1000)

    private val commandResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.data?.schemeSpecificPart ?: return
            val deferred = pendingCommandResults.remove(id) ?: return
            val result = intent.getBundleExtra("result")
            @Suppress("DEPRECATION")
            val exitCode = result?.get("exitCode") as? Int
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
                exitCode != null -> TermuxCommandOutcome.Exited(exitCode)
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
    private fun captureOutput(
        command: String,
        progress: Boolean = false,
        operationId: String = "",
        privateDiagnostics: Boolean = false
    ): String {
        val progressPipe = if (progress) PROGRESS_TEE else ""
        val operationUrl = "http://127.0.0.1:8099/operation/$operationId"
        val diagnosticTail = if (privateDiagnostics) "tail -c 8192 | " else ""
        val summaryPipe = if (operationId.isEmpty()) "" else
            " >(exec >/dev/null 2>&1; declare -A seen; $diagnosticTail" +
                "while IFS= read -r -n 1024 line || [ -n \"\$line\" ]; do " +
                "case \"\${line,,}\" in " +
                "*'[停服] 无法确认'*) key=target ;; " +
                "*'permission denied'*|*'operation not permitted'*|*'权限不足'*) key=permission ;; " +
                "*'address already in use'*) key=port ;; " +
                "*'no such file'*|*'command not found'*) key=missing ;; " +
                "*'connection refused'*|*'could not resolve'*|*'timed out'*) key=network ;; " +
                "*'[start]'*) key=start ;; *'could not get lock'*|*'unable to acquire'*|*error*|*failed*|*失败*) key=error ;; *) continue ;; esac; " +
                "if [ -z \"\${seen[\$key]}\" ]; then seen[\$key]=1; " +
                "curl --noproxy '*' -s -m 2 --data-binary \"\$key\" '$operationUrl/line' >/dev/null 2>&1; " +
                "fi; done)"
        val exitReport = if (operationId.isEmpty()) "" else
            "curl --noproxy '*' -s -m 3 --data-binary \"\$rc\" '$operationUrl/exit' >/dev/null 2>&1; "
        if (privateDiagnostics) {
            // Keep the Termux callback payload on stdout.
            return "($command) 2> ${summaryPipe.trimStart()}; rc=\$?; " + exitReport + "exit \"\$rc\""
        }
        val generalLog = " >(tail -c 65536 | { payload=\$(cat); printf '%s\\n' \"\$payload\" | curl --noproxy '*' -s -m 5 --data-binary @- " +
            "http://127.0.0.1:8099/log >/dev/null 2>&1; })"
        return "($command) 2>&1 | tee$generalLog$progressPipe$summaryPipe; rc=\${PIPESTATUS[0]}; " +
            exitReport + "exit \"\$rc\""
    }

    private const val ENV_PROBE_BODY =
        "if python3 -c 'import sys; sys.exit(sys.version_info < (3, 11))' >/dev/null 2>&1; " +
            "then echo PY=OK; else echo PY=MISSING; fi; " +
            "if uv --version >/dev/null 2>&1; then echo UV=OK; else echo UV=MISSING; fi"

    private const val TERMUX_APK_URL =
        "https://github.com/termux/termux-app/releases/download/v0.118.3/termux-app_v0.118.3%2Bgithub-debug_universal.apk"
    private const val MAINTAINED_BRANCH = "termux-server"
    private const val LEGACY_MAINTAINED_COMMIT = "ac9c16467a4ac46761a7bd12c664003c0de14657"
    private const val PREVIOUS_MAINTAINED_COMMIT = "c1d48a2e24c3927daa2b780675aabdb904fd347c"
    private const val MAINTAINED_COMMIT = "9df51310a8dcd0f616153ec99e97e3db7536287e"
    private const val MAINTAINED_INSTALL_KEY = "aistudio.fixed-deploy"

    /**
     * Build the command shared by Termux dispatch and manual copying.
     */
    fun buildCommand(
        action: TermuxAction,
        settings: ProxySettings,
        restoreRuntime: Boolean = false,
        restart: Boolean = false
    ): String {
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

        val advancePinnedInstall =
            "_maintained_head=\$(git -C \"\$repo\" rev-parse --verify HEAD) && " +
                "if [ \"\$_maintained_head\" = $PREVIOUS_MAINTAINED_COMMIT ] || " +
                "[ \"\$_maintained_head\" = $LEGACY_MAINTAINED_COMMIT ]; then " +
                "[ \"\$(git -C \"\$repo\" config --local --get remote.origin.url)\" = $maintainedRepo ] && " +
                "git -C \"\$repo\" diff --no-ext-diff --quiet -- && " +
                "git -C \"\$repo\" diff --no-ext-diff --cached --quiet -- && " +
                "git -C \"\$repo\" fetch --no-tags origin refs/heads/$MAINTAINED_BRANCH:$maintainedRef && " +
                "git -C \"\$repo\" merge-base --is-ancestor \"\$_maintained_head\" $MAINTAINED_COMMIT && " +
                "git -C \"\$repo\" merge-base --is-ancestor $MAINTAINED_COMMIT $maintainedRef && " +
                "git -C \"\$repo\" checkout --detach --no-overwrite-ignore $MAINTAINED_COMMIT || " +
                "{ echo '[部署] 维护版接续失败，请检查仓库来源、提交及本地改动' >&2; exit 1; }; fi"
        val preparePinnedInstall = "$advancePinnedInstall; $verifyOrFail"

        val ensureRepoBlock = buildString {
            append("pkg update -y && pkg install -y git && ")
            append("repo=$dirExpr && ")
            append("while [ \"\${repo%/}\" != \"\$repo\" ] && [ \"\$repo\" != / ]; do repo=\${repo%/}; done && ")
            append("if [ -d \"\$repo/.git\" ]; then ")
            append("if $isPinnedInstall; then $preparePinnedInstall; ")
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
                val stop = if (restart) buildStopByPortBlock(port, ".") + "; " +
                    "python3 -c " + shellQuote(
                        "import errno, socket, time\n" +
                            "for _ in range(20):\n" +
                            "    with socket.socket() as sock:\n" +
                            "        sock.settimeout(0.2)\n" +
                            "        if sock.connect_ex(('127.0.0.1', $port)) == errno.ECONNREFUSED:\n" +
                            "            raise SystemExit(0)\n" +
                            "    time.sleep(0.2)\n" +
                            "raise SystemExit(1)"
                    ) + " || exit 1; " else ""
                val core = buildProxyStartCoreBody(envExports, port, restoreRuntime)
                "(cd -- $dirExpr 2>/dev/null || { " +
                    "echo '找不到反代安装目录。请检查『安装目录』设置。' >&2; exit 66; }; " +
                    "$stop$core)"
            }

            TermuxAction.STOP_SERVICE -> buildStopByPortBlock(port, dirExpr)

            TermuxAction.UPDATE_AND_REBUILD -> {
                "repo=$dirExpr; [ -d \"\$repo/.git\" ] && " +
                    "cd -- \"\$repo\" && $envExports && repo=. && " +
                    "if $isPinnedInstall; then $preparePinnedInstall; else git pull --ff-only; fi && " +
                    "bash install.sh --rebuild$proxyFlag"
            }
        }
    }

    private fun buildStopByPortBlock(port: Int, dirExpr: String): String {
        val hexPort = "%04X".format(port)
        return """
            _stop_unknown() { echo '[停服] 无法确认当前监听进程，请检查后重试。'; exit 78; }
            _listeners() {
                if command -v lsof >/dev/null 2>&1; then
                    lsof -t -nP -iTCP:$port -sTCP:LISTEN 2>/dev/null
                fi
                if command -v ss >/dev/null 2>&1; then
                    ss -H -ltnp 'sport = :$port' 2>/dev/null | grep -oE 'pid=[0-9]+' | cut -d= -f2
                fi
                _inodes=${'$'}(awk 'FNR>1 && ${'$'}4=="0A" {split(${'$'}2,a,":"); if (toupper(a[2])=="$hexPort" && ${'$'}10!="0") print ${'$'}10}' /proc/net/tcp /proc/net/tcp6 2>/dev/null)
                if [ -n "${'$'}_inodes" ]; then
                    for _proc in /proc/[0-9]*; do
                        for _fd in "${'$'}_proc"/fd/*; do
                            _link=${'$'}(readlink -- "${'$'}_fd" 2>/dev/null) || continue
                            for _inode in ${'$'}_inodes; do
                                if [ "${'$'}_link" = "socket:[${'$'}_inode]" ]; then
                                    printf '%s\n' "${'$'}{_proc#/proc/}"
                                    break 2
                                fi
                            done
                        done
                    done
                fi
            }
            _repo=${'$'}(cd $dirExpr && pwd -P) || _stop_unknown
            [ -f "${'$'}_repo/main.py" ] && [ -x "${'$'}_repo/.venv/bin/python" ] || _stop_unknown
            _pid=${'$'}(_listeners | sort -u)
            case "${'$'}_pid" in ''|*[!0-9]*) _stop_unknown ;; esac
            _stat=${'$'}(cat "/proc/${'$'}_pid/stat" 2>/dev/null) || _stop_unknown
            [ "${'$'}(readlink "/proc/${'$'}_pid/cwd" 2>/dev/null)" = "${'$'}_repo" ] || _stop_unknown
            _exe=${'$'}(readlink -f "/proc/${'$'}_pid/exe" 2>/dev/null) || _stop_unknown
            _expected_exe=${'$'}(readlink -f "${'$'}_repo/.venv/bin/python" 2>/dev/null) || _stop_unknown
            [ "${'$'}_exe" = "${'$'}_expected_exe" ] || _stop_unknown
            mapfile -d '' -t _argv < "/proc/${'$'}_pid/cmdline" || _stop_unknown
            case "${'$'}{_argv[0]##*/}" in python|python3|python3.[0-9]*) ;; *) _stop_unknown ;; esac
            [ "${'$'}{#_argv[@]}" -eq 5 ] &&
                [ "${'$'}{_argv[1]}" = main.py ] && [ "${'$'}{_argv[2]}" = server ] &&
                [ "${'$'}{_argv[3]}" = --port ] && [ "${'$'}{_argv[4]}" = "$port" ] || _stop_unknown
            [ "${'$'}(_listeners | sort -u)" = "${'$'}_pid" ] || _stop_unknown
            _current_stat=${'$'}(cat "/proc/${'$'}_pid/stat" 2>/dev/null) || _stop_unknown
            _start_time() { local _fields=${'$'}{1##*) }; set -- ${'$'}_fields; printf '%s' "${'$'}{20}"; }
            [ -n "${'$'}(_start_time "${'$'}_stat")" ] &&
                [ "${'$'}(_start_time "${'$'}_stat")" = "${'$'}(_start_time "${'$'}_current_stat")" ] || _stop_unknown
            kill -TERM "${'$'}_pid" || { echo '[停服] 权限不足或进程已退出。'; exit 1; }
        """.trimIndent()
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
                val captured = captureOutput(command, progress = true, operationId = requestId)
                "$signal started >/dev/null; ( $captured ); rc=\$?; " +
                    "$signal \"\$rc\" >/dev/null; exit \"\$rc\""
            }
            TermuxAction.STOP_SERVICE ->
                captureOutput(command, operationId = requestId)
            else -> command
        }

        return if (dispatchCommand(context, script, action.runInBackground)) {
            TermuxDispatchResult.SentToTermux
        } else {
            TermuxDispatchResult.DispatchFailed
        }
    }

    fun dispatchProxyStart(
        context: Context,
        settings: ProxySettings,
        requestId: String,
        restart: Boolean = false,
        keepFailureWindow: Boolean = false
    ): TermuxDispatchHandle {
        val command = buildCommand(TermuxAction.START_SERVICE, settings, restoreRuntime = true, restart = restart)
        val script = when {
            restart -> captureOutput(command, operationId = requestId)
            keepFailureWindow ->
                "start_status=0; $command || start_status=\$?; " +
                    "if [ \"\$start_status\" -ne 0 ] && [ \"\$start_status\" -ne 130 ] && [ -t 0 ]; then " +
                    "printf '%s\\n' '按回车关闭此窗口。'; IFS= read -r _ || :; fi; " +
                    "exit \"\$start_status\""
            else -> command
        }
        return dispatchTrackedCommand(
            context = context,
            arguments = arrayOf("-lc", script),
            requestId = requestId,
            label = TermuxAction.START_SERVICE.title,
            background = TermuxAction.START_SERVICE.runInBackground
        )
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
        envExports: String,
        port: Int,
        restoreRuntime: Boolean
    ): String {
        val runtime = if (restoreRuntime) SilentKeepaliveCommands.AUTO_START + "; " else ""
        val checkPort = shellQuote(
            """
            import errno, socket, sys

            with socket.socket() as listener:
                listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                try:
                    listener.bind(("0.0.0.0", $port))
                except OSError as error:
                    if error.errno == errno.EADDRINUSE:
                        sys.exit(98)
                    raise
            """.trimIndent()
        )
        return "if command -v python3 >/dev/null 2>&1; then " +
            "python3 -c $checkPort || { rc=\$?; " +
            "if [ \"\$rc\" -eq 98 ]; then " +
            "echo '反代未启动。端口 $port 已被占用。请确认占用程序后重试。' >&2; fi; " +
            "exit \"\$rc\"; }; fi; " +
            "$runtime$envExports && bash start.sh --port $port"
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

    /** 执行任意 shell 命令（供 AI 助手排障使用），输出会回传到 App 日志。 */
    fun runRawCommand(context: Context, command: String): Boolean {
        if (command.isBlank()) return false
        return dispatchCommand(context, captureOutput(command), background = true)
    }

    /** 发一次环境探测；返回带回调句柄，既支持 B01 日志回传也可快速识别 allow-external-apps 拒绝。 */
    fun runEnvProbeWithStatus(context: Context, requestId: String): TermuxDispatchHandle {
        val wrapped = "($ENV_PROBE_BODY) | curl --noproxy '*' -fsS -m 4 --data-binary @- " +
            "http://127.0.0.1:8099/probe/$requestId"
        return dispatchTrackedCommand(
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
    ): TermuxDispatchHandle =
        dispatchTrackedCommand(
            context = context,
            arguments = arrayOf("-ic", commandSnapshot),
            requestId = requestId,
            label = TAVERN_COMMAND_LABEL,
            background = false
        )

    fun dispatchDependencyCommand(context: Context, command: TermuxDependencyCommand): TermuxDispatchHandle =
        dispatchTrackedCommand(
            context = context,
            arguments = arrayOf("--noprofile", "--norc", "-c", command.shellCommand),
            requestId = UUID.randomUUID().toString(),
            label = command.shellCommand,
            background = false
        )

    private fun dispatchTrackedCommand(
        context: Context,
        arguments: Array<String>,
        requestId: String,
        label: String?,
        background: Boolean = true
    ): TermuxDispatchHandle {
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
            putExtra(EXTRA_BACKGROUND, background)
            putExtra(EXTRA_SESSION_ACTION, if (background) "2" else "0")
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
            return TermuxDispatchHandle(dispatched = false)
        }
        return TermuxDispatchHandle(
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

    suspend fun runRuntimeCommand(
        context: Context,
        action: RuntimeAction,
        timeoutMillis: Long,
        operationId: String? = null
    ): TermuxRuntimeResult {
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
            val dispatched = if (action == RuntimeAction.STATUS) {
                dispatchCommand(
                    context, SilentKeepaliveCommands.statusCommand(::shellQuote), background = true,
                    callback = callback, readRuntimeStatus = true
                )
            } else {
                val command = captureOutput(
                    SilentKeepaliveCommands.command(action), operationId = requireNotNull(operationId),
                    privateDiagnostics = true
                )
                dispatchCommand(context, command, background = true, callback = callback)
            }
            if (!dispatched) {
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
        callback: PendingIntent? = null,
        readRuntimeStatus: Boolean = false
    ): Boolean {
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, SERVICE_RUN_COMMAND)
            putExtra(EXTRA_COMMAND_PATH, TERMUX_BASH)
            val arguments = when {
                readRuntimeStatus -> arrayOf("--noprofile", "--norc", "-p", "-c", script)
                callback == null -> arrayOf("-lc", script)
                else -> arrayOf("--noprofile", "--norc", "-c", script)
            }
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
