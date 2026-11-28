package com.aistudio.proxyhelper.termux

import com.aistudio.proxyhelper.data.RuntimeAction
import com.aistudio.proxyhelper.data.RuntimeInstall
import com.aistudio.proxyhelper.data.RuntimePlayback
import com.aistudio.proxyhelper.data.RuntimeReport
import org.json.JSONObject

internal object SilentKeepaliveCommands {
    private const val SCRIPT = "\"\$HOME/.asph-runtime/runtime.py\""
    private const val PYTHON = "\"\$PREFIX/bin/python\""
    const val AUTO_START = "if [ -f $SCRIPT ] && [ -x $PYTHON ]; then " +
        "nohup $PYTHON $SCRIPT auto </dev/null >/dev/null 2>&1 & fi"

    fun command(action: RuntimeAction): String = when (action) {
        RuntimeAction.INITIALIZE -> """
            set -e
            umask 077
            runtime_dir="${'$'}HOME/.asph-runtime"
            [ ! -L "${'$'}runtime_dir" ]
            mkdir -p "${'$'}runtime_dir"
            chmod 700 "${'$'}runtime_dir"
            tmp=${'$'}(mktemp "${'$'}runtime_dir/.runtime.XXXXXX")
            trap 'rm -f -- "${'$'}tmp"' EXIT
            cat > "${'$'}tmp" <<'ASPH_RUNTIME_SCRIPT'
        """.trimIndent() + "\n$runtimeScript\nASPH_RUNTIME_SCRIPT\n" + """
            mv -fT -- "${'$'}tmp" $SCRIPT
            exec $PYTHON $SCRIPT initialize
        """.trimIndent()
        RuntimeAction.STATUS ->
            "if [ -f $SCRIPT ]; then exec $PYTHON $SCRIPT status; fi; " +
                """printf '%s\n' '{"runtime":1,"initialized":false}'"""
        else -> "exec $PYTHON $SCRIPT ${action.argument}"
    }

    fun parseReport(output: String): RuntimeReport? = runCatching {
        val json = JSONObject(output.trim())
        require(json.getInt("runtime") == 1)
        val initialized = json.getBoolean("initialized")
        RuntimeReport(
            initialized = initialized,
            wakeEnabled = if (initialized) json.getBoolean("wakeEnabled") else null,
            silentEnabled = if (initialized) json.getBoolean("silentEnabled") else null,
            shellHookReady = json.optBoolean("shellHookReady"),
            playback = when (json.optString("playback")) {
                "on" -> RuntimePlayback.ON
                "off" -> RuntimePlayback.OFF
                else -> RuntimePlayback.UNKNOWN
            },
            install = when (json.optString("install")) {
                "pending" -> RuntimeInstall.PENDING
                "running" -> RuntimeInstall.RUNNING
                "failed" -> RuntimeInstall.FAILED
                else -> RuntimeInstall.NONE
            },
            wakeRequestSucceeded = if (json.isNull("wakeRequestSucceeded")) null
            else json.getBoolean("wakeRequestSucceeded"),
            operationFailed = json.optBoolean("operationFailed")
        )
    }.getOrNull()

    private val runtimeScript = """
        import contextlib
        import errno
        import fcntl
        import json
        import os
        import re
        import shlex
        import socket
        import stat
        import struct
        import subprocess
        import sys
        import tempfile
        import time
        import wave
        from pathlib import Path

        home = Path.home()
        root = Path(__file__).parent
        prefix = Path(os.environ["PREFIX"])
        bash = prefix / "bin/bash"
        config_path = root / "settings.json"
        instance_path = root / "player.json"
        audio_path = root / "silent.wav"
        socket_path = root / "mpv.sock"
        install_path = root / "install"
        wake_path = root / "wake-requested"

        hook_begin = b"# BEGIN AIStudioProxyHelper runtime"
        hook_end = b"# END AIStudioProxyHelper runtime"
        hook = (
            hook_begin + b"\n"
            b'if [[ ${'$'}- == *i* && -z ${'$'}{_asph_runtime_started:-} ]]; then\n'
            b'    _asph_runtime_started=1\n'
            b'    $AUTO_START\n'
            b"fi\n" + hook_end + b"\n"
        )
        profiles = tuple(home / name for name in (".bash_profile", ".bash_login", ".profile"))
        startup_files = (*profiles, home / ".bashrc")
        os.umask(0o077)

        def atomic_write(path, data, mode=0o600, expected=None):
            with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
                tmp_path = Path(tmp.name)
                try:
                    os.fchmod(tmp.fileno(), mode)
                    tmp.write(data)
                    tmp.flush()
                    os.fsync(tmp.fileno())
                    if expected is not None and file_snapshot(path) != expected:
                        raise OSError("Startup file changed during update")
                    os.replace(tmp_path, path)
                finally:
                    tmp_path.unlink(missing_ok=True)

        def write_json(path, data):
            atomic_write(path, json.dumps(data).encode())

        def read_config():
            try:
                settings = json.loads(config_path.read_bytes())
            except FileNotFoundError:
                return None
            if not isinstance(settings, dict) or any(type(settings.get(key)) is not bool for key in ("wake", "silent")):
                raise ValueError("Invalid runtime choices")
            return settings

        @contextlib.contextmanager
        def lock(name, wait=0):
            with (root / name).open("ab") as fd:
                deadline = time.monotonic() + wait
                while True:
                    try:
                        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        break
                    except BlockingIOError:
                        if time.monotonic() >= deadline:
                            yield None
                            return
                        time.sleep(0.05)
                yield fd

        def file_snapshot(path):
            try:
                with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as file:
                    info = os.fstat(file.fileno())
                    if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or
                        info.st_uid != os.getuid() or info.st_gid != os.getgid()):
                        raise OSError("Unsupported startup file")
                    return (info.st_ino, info.st_mtime_ns, stat.S_IMODE(info.st_mode), file.read())
            except FileNotFoundError:
                return (None, None, 0o600, b"")

        def effective_profile():
            return next((path for path in profiles if path.is_file() and os.access(path, os.R_OK)), profiles[-1])

        def edit_hook(path, add):
            snapshot = file_snapshot(path)
            contents = snapshot[3]
            if hook in contents and contents.count(hook_begin) == contents.count(hook_end) == 1:
                new_contents = contents if add else contents.replace(hook, b"", 1)
            elif hook_begin in contents or hook_end in contents:
                raise OSError("Managed Bash block has been modified")
            else:
                new_contents = hook + contents if add else contents
            if new_contents == contents:
                return
            if snapshot[0] is not None and not os.access(path, os.W_OK):
                raise OSError("Startup file is read-only")
            if add and subprocess.run([bash, "--noprofile", "--norc", "-n"], input=new_contents,
                                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=2).returncode:
                raise OSError("Bash startup file failed syntax check")
            atomic_write(path, new_contents, snapshot[2], snapshot)

        def bash_session_supported():
            shell = home / ".termux/shell"
            try:
                return not os.path.lexists(shell) or shell.resolve(strict=True) == bash.resolve(strict=True)
            except (OSError, RuntimeError):
                return False

        def hook_installed():
            try:
                return bash_session_supported() and all(
                    hook in file_snapshot(path)[3] for path in (effective_profile(), startup_files[-1])
                )
            except (OSError, RuntimeError):
                return False

        def register_hook():
            if not bash_session_supported():
                return
            for path in (effective_profile(), startup_files[-1]):
                with contextlib.suppress(OSError, subprocess.TimeoutExpired):
                    edit_hook(path, True)

        def remove_hooks():
            ok = True
            for path in startup_files:
                try:
                    edit_hook(path, False)
                except (OSError, subprocess.TimeoutExpired):
                    ok = False
            return ok

        def request_wake(enabled):
            command = "termux-wake-lock" if enabled else "termux-wake-unlock"
            try:
                success = subprocess.run([prefix / "bin" / command], stdin=subprocess.DEVNULL,
                                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                         timeout=2).returncode == 0
                if success and enabled:
                    atomic_write(wake_path, b"requested\n")
                elif success:
                    wake_path.unlink(missing_ok=True)
                return success
            except (OSError, subprocess.TimeoutExpired):
                return False

        def player_binary():
            probe = subprocess.run([bash, "--noprofile", "--norc", "-c", "command -v mpv"],
                                   capture_output=True, text=True, timeout=2)
            if probe.returncode == 0:
                path = Path(probe.stdout.strip())
                if path.is_absolute() and path.is_file() and os.access(path, os.X_OK):
                    return path
            return None

        def make_audio():
            if audio_path.is_file():
                return
            with tempfile.NamedTemporaryFile(dir=root, delete=False) as tmp:
                tmp_path = Path(tmp.name)
                try:
                    with wave.open(tmp, "wb") as wav:
                        wav.setparams((1, 2, 44100, 0, "NONE", "not compressed"))
                        wav.writeframes(bytes(8 * 44100 * 2))
                    tmp.flush()
                    os.fsync(tmp.fileno())
                    os.replace(tmp_path, audio_path)
                finally:
                    tmp_path.unlink(missing_ok=True)

        def process_start(pid):
            try:
                fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
                return None if fields[0] == "Z" else fields[19]
            except FileNotFoundError:
                return None

        @contextlib.contextmanager
        def player_connection(instance):
            with socket.socket(socket.AF_UNIX) as conn:
                conn.settimeout(0.4)
                conn.connect(os.fspath(socket_path))
                peer, uid, _ = struct.unpack("3i", conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
                if uid != os.getuid() or peer != instance["pid"] or process_start(peer) != instance["start"]:
                    raise ValueError("Unexpected mpv peer")
                with conn.makefile("rb") as reader:
                    yield conn, reader

        def property_value(conn, reader, name):
            request = {"command": ["get_property", name], "request_id": 1}
            conn.sendall(json.dumps(request).encode() + b"\n")
            deadline = time.monotonic() + 0.4
            while time.monotonic() < deadline:
                reply = json.loads(reader.readline(4096))
                if reply.get("request_id") == 1:
                    return reply.get("data") if reply.get("error") == "success" else None
            raise TimeoutError("mpv IPC reply timed out")

        def confirm_stopped(instance):
            if process_start(instance["pid"]) == instance["start"]:
                return False
            if os.path.lexists(socket_path):
                if not stat.S_ISSOCK(socket_path.lstat().st_mode):
                    return False
                with socket.socket(socket.AF_UNIX) as conn:
                    conn.settimeout(0.4)
                    try:
                        conn.connect(os.fspath(socket_path))
                        return False
                    except OSError as error:
                        if error.errno not in (errno.ECONNREFUSED, errno.ENOENT):
                            raise
                socket_path.unlink(missing_ok=True)
            instance_path.unlink(missing_ok=True)
            return True

        def playback(stop=False):
            try:
                if not instance_path.exists():
                    return "unknown" if os.path.lexists(socket_path) else "off"
                instance = json.loads(instance_path.read_bytes())
                if (not isinstance(instance, dict) or type(instance.get("pid")) is not int or
                    instance["pid"] <= 0 or not isinstance(instance.get("start"), str)):
                    return "unknown"
                if confirm_stopped(instance):
                    return "off"
                with player_connection(instance) as (conn, reader):
                    if property_value(conn, reader, "path") != os.fspath(audio_path):
                        return "unknown"
                    if stop:
                        conn.sendall(b'{"command":["quit"]}\n')
                    else:
                        driver = property_value(conn, reader, "current-ao")
                        first = property_value(conn, reader, "time-pos")
                        time.sleep(0.28)
                        second = property_value(conn, reader, "time-pos")
                        if driver and driver != "null" and isinstance(first, (int, float)) and isinstance(second, (int, float)):
                            if 0.02 < (second - first) % 8 < 2:
                                return "on"
                        return "unknown"
                for _ in range(12):
                    if confirm_stopped(instance):
                        return "off"
                    time.sleep(0.1)
            except (OSError, ValueError, IndexError, TypeError):
                pass
            return "unknown"

        def start_player():
            state = playback()
            if state != "off":
                return state
            player = player_binary()
            if player is None or not audio_path.is_file():
                return state
            # Block another launch if this process exits before the player identity is saved.
            write_json(instance_path, {})
            try:
                child = subprocess.Popen(
                    [player, "--no-config", "--no-video", "--loop-file=inf", "--no-terminal",
                     "--audio-fallback-to-null=no", f"--input-ipc-server={socket_path}", "--", audio_path],
                    stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                    start_new_session=True
                )
            except OSError:
                instance_path.unlink(missing_ok=True)
                return "off"
            started = process_start(child.pid)
            if started is None:
                child.poll()
                if os.path.lexists(socket_path):
                    return "unknown"
                instance_path.unlink(missing_ok=True)
                return "off"
            write_json(instance_path, {"pid": child.pid, "start": started})
            deadline = time.monotonic() + 2.5
            while time.monotonic() < deadline:
                child.poll()
                if os.path.lexists(socket_path) or child.returncode is not None:
                    state = playback()
                    if state != "unknown":
                        return state
                time.sleep(0.1)
            return "unknown"


        def install_status():
            with lock("install.lock") as available:
                if available is None:
                    return "running"
            if audio_path.is_file() and player_binary() is not None:
                return "none"
            return "failed" if install_path.exists() else "pending"

        def apt_guard():
            # APT calls this within the package transaction, before changing installed versions.
            rows = sys.stdin.read().splitlines()
            if not rows or rows[0] != "VERSION 2" or "" not in rows:
                return 1
            for row in rows[rows.index("") + 1:]:
                fields = row.split(maxsplit=4)
                if len(fields) != 5:
                    return 1
                _, old, _, new, operation = fields
                if operation == "**REMOVE**" or (old != "-" and old != new):
                    return 1
            return 0

        def pkg_install(install_lock_fd):
            pkg = prefix / "bin/pkg"
            sources = prefix / "etc/apt/sources.list.d/main.sources"
            pattern = r"^\s*URIs:\s+"
            if not sources.is_file():
                sources = prefix / "etc/apt/sources.list"
                pattern = r"^\s*deb\s+"
            # pkg only honors no-mirror-select when a current main source exists.
            current_source = next((line for line in sources.read_text().splitlines() if re.match(pattern, line)), "")
            if ("TERMUX_PKG_NO_MIRROR_SELECT" not in pkg.read_text() or
                not re.search(r"https?://\S+", current_source)):
                return False
            setup = prefix / "bin/termux-setup-package-manager"
            if setup.is_file():
                manager = subprocess.run([bash, "--noprofile", "--norc", "-c",
                                          'source "${'$'}1" && [ "${'$'}TERMUX_APP_PACKAGE_MANAGER" = apt ]', "_", setup],
                                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=2)
                if manager.returncode:
                    return False
            interpreter = os.fspath(prefix / "bin/python")
            command = shlex.join([interpreter, os.fspath(Path(__file__)), "apt-guard"])
            with tempfile.NamedTemporaryFile(mode="w", dir=root) as apt_config:
                apt_config.write('Acquire::http::Timeout "15"; Acquire::https::Timeout "15"; Acquire::Retries "0";\n')
                apt_config.flush()
                environment = dict(os.environ, TERMUX_PKG_NO_MIRROR_SELECT="1", DEBIAN_FRONTEND="noninteractive",
                                   APT_CONFIG=apt_config.name)
                result = subprocess.run(
                    [pkg, "install", "-y", "mpv", "--no-remove", "-o", "DPkg::Lock::Timeout=0",
                     "-o", "DPkg::Options::=--force-confold", "-o", f"DPkg::Pre-Install-Pkgs::={command}",
                     "-o", f"DPkg::Tools::Options::{interpreter}::Version=2"],
                    env=environment, pass_fds=(install_lock_fd,), umask=0o022,
                    stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
                )
            return result.returncode == 0

        def install_player(retry):
            with lock("install.lock") as installer:
                if installer is None:
                    return False
                with lock("runtime.lock", wait=8) as control:
                    if control is None:
                        return True
                    settings = read_config()
                    if not settings or not settings["silent"]:
                        return False
                    if retry != install_path.exists():
                        return False
                    player = player_binary()
                    if player is None:
                        atomic_write(install_path, b"attempted\n")
                # The App times out its wait independently and checks this lock before a retry.
                if player is None:
                    try:
                        installed = pkg_install(installer.fileno())
                    except (OSError, subprocess.TimeoutExpired):
                        installed = False
                    player = player_binary() if installed else None
                if player is None:
                    return False
                with lock("runtime.lock", wait=8) as control:
                    if control is None:
                        return True
                    make_audio()
                    install_path.unlink(missing_ok=True)
                    settings = read_config()
                    return bool(settings and settings["silent"] and start_player() == "off")

        def runtime_report(settings, state, wake=None, failed=False):
            return {"runtime": 1, "initialized": settings is not None, "wakeEnabled": settings["wake"] if settings else None,
                    "silentEnabled": settings["silent"] if settings else None, "shellHookReady": hook_installed(),
                    "playback": state, "install": install_status() if settings else "none",
                    "wakeRequestSucceeded": wake, "operationFailed": failed}

        def run(action):
            if action in ("install", "retry-install"):
                failed = install_player(action == "retry-install")
                with lock("runtime.lock", wait=8) as control:
                    if control is None:
                        raise OSError("Runtime lock unavailable")
                    return runtime_report(read_config(), playback(), failed=failed)
            with lock("runtime.lock", wait=8) as control:
                if control is None:
                    raise OSError("Runtime lock unavailable")
                if action == "uninstall":
                    settings = {"wake": False, "silent": False}
                    write_json(config_path, settings)
                    wake = request_wake(False) if wake_path.is_file() else None
                    state = playback(stop=True)
                    removed = remove_hooks()
                    return runtime_report(settings, state, wake, not removed or state != "off" or wake is False)
                settings = read_config()
                wake = None
                state = None
                if action == "initialize":
                    if settings is None:
                        settings = {"wake": True, "silent": True}
                        write_json(config_path, settings)
                    register_hook()
                if settings is None:
                    return runtime_report(None, "unknown")
                if action in ("auto", "initialize"):
                    if settings["wake"]:
                        wake = request_wake(True)
                    if settings["silent"]:
                        if action == "initialize":
                            with lock("install.lock") as available:
                                if available is not None and player_binary() is not None:
                                    make_audio()
                                    install_path.unlink(missing_ok=True)
                        state = start_player()
                    if action == "auto":
                        return None
                elif action in ("wake-on", "wake-off"):
                    settings["wake"] = action == "wake-on"
                    write_json(config_path, settings)
                    wake = request_wake(settings["wake"])
                elif action in ("silent-on", "silent-off"):
                    settings["silent"] = action == "silent-on"
                    write_json(config_path, settings)
                    if settings["silent"]:
                        with lock("install.lock") as available:
                            if available is not None and player_binary() is not None:
                                make_audio()
                                install_path.unlink(missing_ok=True)
                        state = start_player()
                    else:
                        state = playback(stop=True)
                failed = (action in ("initialize", "silent-on") and settings["silent"] and
                          state == "off" and audio_path.is_file())
                if state is None:
                    state = playback()
                return runtime_report(settings, state, wake, failed or wake is False)

        if __name__ == "__main__":
            action = sys.argv[1]
            # Exclude these commands from the existing proxy stop-by-name fallback.
            with contextlib.suppress(OSError):
                Path("/proc/self/comm").write_text("asph-runtime")
            if action == "apt-guard":
                sys.exit(apt_guard())
            try:
                report = run(action)
            except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
                print(f"Runtime command failed: {type(error).__name__}", file=sys.stderr)
                sys.exit(1)
            if action != "auto":
                print(json.dumps(report))
            if action == "uninstall" and report["operationFailed"]:
                sys.exit(1)
    """.trimIndent()
}
