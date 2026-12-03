package com.aistudio.proxyhelper.termux

import android.app.Activity
import android.app.AppOpsManager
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
import com.aistudio.proxyhelper.data.SettingsRepository
import com.aistudio.proxyhelper.data.TermuxAction
import com.aistudio.proxyhelper.net.LogCollector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    private const val EXTRA_SHELL_NAME = "com.termux.RUN_COMMAND_SHELL_NAME"
    private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
    private const val ACTION_TERMUX_CMD_RESULT = "com.aistudio.proxyhelper.ACTION_TERMUX_CMD_RESULT"
    private const val SCHEME_TERMUX_CMD = "aistudio-termux-cmd"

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
    private const val LAST_MAINTAINED_COMMIT = "9df51310a8dcd0f616153ec99e97e3db7536287e"
    private const val ROLLED_BACK_MAINTAINED_COMMIT = "5034250888096433a5074aeb030bb5129fd21dc8"
    private const val MAINTAINED_COMMIT = "28483b7633b5f7d9953e360fab2a797dfc29896a"
    private const val LEGACY_UPSTREAM_BASE = "c770aaf3c76a10dbcd6584d033bb76ffa80ccd27"
    internal const val MAINTAINED_DOWNLOAD_FAILED = 40
    internal const val MAINTAINED_VERIFY_FAILED = 41
    internal const val INSTALL_DIRECTORY_BLOCKED = 42
    internal const val DEPENDENCY_BUILD_FAILED = 43
    internal const val DEPLOY_START_FAILED = 44
    internal const val UPDATE_STOP_FAILED = 45
    internal const val INSTALL_SOURCE_UNKNOWN = 46
    internal const val LEGACY_SOURCE_MIGRATED = 47
    internal const val LEGACY_INSTALL_INCOMPATIBLE = 48
    private const val MAINTAINED_INSTALL_KEY = "aistudio.fixed-deploy"

    /**
     * Build the command shared by Termux dispatch and manual copying.
     */
    fun buildCommand(
        action: TermuxAction,
        settings: ProxySettings,
        restoreRuntime: Boolean = false,
        restart: Boolean = false,
        startId: String? = null
    ): String {
        val runtime = if (restoreRuntime) SilentKeepaliveCommands.AUTO_START + "; " else ""
        val dirExpr = normalizeDirExpr(settings.installDir)
        val repoUrl = settings.repoUrl.trim()
        val officialUrl = SettingsRepository.proxyRepoUrlKey(DEFAULT_PROXY_REPO_URL)
        val maintainedSource = SettingsRepository.proxyRepoUrlKey(repoUrl) == officialUrl
        val legacySource = SettingsRepository.isLegacyProxyRepoUrl(repoUrl)
        val canMigrate = maintainedSource || legacySource
        val repoQuoted = shellQuote(repoUrl)
        val maintainedRepo = shellQuote(DEFAULT_PROXY_REPO_URL)
        val maintainedRef = "refs/remotes/origin/$MAINTAINED_BRANCH"
        val port = settings.port.coerceIn(1024, 65535)
        val proxyFlag = settings.proxyUrl.trim().takeIf { it.isNotBlank() }?.let {
            " --proxy ${shellQuote(it)}"
        } ?: ""

        val envExports = buildEnvExports(settings, port)

        val sourceFailure = "echo '[核验] 无法确认本地仓库来源或当前提交' >&2; exit $INSTALL_SOURCE_UNKNOWN"
        val legacyFailure = "echo '[核验] 无法确认旧版安装可原地升级，已保留原安装' >&2; exit $LEGACY_INSTALL_INCOMPATIBLE"
        val pinFailure = "echo '[核验] 维护分支未包含所需固定提交' >&2; exit $MAINTAINED_VERIFY_FAILED"
        val downloadFailure = "echo '[拉取] 维护版下载失败' >&2; exit $MAINTAINED_DOWNLOAD_FAILED"
        val directoryFailure = "echo '[目录] 安装目录已存在、有本地改动或不允许覆盖' >&2; exit $INSTALL_DIRECTORY_BLOCKED"
        val buildFailure = "echo '[重建] 安装依赖或重新编译失败' >&2; exit $DEPENDENCY_BUILD_FAILED"
        val update = action == TermuxAction.UPDATE_AND_REBUILD
        val stopForUpdate = if (update) {
            val stop = buildStopByPortBlock(port, "\"\$repo\"")
            "echo '[停服] 正在确认反代已停服'; ($stop) || exit $UPDATE_STOP_FAILED; "
        } else ""

        val officialUrlKey = shellQuote(officialUrl)
        val legacyUrlKey = shellQuote(SettingsRepository.proxyRepoUrlKey(SettingsRepository.LEGACY_PROXY_REPO_URL))
        val verifyWorktree =
            "_root=\$(cd -- \"\$repo\" && pwd -P) && " +
                "[ \"\$(git -C \"\$repo\" rev-parse --show-toplevel)\" = \"\$_root\" ] && " +
                "[ \"\$(git -C \"\$repo\" rev-parse --absolute-git-dir)\" = \"\$_root/.git\" ]"
        val verifyPin = "git -C \"\$repo\" merge-base --is-ancestor $MAINTAINED_COMMIT $maintainedRef"
        val cleanInstall =
            "git -C \"\$repo\" diff --no-ext-diff --ignore-submodules=none --quiet -- && " +
                "git -C \"\$repo\" diff --no-ext-diff --ignore-submodules=none --cached --quiet --"
        val checkCheckout =
            "_check_checkout() (set -o pipefail; " +
                "git -C \"\$repo\" read-tree -n -m -u HEAD \"\$1\" && " +
                "git -C \"\$repo\" diff --no-renames --name-only --diff-filter=A -z HEAD \"\$1\" -- | " +
                "while IFS= read -r -d '' path; do " +
                "[ ! -e \"\$repo/\$path\" ] && [ ! -L \"\$repo/\$path\" ] || exit 1; " +
                "while [[ \"\$path\" == */* ]]; do path=\${path%/*}; " +
                "[ ! -L \"\$repo/\$path\" ] && { [ ! -e \"\$repo/\$path\" ] || [ -d \"\$repo/\$path\" ]; } || exit 1; " +
                "done; done); "
        val allowedInstallHeads = listOf(
            LEGACY_MAINTAINED_COMMIT, PREVIOUS_MAINTAINED_COMMIT, LAST_MAINTAINED_COMMIT,
            ROLLED_BACK_MAINTAINED_COMMIT, MAINTAINED_COMMIT
        ).joinToString("|")
        val markInstall = "git -C \"\$repo\" config --local $MAINTAINED_INSTALL_KEY true"
        val checkoutPin = "git -C \"\$repo\" checkout --detach --no-overwrite-ignore $MAINTAINED_COMMIT"
        val fetchPin = "git -C \"\$repo\" fetch --no-tags -- $maintainedRepo " +
            "+refs/heads/$MAINTAINED_BRANCH:$maintainedRef || { $downloadFailure; }; "
        val preparePinnedInstall =
            "_maintained_head=\$(git -C \"\$repo\" rev-parse --verify HEAD) || { $sourceFailure; }; " +
                "if [ \"\$_legacy_origin\" = 0 ]; then " +
                "case \"\$_maintained_head\" in $allowedInstallHeads) ;; *) $sourceFailure ;; esac; fi; " +
                "if [ \"\$_legacy_origin\" = 1 ] || [ \"\$_maintained_head\" != $MAINTAINED_COMMIT ] || ! $verifyPin; then " +
                "echo '[拉取] 正在下载维护版'; " +
                "$fetchPin fi; " +
                "echo '[核验] 正在核验维护版固定提交'; " +
                "$verifyPin || { $pinFailure; }; " +
                "if [ \"\$_legacy_origin\" = 1 ]; then " +
                "git -C \"\$repo\" merge-base --is-ancestor $LEGACY_UPSTREAM_BASE $MAINTAINED_COMMIT && " +
                "git -C \"\$repo\" merge-base --is-ancestor \"\$_maintained_head\" $MAINTAINED_COMMIT && " +
                "{ [ \"\$_maintained_head\" = $MAINTAINED_COMMIT ] || " +
                "git -C \"\$repo\" merge-base --is-ancestor \"\$_maintained_head\" $LEGACY_UPSTREAM_BASE; } || " +
                "{ $legacyFailure; }; " +
                "printf '[迁移] 旧来源 %s，原 HEAD %s\\n' ${shellQuote(SettingsRepository.LEGACY_PROXY_REPO_URL)} \"\$_maintained_head\"; " +
                "else { [ \"\$_maintained_head\" = $ROLLED_BACK_MAINTAINED_COMMIT ] || " +
                "git -C \"\$repo\" merge-base --is-ancestor \"\$_maintained_head\" $MAINTAINED_COMMIT; } || { $sourceFailure; }; fi; " +
                "if [ \"\$_maintained_head\" != $MAINTAINED_COMMIT ]; then " +
                "_check_checkout $MAINTAINED_COMMIT || { $directoryFailure; }; fi; " +
                "$stopForUpdate" +
                "if [ \"\$_maintained_head\" != $MAINTAINED_COMMIT ]; then " +
                "$checkoutPin || { $directoryFailure; }; fi; " +
                "[ \"\$(git -C \"\$repo\" rev-parse --verify HEAD)\" = $MAINTAINED_COMMIT ] || { $pinFailure; }; " +
                "if [ \"\$_legacy_origin\" = 1 ]; then " +
                "git -C \"\$repo\" config --local --replace-all remote.origin.url $maintainedRepo || { $directoryFailure; }; fi; " +
                "$markInstall || { $directoryFailure; }; " +
                "if [ \"\$_legacy_origin\" = 1 ] || [ ${if (legacySource) 1 else 0} = 1 ]; then _migrated=1; fi; "
        val ensureRepoBlock = buildString {
            if (!update) append("pkg update -y && pkg install -y git || { $buildFailure; }; ")
            append("repo=$dirExpr; _legacy_origin=0; _migrated=0; ")
            append(checkCheckout)
            append("while [ \"\${repo%/}\" != \"\$repo\" ] && [ \"\$repo\" != / ]; do repo=\${repo%/}; done; ")
            append("if [ -d \"\$repo/.git\" ]; then ")
            append("[ ! -L \"\$repo\" ] && [ ! -L \"\$repo/.git\" ] && { $verifyWorktree; } || { $sourceFailure; }; ")
            append("mapfile -d '' -t _origins < <(git -C \"\$repo\" config --null --get-all remote.origin.url); ")
            append("[ \"\${#_origins[@]}\" = 1 ] || { $sourceFailure; }; ")
            append("mapfile -d '' -t _local_origins < <(git -C \"\$repo\" config --local --no-includes --null --get-all remote.origin.url); ")
            append("[ \"\${#_local_origins[@]}\" = 1 ] && [ \"\${_local_origins[0]}\" = \"\${_origins[0]}\" ] || { $sourceFailure; }; ")
            append("_origin=\${_origins[0]}; _origin_key=\$_origin; ")
            append("while [ \"\${_origin_key%/}\" != \"\$_origin_key\" ]; do _origin_key=\${_origin_key%/}; done; ")
            append("_origin_key=\${_origin_key%.git}; _origin_key=\${_origin_key,,}; ")
            append("if [ \"\$_origin_key\" = $legacyUrlKey ] && [ ${if (canMigrate) 1 else 0} = 1 ]; then ")
            append("_legacy_origin=1; echo '[迁移] 正在将旧版反代接续到维护版…'; fi; ")
            append("if [ \"\$_origin_key\" = $officialUrlKey ] || [ \"\$_legacy_origin\" = 1 ]; then ")
            append("$cleanInstall || { $directoryFailure; }; ")
            append(preparePinnedInstall)
            if (canMigrate) {
                append("else $sourceFailure; fi; ")
            } else {
                append("else ")
                append("if git -C \"\$repo\" config --local --get $MAINTAINED_INSTALL_KEY >/dev/null 2>&1; then $sourceFailure; fi; ")
                append("[ \"\$_origin\" = $repoQuoted ] || { $sourceFailure; }; ")
                append("$cleanInstall || { $directoryFailure; }; ")
                append("_branch=\$(git -C \"\$repo\" symbolic-ref -q HEAD) || { $sourceFailure; }; ")
                append("_upstream=\$(git -C \"\$repo\" for-each-ref --format='%(upstream:remotename)' \"\$_branch\") || { $sourceFailure; }; ")
                append("[ -n \"\$_upstream\" ] || { $sourceFailure; }; ")
                append("git -C \"\$repo\" fetch -- \"\$_upstream\" || { $downloadFailure; }; ")
                append("git -C \"\$repo\" merge-base --is-ancestor HEAD '@{upstream}' || { $sourceFailure; }; ")
                append("_check_checkout '@{upstream}' || { $directoryFailure; }; ")
                append(stopForUpdate)
                append("git -C \"\$repo\" -c merge.autoStash=false merge --ff-only --no-overwrite-ignore '@{upstream}' || { $directoryFailure; }; fi; ")
            }
            append("else ")
            if (update) {
                append("echo '[目录] 找不到可核实的反代安装目录' >&2; exit $INSTALL_SOURCE_UNKNOWN; ")
            } else {
                append("[ ! -L \"\$repo\" ] && { [ ! -e \"\$repo\" ] || ")
                append("{ [ -d \"\$repo\" ] && [ -z \"\$(ls -A -- \"\$repo\")\" ]; }; } || { $directoryFailure; }; ")
                if (maintainedSource) {
                    // 在目标目录旁完成检出和核验，再以不覆盖的方式放入正式目录。
                    append("(parent=\$(dirname -- \"\$repo\") && mkdir -p -- \"\$parent\" && ")
                    append("stage=\$(mktemp -d -- \"\$parent/.aistudio-deploy.XXXXXXXX\") || { $directoryFailure; }; ")
                    append("trap 'rm -r -- \"\$stage\"' EXIT; ")
                    append("echo '[拉取] 正在下载维护版'; ")
                    append("git clone --single-branch --branch $MAINTAINED_BRANCH -- $maintainedRepo \"\$stage/repo\" || { $downloadFailure; }; ")
                    append("echo '[核验] 正在核验维护版固定提交'; ")
                    append("(repo=\"\$stage/repo\"; $verifyPin && $checkoutPin && $markInstall) || { $pinFailure; }; ")
                    append("if [ -d \"\$repo\" ]; then rmdir -- \"\$repo\" || { $directoryFailure; }; fi; ")
                    append("mv -T -n -- \"\$stage/repo\" \"\$repo\" && [ ! -e \"\$stage/repo\" ] || { $directoryFailure; }) || exit \$?; ")
                } else {
                    append("git clone -- $repoQuoted \"\$repo\" || { $downloadFailure; }; ")
                }
            }
            append("fi; cd -- \"\$repo\" || { $directoryFailure; }")
        }
        val install = "echo '[重建] 正在安装依赖和编译'; bash install.sh" +
            (if (update) " --rebuild" else "") + "$proxyFlag || { $buildFailure; }"

        return when (action) {
            TermuxAction.ENABLE_EXTERNAL_APPS -> "(set -e; mkdir -p \"\$HOME/.termux\"; cfg=\"\$HOME/.termux/termux.properties\"; src=\"\$cfg\"; [ -f \"\$src\" ] || src=/dev/null; tmp=\$(mktemp \"\$HOME/.termux/termux.properties.XXXXXX\"); trap 'rm -f \"\$tmp\"' EXIT; awk '!/^[[:space:]]*allow-external-apps([[:space:]]*[:=]|[[:space:]]+|\$)/ { print } END { print \"allow-external-apps = true\" }' \"\$src\" > \"\$tmp\"; mv -f \"\$tmp\" \"\$cfg\"; termux-reload-settings)"

            TermuxAction.INSTALL_AND_START -> {
                val launch = trackedProxyLaunch("bash start.sh --port $port", port, startId)
                val reportStart = startId?.let {
                    "_phase=started; if [ \"\$_migrated\" = 1 ]; then _phase=started-migrated; fi; " +
                        "curl --noproxy '*' -s -m 3 --data-binary \"\$_phase\" " +
                        "http://127.0.0.1:8099/deploy/$it >/dev/null; "
                }.orEmpty()
                "($runtime$envExports && { $ensureRepoBlock && { $install; " +
                    "echo '[启动] 正在启动反代'; $reportStart$launch || " +
                    "{ echo '[启动] 反代启动失败' >&2; exit $DEPLOY_START_FAILED; }; }; })"
            }

            TermuxAction.INSTALL_ONLY ->
                "($envExports && { $ensureRepoBlock && { $install; }; })"

            TermuxAction.UPDATE_AND_REBUILD -> {
                val report = if (startId == null) "" else
                    "if [ \"\$_migrated\" = 1 ]; then exit $LEGACY_SOURCE_MIGRATED; fi; "
                "($envExports && { $ensureRepoBlock && { $install; $report}; })"
            }

            TermuxAction.START_SERVICE -> {
                val stop = if (restart) buildStopByPortBlock(port, ".") + " || exit \$?; " else ""
                val core = buildProxyStartCoreBody(envExports, port, restoreRuntime, startId)
                "(cd -- $dirExpr 2>/dev/null || { " +
                    "echo '找不到反代安装目录。请检查『安装目录』设置。' >&2; exit 66; }; " +
                    "$stop$core)"
            }

            TermuxAction.STOP_SERVICE -> buildStopByPortBlock(port, dirExpr)

        }
    }

    private const val PROXY_PROCESS_SCRIPT = """
        import errno
        import hashlib
        import json
        import os
        from pathlib import Path
        import re
        import signal
        import socket
        import subprocess
        import sys
        import tempfile
        import time

        mode, raw_port, repo, *args = sys.argv[1:]
        port = int(raw_port)
        repo = os.path.realpath(repo)
        proc = Path("/proc")
        cache = Path.home() / ".cache" / "aistudio-proxyhelper"
        key = hashlib.sha256(os.fsencode(repo)).hexdigest()
        record = cache / (key + "-" + raw_port + ".json")
        python = os.path.realpath(os.path.join(repo, ".venv/bin/python"))
        command = [b"main.py", b"server", b"--port", raw_port.encode()]

        def process_start(pid):
            try:
                fields = (proc / str(pid) / "stat").read_bytes().rsplit(b") ", 1)[1].split()
                return None if fields[0] in (b"Z", b"X") else fields[19]
            except (OSError, IndexError):
                return None

        def service_start(pid, token=None):
            start = process_start(pid)
            if start is None:
                return None
            entry = proc / str(pid)
            try:
                argv = (entry / "cmdline").read_bytes().rstrip(b"\0").split(b"\0")
                if (argv[1:] != command or os.readlink(entry / "cwd") != repo
                        or os.readlink(entry / "exe") != python):
                    return None
                if token is not None:
                    marker = b"AISTUDIO_HELPER_START_ID=" + token.encode()
                    if marker not in (entry / "environ").read_bytes().split(b"\0"):
                        return None
            except OSError:
                return None
            return start if process_start(pid) == start else None

        def listen_check():
            with socket.socket() as probe:
                probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                try:
                    probe.bind(("0.0.0.0", port))
                except OSError as error:
                    return True if error.errno == errno.EADDRINUSE else None
                return False

        def listeners():
            found = set()
            for argv, pattern in (
                (["lsof", "-t", "-nP", "-iTCP:" + raw_port, "-sTCP:LISTEN"], rb"(?m)^([0-9]+)\s*$"),
                (["ss", "-H", "-ltnp", "sport = :" + raw_port], rb"pid=([0-9]+)"),
            ):
                try:
                    result = subprocess.run(argv, capture_output=True, check=False, timeout=2)
                    found.update(int(pid) for pid in re.findall(pattern, result.stdout))
                except (OSError, subprocess.TimeoutExpired):
                    pass
            inodes = set()
            for name in ("tcp", "tcp6"):
                try:
                    for row in (proc / "net" / name).read_text().splitlines()[1:]:
                        fields = row.split()
                        if fields[3] == "0A" and int(fields[1].split(":")[1], 16) == port:
                            inodes.add("socket:[" + fields[9] + "]")
                except OSError:
                    pass
            if inodes:
                for entry in proc.iterdir():
                    if not entry.name.isdecimal():
                        continue
                    try:
                        for fd in (entry / "fd").iterdir():
                            try:
                                if os.readlink(fd) in inodes:
                                    found.add(int(entry.name))
                                    break
                            except OSError:
                                pass
                    except OSError:
                        pass
            return found

        def watch(parent, token):
            parent_start = process_start(parent)
            while parent_start is not None and process_start(parent) == parent_start:
                for entry in proc.iterdir():
                    if not entry.name.isdecimal():
                        continue
                    pid = int(entry.name)
                    start = service_start(pid, token)
                    if start is None:
                        continue
                    cache.mkdir(parents=True, exist_ok=True)
                    with tempfile.NamedTemporaryFile(mode="w", dir=cache, delete=False) as output:
                        json.dump([pid, start.decode(), token], output)
                    os.replace(output.name, record)
                    return
                time.sleep(0.25)

        def stop():
            unknown = "[停服] 无法确认当前监听进程，请检查后重试。"
            listening = listen_check()
            if listening is None:
                return 78, unknown
            pid = saved_pid = None
            start = token = None
            try:
                saved_pid, saved_start, saved_token = json.loads(record.read_text())
                if type(saved_pid) is int and saved_pid > 0 and isinstance(saved_token, str):
                    start = service_start(saved_pid, saved_token)
                    if start is not None and start.decode() == saved_start:
                        pid, token = saved_pid, saved_token
            except (OSError, ValueError, TypeError):
                pass

            if not listening and pid is None:
                return 0, "[停服] 反代已停止。"

            owners = listeners() if listening else set()
            if pid is None:
                if len(owners) != 1:
                    return 78, unknown
                pid = next(iter(owners))
                if pid == saved_pid:
                    return 78, unknown
                start = service_start(pid)
            elif owners and owners != {pid}:
                return 78, unknown
            if start is None:
                return 78, unknown

            pidfd = None
            try:
                if hasattr(os, "pidfd_open") and hasattr(signal, "pidfd_send_signal"):
                    try:
                        pidfd = os.pidfd_open(pid)
                    except OSError as error:
                        if error.errno not in (errno.ENOSYS, errno.EINVAL, errno.EPERM, errno.EACCES):
                            raise
                if token is None and listeners() != {pid}:
                    return 78, unknown
                if service_start(pid, token) != start:
                    return 78, unknown
                if pidfd is None:
                    os.kill(pid, signal.SIGTERM)
                else:
                    signal.pidfd_send_signal(pidfd, signal.SIGTERM)
            except ProcessLookupError:
                pass
            except OSError:
                return 1, "[停服] 未能发送 TERM，请检查会话。"
            finally:
                if pidfd is not None:
                    os.close(pidfd)

            for _ in range(32):
                if process_start(pid) != start and listen_check() is False:
                    return 0, "[停服] 反代已停止。"
                time.sleep(0.25)
            return 79, "[停服] 已请求停止，仍无法确认反代已退出。"

        if mode == "watch":
            watch(int(args[0]), args[1])
        else:
            code, message = stop()
            print(message, flush=True)
            sys.exit(code)
    """

    private fun buildStopByPortBlock(port: Int, dirExpr: String): String =
        "if command -v python3 >/dev/null 2>&1; then " +
            "python3 -c ${shellQuote(PROXY_PROCESS_SCRIPT.trimIndent())} stop $port $dirExpr; " +
            "else echo '[停服] 无法确认当前监听进程，请检查后重试。'; exit 78; fi"

    fun dispatchDeployment(
        context: Context,
        settings: ProxySettings,
        requestId: String,
        background: Boolean = false
    ): TermuxDispatchHandle {
        val command = buildCommand(TermuxAction.INSTALL_AND_START, settings, restoreRuntime = true, startId = requestId)
        val signal = "curl --noproxy '*' -s -m 3 http://127.0.0.1:8099/deploy/$requestId --data-binary"
        val captured = captureOutput(command, progress = true)
        val output = if (background) " >/dev/null" else ""
        val script = "( $captured )$output; rc=\$?; $signal \"\$rc\" >/dev/null; exit \"\$rc\""
        return if (background) {
            dispatchTrackedCommand(context, arrayOf("-lc", script), requestId, TermuxAction.INSTALL_AND_START.title)
        } else {
            TermuxDispatchHandle(dispatched = dispatchCommand(context, script, background = false))
        }
    }

    fun dispatchMaintenance(
        context: Context,
        action: TermuxAction,
        settings: ProxySettings,
        requestId: String
    ): TermuxDispatchHandle = dispatchTrackedCommand(
        context = context,
        arguments = arrayOf("-lc", captureOutput(buildCommand(action, settings, startId = requestId), operationId = requestId)),
        requestId = requestId,
        label = action.title,
        background = false
    )

    fun dispatchProxyStart(
        context: Context,
        settings: ProxySettings,
        requestId: String,
        restart: Boolean = false,
        keepFailureWindow: Boolean = false,
        background: Boolean = false
    ): TermuxDispatchHandle {
        val command = buildCommand(
            TermuxAction.START_SERVICE, settings, restoreRuntime = true, restart = restart, startId = requestId
        )
        val script = when {
            background -> "(${captureOutput(command, progress = true, operationId = requestId)}) >/dev/null"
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
            background = background
        )
    }

    fun dispatchProxyStop(context: Context, settings: ProxySettings, requestId: String): TermuxDispatchHandle =
        dispatchTrackedCommand(
            context = context,
            arguments = arrayOf("--noprofile", "--norc", "-c", buildCommand(TermuxAction.STOP_SERVICE, settings)),
            requestId = requestId,
            label = TermuxAction.STOP_SERVICE.title,
            background = false,
            sessionName = TermuxAction.STOP_SERVICE.title
        )

    /** null means Android did not expose a definite cross-package permission state. */
    @Suppress("DEPRECATION")
    fun termuxOverlayAllowed(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return runCatching {
            val uid = context.packageManager.getApplicationInfo(TERMUX_PACKAGE, 0).uid
            val appOps = context.getSystemService(AppOpsManager::class.java) ?: return null
            when (appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, uid, TERMUX_PACKAGE)) {
                AppOpsManager.MODE_ALLOWED -> true
                AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED -> false
                else -> null
            }
        }.getOrNull()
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
        restoreRuntime: Boolean,
        startId: String?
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
        val start = trackedProxyLaunch("bash start.sh --port $port", port, startId)
        val enterStart = if (startId != null) "echo '[START] 正在启动反代'; " else ""
        return "if command -v python3 >/dev/null 2>&1; then " +
            "python3 -c $checkPort || { rc=\$?; " +
            "if [ \"\$rc\" -eq 98 ]; then " +
            "echo '反代未启动。端口 $port 已被占用。请确认占用程序后重试。' >&2; fi; " +
            "exit \"\$rc\"; }; fi; " +
            "$runtime$envExports && { $enterStart$start; }"
    }

    private fun trackedProxyLaunch(command: String, port: Int, startId: String?): String {
        if (startId == null) return command
        val token = shellQuote(startId)
        val watcher = shellQuote(PROXY_PROCESS_SCRIPT.trimIndent())
        // Keep the service in the foreground. The watcher records the Python child after uv starts it.
        return "if command -v python3 >/dev/null 2>&1; then _helper_parent=\$BASHPID; " +
            "python3 -c $watcher watch $port \"\$PWD\" \"\$_helper_parent\" $token </dev/null >/dev/null 2>&1 & fi; " +
            "AISTUDIO_HELPER_START_ID=$token $command"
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
        background: Boolean = true,
        sessionName: String? = null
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
            if (sessionName != null) putExtra(EXTRA_SHELL_NAME, sessionName)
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
