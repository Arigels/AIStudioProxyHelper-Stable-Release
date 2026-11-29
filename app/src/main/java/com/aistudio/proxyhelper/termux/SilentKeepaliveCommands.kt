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

    fun command(action: RuntimeAction): String {
        val invocation = "exec $PYTHON $SCRIPT ${action.argument}"
        val missing = """printf '%s\n' '{"runtime":1,"initialized":false}'"""
        val check = if (action == RuntimeAction.STATUS) "if [ ! -f $SCRIPT ]; then $missing; exit; fi; " else ""
        return check + """
            set -e
            umask 077
            runtime_dir="${'$'}HOME/.asph-runtime"
            [ ! -L "${'$'}runtime_dir" ]
            if ! grep -qx '# asph-runtime sox' $SCRIPT 2>/dev/null; then
                mkdir -p "${'$'}runtime_dir"
                chmod 700 "${'$'}runtime_dir"
                tmp=${'$'}(mktemp "${'$'}runtime_dir/.runtime.XXXXXX")
                trap 'rm -f -- "${'$'}tmp"' EXIT
                cat > "${'$'}tmp" <<'ASPH_RUNTIME_SCRIPT'
        """.trimIndent() + "\n$runtimeScript\nASPH_RUNTIME_SCRIPT\n" + """
                mv -fT -- "${'$'}tmp" $SCRIPT
            fi
            $invocation
        """.trimIndent()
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
            operationFailed = json.optBoolean("operationFailed"),
            installPhase = json.optString("installPhase").takeIf { it.isNotBlank() }
        )
    }.getOrNull()

    private val runtimeScript = """
        # asph-runtime sox
        import contextlib
        import errno
        import fcntl
        import json
        import os
        import re
        import signal
        import shlex
        import socket
        import stat
        import struct
        import subprocess
        import sys
        import tempfile
        import time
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
        loop_path = root / "play-loop.json"
        playback_failed = root / "playback-failed"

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

        def valid_audio(path):
            # SoX may write WAVE_FORMAT_EXTENSIBLE on Python versions whose wave module
            # cannot open it. Validate the PCM header and the complete data chunk.
            try:
                with path.open("rb") as wav:
                    header = wav.read(12)
                    if len(header) != 12 or header[:4] != b"RIFF" or header[8:] != b"WAVE":
                        return False
                    file_size = path.stat().st_size
                    bytes_per_frame = 0
                    while wav.tell() + 8 <= file_size:
                        tag, size = struct.unpack("<4sI", wav.read(8))
                        end = wav.tell() + size
                        if end > file_size:
                            return False
                        if tag == b"fmt " and size >= 16:
                            encoding, channels, rate, _, alignment, _ = struct.unpack("<HHIIHH", wav.read(16))
                            if encoding in (1, 65534) and channels == 1 and rate == 8000:
                                bytes_per_frame = alignment
                        if tag == b"data":
                            return bytes_per_frame > 0 and size == 2400000 * bytes_per_frame
                        wav.seek(end + (size & 1))
            except OSError:
                pass
            return False

        def tools_ready():
            return all(os.access(prefix / "bin" / tool, os.X_OK) for tool in ("sox", "play-audio"))

        def ready():
            return tools_ready() and valid_audio(audio_path)

        def make_audio():
            fd, name = tempfile.mkstemp(dir=root, suffix=".wav")
            os.close(fd)
            tmp = Path(name)
            try:
                result = subprocess.run(
                    [prefix / "bin/sox", "-n", "-r", "8000", "-c", "1", tmp,
                     "synth", "300", "whitenoise", "vol", "0.0005"],
                    stdin=subprocess.DEVNULL, stdout=sys.stderr
                )
                if result.returncode:
                    return result.returncode
                if not valid_audio(tmp):
                    print("SoX output failed WAV validation", file=sys.stderr)
                    return 1
                os.replace(tmp, audio_path)
                return 0
            finally:
                tmp.unlink(missing_ok=True)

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

        def legacy_playback():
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
                    conn.sendall(b'{"command":["quit"]}\n')
                for _ in range(12):
                    if confirm_stopped(instance):
                        return "off"
                    time.sleep(0.1)
            except (OSError, ValueError, IndexError, TypeError):
                pass
            return "unknown"

        def loop_pid():
            try:
                instance = json.loads(loop_path.read_bytes())
                pid = instance["pid"]
                if type(pid) is not int or pid <= 0 or process_start(pid) != instance["start"]:
                    return None
                args = Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0")
                return pid if args[1:] == [os.fsencode(__file__), b"play-loop", b""] else None
            except (OSError, ValueError, KeyError, TypeError):
                return None

        def playback(stop=False):
            if playback_failed.exists() and not stop:
                return "off"
            with lock("playback.lock") as available:
                if available is not None:
                    return "off"
            pid = loop_pid()
            if pid is None:
                return "unknown"
            if not stop:
                return "on"
            with contextlib.suppress(ProcessLookupError):
                os.kill(pid, signal.SIGTERM)
            with lock("playback.lock", wait=4) as available:
                return "off" if available is not None else "unknown"

        def play_loop():
            with lock("playback.lock") as available:
                if available is None:
                    return
                stopping = False

                def stop(_signum, _frame):
                    nonlocal stopping
                    stopping = True

                signal.signal(signal.SIGTERM, stop)
                try:
                    while not stopping and (read_config() or {}).get("silent"):
                        started = time.monotonic()
                        with tempfile.TemporaryFile(dir=root) as diagnostic:
                            with subprocess.Popen(
                                [prefix / "bin/play-audio", audio_path], stdin=subprocess.DEVNULL,
                                stdout=diagnostic, stderr=subprocess.STDOUT,
                                pass_fds=(available.fileno(),)
                            ) as child:
                                write_json(loop_path, {"pid": os.getpid(), "start": process_start(os.getpid())})
                                while not stopping and child.poll() is None:
                                    time.sleep(0.1)
                                if stopping and child.poll() is None:
                                    child.terminate()
                                    try:
                                        child.wait(timeout=2)
                                    except subprocess.TimeoutExpired:
                                        child.kill()
                                        child.wait()
                                if not stopping and (child.returncode or time.monotonic() - started < 1):
                                    diagnostic.seek(max(0, diagnostic.tell() - 8192))
                                    atomic_write(playback_failed, diagnostic.read() or b"play-audio failed\n")
                                    break
                except (OSError, ValueError) as error:
                    atomic_write(playback_failed, str(error).encode())
                finally:
                    loop_path.unlink(missing_ok=True)

        def start_player():
            state = playback()
            if state != "off" or not ready() or playback_failed.exists():
                return state
            child = subprocess.Popen(
                [prefix / "bin/python", __file__, "play-loop"], stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True
            )
            deadline = time.monotonic() + 1.5
            observed = None
            while time.monotonic() < deadline and child.poll() is None:
                state = playback()
                if state == "on":
                    observed = observed or time.monotonic()
                    if time.monotonic() - observed >= 0.35:
                        return state
                time.sleep(0.05)
            if playback_failed.exists():
                sys.stderr.buffer.write(playback_failed.read_bytes()[-8192:])
            return playback()

        def install_status():
            with lock("install.lock") as available:
                if available is None:
                    return "running"
            if install_path.exists() or playback_failed.exists():
                return "failed"
            return "none" if ready() else "pending"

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
            atomic_write(install_path, b"update")
            current_source = next((line for line in sources.read_text().splitlines() if re.match(pattern, line)), "")
            if ("TERMUX_PKG_NO_MIRROR_SELECT" not in pkg.read_text() or
                not re.search(r"https?://\S+", current_source)):
                print("Termux source configuration check failed", file=sys.stderr)
                return 1
            setup = prefix / "bin/termux-setup-package-manager"
            if setup.is_file():
                manager = subprocess.run([bash, "--noprofile", "--norc", "-c",
                                          'source "${'$'}1" && [ "${'$'}TERMUX_APP_PACKAGE_MANAGER" = apt ]', "_", setup],
                                         stdin=subprocess.DEVNULL, stdout=sys.stderr, timeout=2)
                if manager.returncode:
                    return manager.returncode
            interpreter = os.fspath(prefix / "bin/python")
            guard = shlex.join([interpreter, os.fspath(Path(__file__)), "apt-guard"])
            with tempfile.NamedTemporaryFile(mode="w", dir=root) as apt_config:
                apt_config.write('Acquire::http::Timeout "15"; Acquire::https::Timeout "15"; Acquire::Retries "0";\n')
                apt_config.flush()
                environment = dict(os.environ, TERMUX_PKG_NO_MIRROR_SELECT="1", DEBIAN_FRONTEND="noninteractive",
                                   APT_CONFIG=apt_config.name)
                for phase, args in (
                    ("update", ["update"]),
                    ("install", ["install", "-y", "sox", "play-audio", "--no-remove", "-o", "DPkg::Lock::Timeout=0",
                                 "-o", "DPkg::Options::=--force-confold", "-o", f"DPkg::Pre-Install-Pkgs::={guard}",
                                 "-o", f"DPkg::Tools::Options::{interpreter}::Version=2"])
                ):
                    atomic_write(install_path, phase.encode())
                    result = subprocess.run([pkg, *args], env=environment, pass_fds=(install_lock_fd,),
                                            umask=0o022, stdin=subprocess.DEVNULL, stdout=sys.stderr)
                    if result.returncode:
                        return result.returncode
            return 0

        def install_player():
            with lock("install.lock") as installer:
                if installer is None:
                    raise OSError("Install lock unavailable")
                with lock("runtime.lock", wait=8) as control:
                    if control is None:
                        raise OSError("Runtime lock unavailable")
                    if not (read_config() or {}).get("silent"):
                        return 0
                    atomic_write(install_path, b"migration")
                    if not migrate_legacy():
                        return 1
                if not ready():
                    if not tools_ready():
                        code = pkg_install(installer.fileno())
                        if code:
                            return code
                    if not valid_audio(audio_path):
                        atomic_write(install_path, b"audio")
                        code = make_audio()
                        if code:
                            return code
                with lock("runtime.lock", wait=8) as control:
                    if control is None:
                        raise OSError("Runtime lock unavailable")
                    install_path.unlink(missing_ok=True)
                    playback_failed.unlink(missing_ok=True)
                    if (read_config() or {}).get("silent") and start_player() != "on":
                        atomic_write(install_path, b"playback")
                        return 1
                    return 0

        def migrate_legacy():
            if legacy_playback() == "off":
                return True
            print("Legacy App player stop failed", file=sys.stderr)
            return False

        def install_phase():
            try:
                return install_path.read_text()
            except FileNotFoundError:
                return "playback" if playback_failed.exists() else None

        def runtime_report(settings, state, wake=None, failed=False):
            return {"runtime": 1, "initialized": settings is not None, "wakeEnabled": settings["wake"] if settings else None,
                    "silentEnabled": settings["silent"] if settings else None, "shellHookReady": hook_installed(),
                    "playback": state, "install": install_status() if settings else "none",
                    "wakeRequestSucceeded": wake, "operationFailed": failed,
                    "installPhase": install_phase()}

        def run(action):
            if action in ("install", "retry-install"):
                try:
                    code = install_player()
                except (OSError, ValueError, subprocess.TimeoutExpired) as error:
                    print(f"Runtime install failed: {error}", file=sys.stderr)
                    code = 1
                return runtime_report(read_config(), playback(), failed=bool(code)), code
            with lock("runtime.lock", wait=8) as control:
                if control is None:
                    raise OSError("Runtime lock unavailable")
                settings = read_config()
                wake = None
                state = None
                if action == "initialize":
                    if settings is None:
                        settings = {"wake": True, "silent": True}
                        write_json(config_path, settings)
                    register_hook()
                if settings is None:
                    return runtime_report(None, "unknown"), 0
                if action in ("auto", "initialize") and settings["wake"]:
                    wake = request_wake(True)
                if action in ("wake-on", "wake-off"):
                    settings["wake"] = action == "wake-on"
                    write_json(config_path, settings)
                    wake = request_wake(settings["wake"])
                if action in ("silent-on", "silent-off"):
                    settings["silent"] = action == "silent-on"
                    write_json(config_path, settings)
                if action in ("auto", "initialize", "status", "silent-on", "silent-off"):
                    legacy_stopped = migrate_legacy()
                    if action == "silent-off":
                        state = playback(stop=True)
                    if not legacy_stopped:
                        # Keep a newer install phase intact when another request is active.
                        with lock("install.lock") as available:
                            if available is not None:
                                atomic_write(install_path, b"migration")
                        return runtime_report(settings, "unknown", wake, True), 1
                    with lock("install.lock") as available:
                        if available is not None and install_phase() in ("attempted", "migration"):
                            install_path.unlink(missing_ok=True)
                    if action != "silent-off" and settings["silent"] and ready() and not install_path.exists():
                        state = start_player()
                if state is None:
                    state = playback()
                failed = wake is False or (action == "silent-off" and state != "off")
                if action in ("initialize", "silent-on") and settings["silent"] and playback_failed.exists():
                    failed = True
                    sys.stderr.buffer.write(playback_failed.read_bytes()[-8192:])
                return runtime_report(settings, state, wake, failed), int(failed)

        if __name__ == "__main__":
            action = sys.argv[1]
            # Exclude these commands from the proxy stop-by-name fallback.
            with contextlib.suppress(OSError):
                Path("/proc/self/comm").write_text("asph-runtime")
            if action == "apt-guard":
                sys.exit(apt_guard())
            if action == "play-loop":
                play_loop()
                sys.exit()
            try:
                report, code = run(action)
            except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
                print(f"Runtime command failed: {error}", file=sys.stderr)
                sys.exit(1)
            if action != "auto":
                print(json.dumps(report))
            sys.exit(code if code >= 0 else 128 - code)
    """.trimIndent()
}
