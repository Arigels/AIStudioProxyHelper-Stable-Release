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
        require(action != RuntimeAction.STATUS)
        return """
            set -e
            umask 077
            runtime_dir="${'$'}HOME/.asph-runtime"
            [ ! -L "${'$'}runtime_dir" ] && [ ! -L $SCRIPT ] || exit 1
            if ! grep -qx '# asph-runtime B04' $SCRIPT 2>/dev/null; then
                mkdir -p "${'$'}runtime_dir"
                chmod 700 "${'$'}runtime_dir"
                tmp=${'$'}(mktemp "${'$'}runtime_dir/.runtime.XXXXXX")
                trap 'rm -f -- "${'$'}tmp"' EXIT
                cat > "${'$'}tmp" <<'ASPH_RUNTIME_SCRIPT'
        """.trimIndent() + "\n$runtimeScript\nASPH_RUNTIME_SCRIPT\n" + """
                mv -fT -- "${'$'}tmp" $SCRIPT
            fi
            exec $PYTHON $SCRIPT ${action.argument}
        """.trimIndent()
    }

    fun statusCommand(quote: (String) -> String): String {
        val missing = """printf '%s\n' '{"runtime":1,"wakeInstalled":false,"playback":"off","install":"absent"}'"""
        return "if [ ! -e \"\$HOME/.asph-runtime\" ] && [ ! -L \"\$HOME/.asph-runtime\" ]; then " +
            "$missing; else exec $PYTHON -I -S -B -c ${quote(runtimeScript)} status; fi"
    }

    fun parseReport(output: String): RuntimeReport? = runCatching {
        val json = JSONObject(output.trim())
        require(json.getInt("runtime") == 1)
        RuntimeReport(
            wakeInstalled = json.getBoolean("wakeInstalled"),
            silentEnabled = if (json.isNull("silentEnabled")) null else json.getBoolean("silentEnabled"),
            playback = when (json.getString("playback")) {
                "on" -> RuntimePlayback.ON
                "off" -> RuntimePlayback.OFF
                "unknown" -> RuntimePlayback.UNKNOWN
                else -> error("Unrecognized playback state")
            },
            install = when (json.getString("install")) {
                "absent" -> RuntimeInstall.ABSENT
                "installed" -> RuntimeInstall.INSTALLED
                "running" -> RuntimeInstall.RUNNING
                "failed" -> RuntimeInstall.FAILED
                "remove-pending" -> RuntimeInstall.REMOVE_PENDING
                else -> error("Unrecognized installation state")
            },
            installPhase = if (json.isNull("installPhase")) null else json.getString("installPhase")
        )
    }.getOrNull()

    private val runtimeScript = """
        # asph-runtime B04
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
        root = home / ".asph-runtime"
        script_path = root / "runtime.py"
        prefix = Path(os.environ["PREFIX"])
        bash = prefix / "bin/bash"
        config_path = root / "settings.json"
        instance_path = root / "player.json"
        audio_path = root / "silent.wav"
        socket_path = root / "mpv.sock"
        install_path = root / "install"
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
            snapshot = file_snapshot(config_path)
            if snapshot[0] is None:
                return {}
            settings = json.loads(snapshot[3])
            if not isinstance(settings, dict) or any(
                key in settings and type(settings[key]) is not bool
                for key in ("wake", "silent", "uninstalling")
            ):
                raise ValueError("Invalid runtime choices")
            return settings

        @contextlib.contextmanager
        def lock(name, wait=0, read_only=False):
            path = root / name
            flags = os.O_RDONLY if read_only else os.O_RDWR | os.O_CREAT
            try:
                handle = os.open(path, flags | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
            except FileNotFoundError:
                if not read_only:
                    raise
                yield True
                return
            with os.fdopen(handle, "rb") as fd:
                info = os.fstat(fd.fileno())
                if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
                    raise OSError("Unsupported runtime lock")
                deadline = time.monotonic() + wait
                mode = fcntl.LOCK_SH if read_only else fcntl.LOCK_EX
                while True:
                    try:
                        fcntl.flock(fd, mode | fcntl.LOCK_NB)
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

        def edit_hook(path, install):
            snapshot = file_snapshot(path)
            contents = snapshot[3]
            owned = hook in contents and contents.count(hook_begin) == contents.count(hook_end) == 1
            if install == owned:
                return
            if install and (hook_begin in contents or hook_end in contents):
                raise OSError("Managed Bash block has been modified")
            if snapshot[0] is not None and not os.access(path, os.W_OK):
                raise OSError("Startup file is read-only")
            new_contents = hook + contents if install else contents.replace(hook, b"", 1)
            if subprocess.run([bash, "--noprofile", "--norc", "-n"], input=new_contents,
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
                if not bash_session_supported():
                    return False
                for path in (effective_profile(), startup_files[-1]):
                    contents = file_snapshot(path)[3]
                    if hook not in contents or contents.count(hook_begin) != 1 or contents.count(hook_end) != 1:
                        return False
                return True
            except (OSError, RuntimeError):
                return False

        def register_hook():
            if not bash_session_supported():
                raise OSError("Termux does not use Bash")
            for path in (effective_profile(), startup_files[-1]):
                edit_hook(path, install=True)
            if not hook_installed():
                raise OSError("Managed Bash startup was not verified")

        def remove_unused_hook(settings):
            if not settings.get("wake") and "silent" not in settings:
                for path in startup_files:
                    # Skip files that cannot be established as owned regular files.
                    try:
                        file_snapshot(path)
                    except OSError:
                        continue
                    edit_hook(path, install=False)

        def request_wake():
            subprocess.run([prefix / "bin/termux-wake-lock"], stdin=subprocess.DEVNULL,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           timeout=2, check=True)

        def valid_audio(path):
            try:
                with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as wav:
                    info = os.fstat(wav.fileno())
                    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
                        return False
                    header = wav.read(12)
                    if len(header) != 12 or header[:4] != b"RIFF" or header[8:] != b"WAVE":
                        return False
                    riff_end = 8 + struct.unpack_from("<I", header, 4)[0]
                    if not 12 <= riff_end <= os.fstat(wav.fileno()).st_size:
                        return False
                    format_matches = False
                    while wav.tell() + 8 <= riff_end:
                        tag, size = struct.unpack("<4sI", wav.read(8))
                        end = wav.tell() + size + (size & 1)
                        if end > riff_end:
                            return False
                        if tag == b"fmt " and size >= 16:
                            encoding, channels, rate, _, alignment, bits = struct.unpack("<HHIIHH", wav.read(16))
                            format_matches = (encoding, channels, rate, alignment, bits) == (1, 1, 8000, 2, 16)
                        if tag == b"data":
                            return format_matches and size == 4800000
                        wav.seek(end)
            except (OSError, struct.error):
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
                    [prefix / "bin/sox", "-n", "-r", "8000", "-c", "1", "-b", "16", "-e", "signed-integer", tmp,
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

        def process_info(pid):
            try:
                fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
                return None if fields[0] == "Z" else (fields[19], int(fields[1]))
            except FileNotFoundError:
                return None

        def process_start(pid):
            info = process_info(pid)
            return info[0] if info else None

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

        def owned_socket():
            info = socket_path.lstat()
            return stat.S_ISSOCK(info.st_mode) and info.st_uid == os.getuid()

        def confirm_stopped(instance):
            if process_start(instance["pid"]) == instance["start"]:
                return False
            if os.path.lexists(socket_path):
                if not owned_socket():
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
                instance = json.loads(file_snapshot(instance_path)[3])
                if (not isinstance(instance, dict) or type(instance.get("pid")) is not int or
                    instance["pid"] <= 0 or not isinstance(instance.get("start"), str)):
                    return "unknown"
                if confirm_stopped(instance):
                    return "off"
                if not owned_socket():
                    return "unknown"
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

        def loop_identity():
            try:
                instance = json.loads(file_snapshot(loop_path)[3])
                pid = instance["pid"]
                started = instance["start"]
                if type(pid) is not int or pid <= 0 or not isinstance(started, str) or process_start(pid) != started:
                    return None
                args = Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0")
                if args == [os.fsencode(prefix / "bin/python"), os.fsencode(script_path), b"play-loop", b""]:
                    return instance
            except (OSError, ValueError, KeyError, TypeError, IndexError):
                pass
            return None

        def player_state(loop):
            pid, started = loop["pid"], loop["start"]
            try:
                child = loop.get("child")
                expected_start = loop.get("childStart")
                if "child" not in loop:
                    # v2.22 records the loop only. Read its actual child without migrating.
                    children = Path(f"/proc/{pid}/task/{pid}/children").read_text().split()
                    if not children:
                        return "gap"
                    if len(children) != 1:
                        return "unknown"
                    child = int(children[0])
                elif child is None:
                    return "gap"
                if type(child) is not int or child <= 0:
                    return "unknown"
                info = process_info(child)
                if info is None:
                    return "gap"
                if info[1] != pid or (expected_start is not None and info[0] != expected_start):
                    return "unknown"
                proc = Path(f"/proc/{child}")
                args = (proc / "cmdline").read_bytes().split(b"\0")
                player = prefix / "bin/play-audio"
                expected = [os.fsencode(player), os.fsencode(audio_path), b""]
                if args != expected or proc.stat().st_uid != os.getuid():
                    return "unknown"
                if not os.path.samestat((proc / "exe").stat(), player.stat()):
                    return "unknown"
                if process_info(child) == info and process_start(pid) == started:
                    return "on"
            except FileNotFoundError:
                return "gap"
            except (OSError, ValueError, IndexError):
                pass
            return "unknown"

        def playback(stop=False, read_only=False):
            for attempt in range(7):
                with lock("playback.lock", read_only=read_only) as available:
                    if available is not None:
                        return "unknown" if any(os.path.lexists(path) for path in (instance_path, socket_path)) else "off"
                loop = loop_identity()
                if loop is not None:
                    state = player_state(loop)
                    if not stop and state == "on":
                        return "on" if valid_audio(audio_path) else "unknown"
                    if stop and state in ("on", "gap"):
                        pid, started = loop["pid"], loop["start"]
                        with contextlib.suppress(ProcessLookupError):
                            if process_start(pid) == started:
                                os.kill(pid, signal.SIGTERM)
                        with lock("playback.lock", wait=4) as available:
                            return "off" if available is not None else "unknown"
                if attempt < 6:
                    time.sleep(0.075)
            return "unknown"

        def play_loop():
            with lock("playback.lock", wait=1) as available:
                if available is None:
                    return
                stopping = False

                def stop(_signum, _frame):
                    nonlocal stopping
                    stopping = True

                signal.signal(signal.SIGTERM, stop)
                try:
                    pid = os.getpid()
                    instance = {"pid": pid, "start": process_start(pid), "child": None}
                    write_json(loop_path, instance)
                    while not stopping and read_config().get("silent"):
                        started = time.monotonic()
                        with tempfile.TemporaryFile(dir=root) as diagnostic:
                            with subprocess.Popen(
                                [prefix / "bin/play-audio", audio_path], stdin=subprocess.DEVNULL,
                                stdout=diagnostic, stderr=subprocess.STDOUT,
                                pass_fds=(available.fileno(),)
                            ) as child:
                                try:
                                    instance.update(child=child.pid, childStart=process_start(child.pid))
                                    write_json(loop_path, instance)
                                    while not stopping and child.poll() is None:
                                        time.sleep(0.1)
                                finally:
                                    if child.poll() is None:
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
            if state != "off" or not ready() or os.path.lexists(playback_failed):
                return state
            child = subprocess.Popen(
                [prefix / "bin/python", script_path, "play-loop"], stdin=subprocess.DEVNULL,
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
                else:
                    observed = None
                time.sleep(0.05)
            return playback()

        def resume_player():
            if start_player() == "on":
                return True
            print("Installed player could not resume playback", file=sys.stderr)
            if os.path.lexists(playback_failed):
                sys.stderr.buffer.write(file_snapshot(playback_failed)[3][-8192:])
            return False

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
            guard = shlex.join([interpreter, os.fspath(script_path), "apt-guard"])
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

        def migrate_legacy():
            if legacy_playback() != "off":
                raise OSError("Legacy App player stop failed")

        def install_player(installer):
            with lock("runtime.lock", wait=8) as control:
                if control is None:
                    raise OSError("Runtime lock unavailable")
                if read_config().get("uninstalling"):
                    raise OSError("Pending uninstall must be completed")
                atomic_write(install_path, b"migration")
                migrate_legacy()
                if not valid_audio(audio_path) and playback(stop=True) != "off":
                    raise OSError("App player stop could not be verified")
            if not tools_ready():
                code = pkg_install(installer.fileno())
                if code:
                    return code
            if not valid_audio(audio_path):
                verify_player_file(audio_path)
                atomic_write(install_path, b"audio")
                code = make_audio()
                if code:
                    return code
            if not ready():
                raise OSError("Installed audio and tools could not be verified")
            with lock("runtime.lock", wait=8) as control:
                if control is None:
                    raise OSError("Runtime lock unavailable")
                settings = read_config()
                atomic_write(install_path, b"startup")
                register_hook()
                settings.setdefault("silent", False)
                write_json(config_path, settings)
                install_path.unlink(missing_ok=True)
                playback_failed.unlink(missing_ok=True)
                if settings["silent"]:
                    resume_player()
            return 0

        def verify_player_file(path):
            try:
                info = path.lstat()
            except FileNotFoundError:
                return
            if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
                raise OSError("Unsupported App player file")

        def uninstall_player(settings):
            settings.update(silent=False, uninstalling=True)
            write_json(config_path, settings)
            migrate_legacy()
            if playback(stop=True) != "off":
                raise OSError("App player stop could not be verified")
            paths = (audio_path, install_path, loop_path, playback_failed)
            for path in paths:
                # Reject linked or foreign files before removing files from the runtime directory.
                verify_player_file(path)
            for path in paths:
                path.unlink(missing_ok=True)
            settings.pop("silent")
            remove_unused_hook(settings)
            settings.pop("uninstalling")
            write_json(config_path, settings)

        def runtime_report(settings, installing=False):
            if settings.get("uninstalling"):
                install = "remove-pending"
            elif installing:
                install = "running"
            elif os.path.lexists(install_path):
                install = "failed"
            elif "silent" in settings and ready():
                install = "installed"
            else:
                install = "absent"
            phase = None
            if os.path.lexists(install_path):
                phase = file_snapshot(install_path)[3].decode() or None
            return {"runtime": 1, "wakeInstalled": bool(settings.get("wake") and hook_installed()),
                    "silentEnabled": settings.get("silent"), "playback": playback(read_only=True),
                    "install": install, "installPhase": phase}

        def runtime_state():
            with lock("install.lock", read_only=True) as available:
                installing = available is None
            return runtime_report(read_config(), installing=installing)

        def run(action):
            if action in ("install", "uninstall"):
                # The order is install lock, then control lock. Startup probes without waiting.
                with lock("install.lock", wait=8) as installer:
                    if installer is None:
                        raise OSError("Install lock unavailable")
                    if action == "install":
                        return install_player(installer)
                    with lock("runtime.lock", wait=8) as control:
                        if control is None:
                            raise OSError("Runtime lock unavailable")
                        uninstall_player(read_config())
                    return 0
            with lock("runtime.lock", wait=8) as control:
                if control is None:
                    raise OSError("Runtime lock unavailable")
                settings = read_config()
                if action == "install-wake":
                    register_hook()
                    settings["wake"] = True
                    write_json(config_path, settings)
                if action == "uninstall-wake":
                    settings.pop("wake", None)
                    write_json(config_path, settings)
                    remove_unused_hook(settings)
                if action == "auto" and settings.get("wake"):
                    try:
                        request_wake()
                    except (OSError, subprocess.SubprocessError) as error:
                        print(f"Wake request failed: {error}", file=sys.stderr)
                if action in ("silent-on", "silent-off"):
                    if settings.get("uninstalling") or "silent" not in settings:
                        raise OSError("App player is not installed")
                    enabled = action == "silent-on"
                    if enabled and not ready():
                        raise OSError("Installed audio or tools are unavailable")
                    settings["silent"] = enabled
                    write_json(config_path, settings)
                    if not enabled:
                        migrate_legacy()
                        return int(playback(stop=True) != "off")
                    playback_failed.unlink(missing_ok=True)
                if action in ("auto", "silent-on") and settings.get("silent") and ready():
                    with lock("install.lock", read_only=True) as available:
                        if available is None:
                            return int(action == "silent-on")
                        migrate_legacy()
                        return int(not resume_player())
            return 0

        if __name__ == "__main__":
            action = sys.argv[1]
            try:
                try:
                    info = root.lstat()
                except FileNotFoundError:
                    if action == "status":
                        print(json.dumps(runtime_report({})))
                        sys.exit()
                    raise
                if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
                    raise OSError("Unsupported runtime directory")
                if action == "status":
                    print(json.dumps(runtime_state()))
                    sys.exit()
                os.umask(0o077)
                # Exclude these commands from the proxy stop-by-name fallback.
                with contextlib.suppress(OSError):
                    Path("/proc/self/comm").write_text("asph-runtime")
                if action == "apt-guard":
                    sys.exit(apt_guard())
                if action == "play-loop":
                    play_loop()
                    sys.exit()
                try:
                    code = run(action)
                except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
                    print(f"Runtime command failed: {error}", file=sys.stderr)
                    code = 1
                if action != "auto":
                    print(json.dumps(runtime_state()))
                sys.exit(code if code >= 0 else 128 - code)
            except (OSError, ValueError, RuntimeError) as error:
                print(f"Runtime state could not be verified: {error}", file=sys.stderr)
                sys.exit(1)
    """.trimIndent()
}
