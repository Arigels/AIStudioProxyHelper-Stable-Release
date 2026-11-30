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

    fun command(action: RuntimeAction, quote: (String) -> String): String =
        "exec $PYTHON -I -S -B -c ${quote(runtimeScript)} ${action.argument}"

    fun parseReport(output: String): RuntimeReport? = runCatching {
        val json = JSONObject(output.trim())
        require(json.getInt("runtime") == 1)
        RuntimeReport(
            wakeInstalled = json.opt("wakeInstalled") as? Boolean,
            silentEnabled = json.opt("silentEnabled") as? Boolean,
            playback = when (json.getString("playback")) {
                "on" -> RuntimePlayback.ON
                "off" -> RuntimePlayback.OFF
                "unknown" -> RuntimePlayback.UNKNOWN
                else -> error("Unrecognized playback state")
            },
            install = when (json.getString("install")) {
                "needs-mpv" -> RuntimeInstall.NEEDS_MPV
                "installing-mpv" -> RuntimeInstall.INSTALLING_MPV
                "mpv-failed" -> RuntimeInstall.MPV_FAILED
                "needs-script" -> RuntimeInstall.NEEDS_SCRIPT
                "needs-autostart" -> RuntimeInstall.NEEDS_AUTOSTART
                "installed" -> RuntimeInstall.INSTALLED
                "remove-pending" -> RuntimeInstall.REMOVE_PENDING
                "external" -> RuntimeInstall.EXTERNAL
                "other" -> RuntimeInstall.OTHER
                "unknown" -> RuntimeInstall.UNKNOWN
                else -> error("Unrecognized installation state")
            },
            mpvAvailable = json.getBoolean("mpvAvailable"),
            wakeRefreshOk = json.opt("wakeRefreshOk") as? Boolean,
            failure = json.opt("failure") as? String
        )
    }.getOrNull()

    private val runtimeScript = """
        # asph-runtime mpv B04-patch1
        import contextlib
        import errno
        import fcntl
        import hashlib
        import random
        import wave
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
        launcher_path = root / "runtime.py"
        script_path = root / "mpv-runtime.py"
        prefix = Path(os.environ["PREFIX"])
        bash = prefix / "bin/bash"
        config_path = root / "settings.json"
        instance_path = root / "mpv-player.json"
        legacy_player = root / "player.json"
        audio_path = root / "silent.wav"
        socket_path = root / "mpv.sock"
        install_path = root / "mpv-install"
        mpv_marker = root / "mpv-ready"
        mpv = prefix / "bin/mpv"
        wake_result = root / "mpv-wake.json"
        loop_path = root / "play-loop.json"
        legacy_install = root / "install"
        legacy_failure = root / "playback-failed"
        WAKE_INTERVAL = 600
        legacy_hashes = {
            "eca335fb09ca94ff25ed6d8c8b20139730449f18ad712e35df92ceb10247e152",
            "edbe080bb20aa3823fa10e931e56bf3466de39b5437147bd97998b1ad2c72e61",
            "b0031859ec247c9bc4fdd64027a96edd14319e5368e2b9e396b120041db7ec80",
            "27989b505b8f256713fb1526cf3c1ef50d377b1d190026d508756b75a965dfb7",
        }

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
            tmp_path = None
            try:
                with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
                    tmp_path = Path(tmp.name)
                    os.fchmod(tmp.fileno(), mode)
                    tmp.write(data)
                    tmp.flush()
                    os.fsync(tmp.fileno())
                if expected is not None and file_snapshot(path) != expected:
                    raise OSError("Managed file changed during update")
                os.replace(tmp_path, path)
            finally:
                if tmp_path is not None:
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
                for key in ("wake", "silent", "uninstalling", "mpvManaged")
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
                    if info.st_size > 1024 * 1024:
                        raise OSError("State or startup file is too large")
                    return (info.st_ino, info.st_mtime_ns, stat.S_IMODE(info.st_mode), file.read())
            except FileNotFoundError:
                return (None, None, 0o600, b"")

        def effective_profile():
            return next((path for path in profiles if path.is_file() and os.access(path, os.R_OK)), profiles[-1])

        def edit_hook(path, install):
            snapshot = file_snapshot(path)
            contents = snapshot[3]
            owned = hook in contents and contents.count(hook_begin) == contents.count(hook_end) == 1
            if not owned and (hook_begin in contents or hook_end in contents):
                raise OSError("Managed Bash block has been modified")
            if install == owned:
                return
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
            if settings.get("wake") or settings.get("mpvManaged") and "silent" in settings:
                return
            for path in startup_files:
                edit_hook(path, install=False)
            if any(hook_begin in file_snapshot(path)[3] for path in startup_files):
                raise OSError("Managed Bash startup was not removed")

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

        def runtime_source():
            if "__file__" in globals():
                return Path(__file__).read_bytes()
            return (sys.orig_argv[sys.orig_argv.index("-c") + 1] + "\n").encode()

        def launcher_source():
            digest = hashlib.sha256(runtime_source()).hexdigest()
            return (
                "# asph-runtime shared launch\n"
                "import hashlib, json, os, subprocess, sys\n"
                "from pathlib import Path\n"
                "root = Path(__file__).parent\n"
                "try:\n"
                "    player = root / 'mpv-runtime.py'\n"
                "    if player.is_file() and not player.is_symlink():\n"
                "        code = player.read_bytes()\n"
                f"        if hashlib.sha256(code).hexdigest() == {digest!r}:\n"
                "            sys.argv = [str(player), 'auto']\n"
                "            exec(compile(code, str(player), 'exec'), {'__name__': '__main__', '__file__': str(player)})\n"
                "            sys.exit()\n"
                "    config = root / 'settings.json'\n"
                "    if not config.is_symlink() and json.loads(config.read_bytes()).get('wake') is True:\n"
                "        subprocess.run([Path(os.environ['PREFIX']) / 'bin/termux-wake-lock'], timeout=2)\n"
                "except (OSError, ValueError, subprocess.SubprocessError):\n"
                "    pass\n"
            ).encode()

        def launcher_kind():
            contents = file_snapshot(launcher_path)[3]
            if contents == launcher_source():
                return "current"
            if hashlib.sha256(contents).hexdigest() in legacy_hashes:
                return "legacy"
            return "unknown" if os.path.lexists(launcher_path) else "absent"

        def install_launcher():
            snapshot = file_snapshot(launcher_path)
            if launcher_kind() == "unknown":
                raise OSError("Shared runtime launcher is unrecognized")
            if snapshot[3] != launcher_source():
                atomic_write(launcher_path, launcher_source(), expected=snapshot)

        def root_ready(create=False):
            if create:
                root.mkdir(mode=0o700, exist_ok=True)
            try:
                info = root.lstat()
            except FileNotFoundError:
                return
            if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
                raise OSError("Unsupported runtime directory")

        def mpv_available():
            try:
                result = subprocess.run([mpv, "--no-config", "--version"], stdin=subprocess.DEVNULL,
                                        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=2)
                return result.returncode == 0 and result.stdout.startswith(b"mpv ")
            except (OSError, subprocess.SubprocessError):
                return False

        def make_audio():
            snapshot_exists = os.path.lexists(audio_path)
            if snapshot_exists:
                verify_player_file(audio_path)
            fd, name = tempfile.mkstemp(dir=root, suffix=".wav")
            os.close(fd)
            tmp = Path(name)
            try:
                rng = random.Random()
                samples = struct.pack("<8000h", *(rng.randint(-16, 16) for _ in range(8000)))
                with wave.open(os.fspath(tmp), "wb") as wav:
                    wav.setparams((1, 2, 8000, 300 * 8000, "NONE", "not compressed"))
                    for _ in range(300):
                        wav.writeframesraw(samples)
                if not valid_audio(tmp):
                    raise OSError("Invalid App audio")
                if os.path.lexists(audio_path) != snapshot_exists:
                    raise OSError("Audio file changed during preparation")
                if snapshot_exists:
                    verify_player_file(audio_path)
                os.replace(tmp, audio_path)
            finally:
                tmp.unlink(missing_ok=True)

        def verify_player_file(path):
            try:
                info = path.lstat()
            except FileNotFoundError:
                return
            if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
                raise OSError("Unsupported App player file")

        def process_info(pid):
            try:
                fields = (Path("/proc") / str(pid) / "stat").read_text().rsplit(")", 1)[1].split()
                return None if fields[0] == "Z" else (fields[19], int(fields[1]))
            except (FileNotFoundError, ProcessLookupError):
                return None

        def process_args(pid):
            proc = Path("/proc") / str(pid)
            if proc.stat().st_uid != os.getuid():
                raise ValueError("Unexpected process owner")
            return (proc / "cmdline").read_bytes().decode(errors="surrogateescape").rstrip("\0").split("\0")

        def process_matches(pid, started, args, executable):
            info = process_info(pid)
            if info is None or info[0] != started:
                return False
            if process_args(pid) != list(map(os.fspath, args)):
                raise ValueError("Unexpected runtime command")
            if not os.path.samestat((Path("/proc") / str(pid) / "exe").stat(), executable.stat()):
                raise ValueError("Unexpected runtime executable")
            return process_info(pid) == info

        @contextlib.contextmanager
        def player_connection(path, pid, started):
            info = path.lstat()
            if (not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.getuid() or
                path.parent.stat().st_uid != os.getuid() or path.parent.stat().st_mode & 0o077):
                raise ValueError("mpv socket is not private")
            with socket.socket(socket.AF_UNIX) as conn:
                conn.settimeout(0.25)
                conn.connect(os.fspath(path))
                peer, uid, _ = struct.unpack("3i", conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
                if uid != os.getuid() or peer != pid or (process_info(peer) or (None,))[0] != started:
                    raise ValueError("Unexpected mpv peer")
                with conn.makefile("rb") as reader:
                    yield conn, reader

        def property_value(conn, reader, name):
            request = {"command": ["get_property", name], "request_id": 1}
            conn.sendall(json.dumps(request).encode() + b"\n")
            deadline = time.monotonic() + 0.25
            while time.monotonic() < deadline:
                reply = json.loads(reader.readline(4096))
                if reply.get("request_id") == 1:
                    return reply.get("data") if reply.get("error") == "success" else None
            raise TimeoutError("mpv IPC reply timed out")

        def progressing(sock, pid, started, audio, expected_backend=None):
            if not valid_audio(audio):
                return False
            with player_connection(sock, pid, started) as (conn, reader):
                backend = property_value(conn, reader, "current-ao")
                if (not backend or backend == "null" or expected_backend and backend != expected_backend or
                    property_value(conn, reader, "path") != os.fspath(audio) or
                    property_value(conn, reader, "pause") is not False):
                    return False
                first = property_value(conn, reader, "time-pos")
                time.sleep(0.25)
                second = property_value(conn, reader, "time-pos")
                return (type(first) in (int, float) and type(second) in (int, float) and
                        (second > first or first > 299 and second < 1) and
                        property_value(conn, reader, "pause") is False)

        def existing_keepalive(settings, launcher, startup):
            legacy = (legacy_player, loop_path, legacy_install, legacy_failure)
            if not settings.get("mpvManaged") and (
                "silent" in settings or settings.get("uninstalling") or any(os.path.lexists(path) for path in legacy)
            ):
                if launcher == "legacy":
                    for path in legacy:
                        verify_player_file(path)
                    return "other", "unknown"
                return "unknown", "unknown"
            if any(os.path.lexists(path) for path in legacy):
                return "unknown", "unknown"
            if launcher == "unknown":
                return "unknown", "unknown"

            external_path = home / ".keepalive.sh"
            external = file_snapshot(external_path)
            startup_text = "\n".join(content.decode().replace(hook.decode(), "") for content in startup)
            external_text = external[3].decode()
            configs = "\n".join(line for line in (external_text + "\n" + startup_text).splitlines()
                                if not line.lstrip().startswith("#"))
            has_external = external[0] is not None or ".keepalive.sh" in configs
            player_word = r"(?<![\w.-])(?:play-audio|ffplay|aplay|paplay|cvlc|sox|play)(?![\w.-])"
            keepalive_word = r"(?:keepalive|silent|silence|quiet|mute|inaudible)"
            is_loop = r"(?:\bwhile\b|--loop-file|--loop-playlist|(?:^|\s)-loop(?:\s|=))"
            if re.search(player_word, configs) and re.search(is_loop, configs) and (
                has_external or re.search(keepalive_word, configs, re.I)
            ):
                return "other", "unknown"

            variables = {"HOME": os.fspath(home), "PREFIX": os.fspath(prefix)}
            external_mpv = False
            for line in configs.splitlines():
                try:
                    parser = shlex.shlex(line, posix=True, punctuation_chars=True)
                    parser.whitespace_split = True
                    tokens = list(parser)
                except ValueError:
                    continue
                if not tokens:
                    continue
                assignment = re.fullmatch(r"([A-Za-z_]\w*)=(.+)", tokens[-1])
                if assignment and (len(tokens) == 1 or tokens[0] in ("export", "local", "readonly")):
                    variables[assignment[1]] = assignment[2]
                if re.search(r"(?<![\w.-])mpv(?:-x)?(?![\w.-])", line) and any(
                    token in ("--loop-file=inf", "--loop-file", "--loop-playlist=inf", "--loop=inf") for token in tokens
                ):
                    for token in (value for value in tokens if not value.startswith("-")):
                        for _ in range(3):
                            token = re.sub(r"\${'$'}\{([A-Za-z_]\w*)\}|\${'$'}([A-Za-z_]\w*)",
                                           lambda m: variables.get(m[1] or m[2], m[0]), token)
                        if token.startswith("~/"):
                            token = os.fspath(home / token[2:])
                        path = Path(token)
                        if path.is_absolute() and path.suffix.lower() == ".wav" and valid_audio(path):
                            external_mpv = True

            # Ordinary mpv sessions and installed packages do not establish a keepalive.
            for proc in Path("/proc").iterdir():
                if not proc.name.isdecimal():
                    continue
                try:
                    if proc.stat().st_uid != os.getuid():
                        continue
                    pid = int(proc.name)
                    args = process_args(pid)
                    exe = Path(args[0]).name
                    if exe in ("mpv", "mpv-x") and any(
                        arg in ("--loop-file=inf", "--loop-file", "--loop-playlist=inf", "--loop=inf") for arg in args
                    ):
                        for arg in args[1:]:
                            track = Path(arg)
                            if not (track.is_absolute() and track.suffix.lower() == ".wav" and
                                    (re.search(keepalive_word, track.stem, re.I) or external_mpv) and valid_audio(track)):
                                continue
                            if track == audio_path and args == list(map(os.fspath, player_args())):
                                # Exact arguments alone do not prove this belongs to our worker.
                                instance = read_instance()
                                if instance and pid == instance.get("child"):
                                    continue
                                return "unknown", "unknown"
                            sock = next((Path(item.split("=", 1)[1]) for item in args
                                         if item.startswith("--input-ipc-server=")), None)
                            info = process_info(pid)
                            try:
                                if info and sock and sock.is_absolute() and progressing(sock, pid, info[0], track):
                                    return "external", "on"
                            except (OSError, ValueError, IndexError, TypeError):
                                pass
                            external_mpv = True
                    elif re.fullmatch(player_word, exe) and re.search(keepalive_word, " ".join(args[1:]), re.I):
                        info = process_info(pid)
                        if info and (os.fspath(external_path) in process_args(info[1]) or
                                     b"play-loop" in os.fsencode(" ".join(process_args(info[1])))):
                            return "other", "unknown"
                except (OSError, ValueError, IndexError, TypeError):
                    continue
            if external_mpv:
                return "external", "unknown"
            if has_external or re.search(r"(?:mpv|play-audio|termux-wake-unlock).*?(?:keepalive|silent|silence)", configs, re.I):
                return "unknown", "unknown"
            return None, None

        def inspect_startup():
            contents = [file_snapshot(path)[3] for path in startup_files]
            if any((hook_begin in data or hook_end in data) and
                   (hook not in data or data.count(hook_begin) != 1 or data.count(hook_end) != 1)
                   for data in contents):
                raise OSError("Managed Bash block has been modified")
            return contents

        def read_instance():
            contents = file_snapshot(instance_path)[3]
            if not contents:
                if os.path.lexists(instance_path):
                    raise ValueError("Empty player record")
                return None
            instance = json.loads(contents)
            if not isinstance(instance, dict):
                raise ValueError("Invalid player record")
            for pid_key, start_key in (("worker", "workerStart"), ("child", "childStart")):
                pid, started = instance[pid_key], instance[start_key]
                if type(pid) is not int or pid <= 0 or not isinstance(started, str) or not started.isdecimal():
                    raise ValueError("Invalid player identity")
            return instance

        def worker_args():
            return [prefix / "bin/python", "-I", "-S", "-B", script_path, "worker"]

        def player_args():
            return [mpv, "--no-config", "--ao=opensles", "--no-video", "--no-terminal", "--loop-file=inf",
                    "--input-ipc-server=" + os.fspath(socket_path), "--", audio_path]

        def identities(instance):
            worker = process_matches(instance["worker"], instance["workerStart"], worker_args(), prefix / "bin/python")
            child = process_matches(instance["child"], instance["childStart"], player_args(), mpv)
            if worker and child and (process_info(instance["child"]) or (None, None))[1] != instance["worker"]:
                raise ValueError("Unexpected mpv parent")
            return worker, child

        def stop_worker(instance):
            pid = instance["worker"]
            fd = None
            if hasattr(os, "pidfd_open") and hasattr(signal, "pidfd_send_signal"):
                try:
                    fd = os.pidfd_open(pid)
                except OSError as error:
                    if error.errno not in (errno.ENOSYS, errno.EINVAL, errno.EPERM, errno.EACCES):
                        raise
            try:
                if identities(instance)[0]:
                    if fd is None:
                        os.kill(pid, signal.SIGTERM)
                    else:
                        signal.pidfd_send_signal(fd, signal.SIGTERM)
            finally:
                if fd is not None:
                    os.close(fd)

        def clear_player_files(instance):
            if os.path.lexists(socket_path):
                if instance is None:
                    raise ValueError("Unidentified mpv socket")
                info = socket_path.lstat()
                if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.getuid():
                    raise ValueError("Unidentified mpv socket")
                with socket.socket(socket.AF_UNIX) as conn:
                    conn.settimeout(0.25)
                    try:
                        conn.connect(os.fspath(socket_path))
                    except OSError as error:
                        if error.errno not in (errno.ECONNREFUSED, errno.ENOENT):
                            raise
                    else:
                        raise ValueError("Socket still has a listener")
                socket_path.unlink(missing_ok=True)
            if instance is not None:
                instance_path.unlink(missing_ok=True)

        def playback(stop=False):
            try:
                with lock("playback.lock", read_only=True) as idle:
                    instance = read_instance()
                    if instance is None:
                        return "off" if idle is not None and not os.path.lexists(socket_path) else "unknown"
                    worker, child = identities(instance)
                    if not worker and not child and idle is not None and not os.path.lexists(socket_path):
                        if stop:
                            clear_player_files(instance)
                        return "off"
                    if not stop:
                        if worker and child and idle is None and progressing(
                            socket_path, instance["child"], instance["childStart"], audio_path, expected_backend="opensles"
                        ):
                            return "on"
                        return "unknown"
                if worker:
                    stop_worker(instance)
                elif child:
                    with player_connection(socket_path, instance["child"], instance["childStart"]) as (conn, _):
                        if instance == read_instance():
                            conn.sendall(b'{"command":["quit"]}\n')
                with lock("playback.lock", wait=7) as idle:
                    if idle is None or any(identities(instance)):
                        return "unknown"
                    clear_player_files(read_instance() or instance)
                    return "off"
            except (OSError, ValueError, IndexError, KeyError, TypeError):
                return "unknown"

        def wake_command(name):
            try:
                subprocess.run([prefix / "bin" / name], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=2, check=True)
                return True
            except (OSError, subprocess.SubprocessError):
                return False

        def refresh_wake(release=False):
            released = not release or wake_command("termux-wake-unlock")
            acquired = wake_command("termux-wake-lock")
            write_json(wake_result, {"ok": released and acquired})

        def stop_child(child):
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()

        def play_loop():
            with lock("playback.lock") as held:
                if held is None or os.path.lexists(socket_path) or os.path.lexists(instance_path):
                    return
                stopping = False

                def stop(_signum, _frame):
                    nonlocal stopping
                    stopping = True

                signal.signal(signal.SIGTERM, stop)
                refresh_wake()
                if stopping:
                    return
                next_wake = time.monotonic() + WAKE_INTERVAL
                commit_deadline = time.monotonic() + 16
                with subprocess.Popen(player_args(), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                      stderr=subprocess.DEVNULL, pass_fds=(held.fileno(),)) as child:
                    instance = None
                    try:
                        pid = os.getpid()
                        child_info = process_info(child.pid)
                        if child_info is None:
                            return
                        instance = {"worker": pid, "workerStart": process_info(pid)[0],
                                    "child": child.pid, "childStart": child_info[0]}
                        write_json(instance_path, instance)
                        while not stopping and child.poll() is None:
                            now = time.monotonic()
                            if commit_deadline is not None and now >= commit_deadline:
                                if read_config().get("silent") is not True:
                                    break
                                commit_deadline = None
                            if now >= next_wake and not stopping and child.poll() is None:
                                refresh_wake(release=True)
                                next_wake = time.monotonic() + WAKE_INTERVAL
                            time.sleep(0.5)
                    finally:
                        stop_child(child)
                        if instance is not None:
                            clear_player_files(instance)

        def start_player():
            if playback() == "on":
                return True
            if playback(stop=True) != "off":
                return False
            worker = subprocess.Popen(worker_args(), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                      stderr=subprocess.DEVNULL, start_new_session=True)
            deadline = time.monotonic() + 6
            while time.monotonic() < deadline and worker.poll() is None:
                if playback() == "on":
                    return True
                time.sleep(0.1)
            # Popen identifies only the worker launched above, including one without a written record.
            stop_child(worker)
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
            with tempfile.TemporaryDirectory(dir=root) as temporary, tempfile.NamedTemporaryFile(mode="w", dir=root) as apt_config:
                guard_path = Path(temporary) / "guard.py"
                atomic_write(guard_path, runtime_source())
                guard = shlex.join([interpreter, "-I", "-S", "-B", os.fspath(guard_path), "apt-guard"])
                apt_config.write('Acquire::http::Timeout "15"; Acquire::https::Timeout "15"; Acquire::Retries "0";\n')
                apt_config.flush()
                environment = dict(os.environ, TERMUX_PKG_NO_MIRROR_SELECT="1", DEBIAN_FRONTEND="noninteractive",
                                   APT_CONFIG=apt_config.name)
                for phase, args in (
                    ("update", ["update"]),
                    ("install", ["install", "-y", "mpv", "--no-remove", "-o", "DPkg::Lock::Timeout=0",
                                 "-o", "DPkg::Options::=--force-confold", "-o", f"DPkg::Pre-Install-Pkgs::={guard}",
                                 "-o", f"DPkg::Tools::Options::{interpreter}::Version=2"])
                ):
                    atomic_write(install_path, phase.encode())
                    result = subprocess.run([pkg, *args], env=environment, pass_fds=(install_lock_fd,),
                                            umask=0o022, stdin=subprocess.DEVNULL, stdout=sys.stderr)
                    if result.returncode:
                        return result.returncode
            return 0

        def runtime_report(settings, installing=False):
            report = {"runtime": 1, "wakeInstalled": None, "silentEnabled": None, "playback": "unknown",
                      "install": "unknown", "mpvAvailable": False, "wakeRefreshOk": None}
            try:
                startup = inspect_startup()
                launcher = launcher_kind()
                if launcher != "unknown":
                    report["wakeInstalled"] = bool(launcher != "absent" and settings.get("wake") and hook_installed())
                blocked, state = existing_keepalive(settings, launcher, startup)
                if blocked:
                    return dict(report, install=blocked, playback=state)
                script = file_snapshot(script_path)
                if script[0] is not None and script[3] != runtime_source():
                    return report
                state = playback()
                marker = file_snapshot(mpv_marker)
                if marker[0] is not None and marker[3] != b"verified\n":
                    return report
                phase = file_snapshot(install_path)
                if phase[0] is not None and phase[3] not in (b"update", b"install"):
                    return report
                if installing and phase[0] is not None:
                    return dict(report, install="installing-mpv", playback=state)
                if settings.get("uninstalling") and settings.get("mpvManaged"):
                    return dict(report, install="remove-pending", playback=state)
                if not settings.get("mpvManaged") and state != "off":
                    return report
                if os.path.lexists(audio_path):
                    verify_player_file(audio_path)
                available = mpv_available()
                if "silent" in settings and settings.get("mpvManaged"):
                    if script[0] is None or not valid_audio(audio_path) or launcher != "current":
                        return report
                    # Keep the owned installation manageable if a package was removed separately.
                    install = "installed" if hook_installed() else "unknown"
                elif script[0] is not None and valid_audio(audio_path) and settings.get("mpvManaged"):
                    install = "needs-autostart"
                elif available and (marker[0] is not None or phase[0] is not None):
                    install = "needs-script"
                elif phase[0] is not None:
                    install = "mpv-failed"
                else:
                    install = "needs-mpv"
                wake = None
                if install == "installed" and settings.get("silent"):
                    result = file_snapshot(wake_result)[3]
                    if result:
                        wake = json.loads(result).get("ok")
                        if type(wake) is not bool:
                            raise ValueError("Invalid wake result")
                return dict(report, install=install, playback=state, mpvAvailable=available,
                            silentEnabled=settings.get("silent"), wakeRefreshOk=wake)
            except (OSError, ValueError, RuntimeError, KeyError, TypeError):
                return report

        def runtime_state():
            with lock("install.lock", read_only=True) as available:
                installing = available is None
            return runtime_report(read_config(), installing=installing)

        def prepare_player(settings):
            if not valid_audio(audio_path):
                make_audio()
            snapshot = file_snapshot(script_path)
            atomic_write(script_path, runtime_source(), expected=snapshot)
            atomic_write(mpv_marker, b"verified\n")
            settings["mpvManaged"] = True
            write_json(config_path, settings)
            install_path.unlink(missing_ok=True)

        def activate_player(settings, install_startup=False):
            if not mpv_available() or not valid_audio(audio_path):
                raise RuntimeError("player")
            added = []
            try:
                if install_startup:
                    try:
                        install_launcher()
                        added = [path for path in (effective_profile(), startup_files[-1])
                                 if hook not in file_snapshot(path)[3]]
                        register_hook()
                    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
                        raise RuntimeError("startup") from error
                if not start_player():
                    raise RuntimeError("player")
                settings["silent"] = True
                write_json(config_path, settings)
            except (OSError, ValueError, RuntimeError, subprocess.SubprocessError):
                if playback(stop=True) == "off":
                    verify_player_file(wake_result)
                    wake_result.unlink(missing_ok=True)
                for path in added:
                    edit_hook(path, install=False)
                raise

        def uninstall_player(settings):
            settings["uninstalling"] = True
            write_json(config_path, settings)
            if playback(stop=True) != "off":
                raise RuntimeError("cleanup")
            paths = (script_path, audio_path, install_path, mpv_marker, wake_result)
            for path in paths:
                verify_player_file(path)
            if settings.get("wake") and not hook_installed():
                raise RuntimeError("cleanup")
            if not settings.get("wake"):
                remove_unused_hook({})
                if launcher_kind() == "current":
                    launcher_path.unlink()
            for path in paths:
                path.unlink(missing_ok=True)
            if any(os.path.lexists(path) for path in (*paths, socket_path, instance_path)):
                raise RuntimeError("cleanup")
            settings.pop("silent", None)
            settings.pop("mpvManaged", None)
            settings.pop("uninstalling", None)
            write_json(config_path, settings)

        def change_wake(action):
            with lock("runtime.lock", wait=4) as control:
                if control is None:
                    raise RuntimeError("busy")
                settings = read_config()
                inspect_startup()
                launcher = launcher_kind()
                if launcher == "unknown":
                    raise RuntimeError("startup")
                if action == "install-wake":
                    if launcher == "absent":
                        if "silent" in settings and not settings.get("mpvManaged"):
                            raise RuntimeError("startup")
                        install_launcher()
                    register_hook()
                    settings["wake"] = True
                    write_json(config_path, settings)
                else:
                    if not ("silent" in settings or launcher == "legacy" and
                            any(os.path.lexists(path) for path in (legacy_player, loop_path, legacy_install, legacy_failure))):
                        remove_unused_hook(settings | {"wake": False})
                    settings.pop("wake", None)
                    write_json(config_path, settings)

        def run(action):
            if action in ("install-wake", "uninstall-wake"):
                change_wake(action)
                return
            if action == "auto":
                settings = read_config()
                if settings.get("wake"):
                    wake_command("termux-wake-lock")
                if settings.get("silent") is not True or not settings.get("mpvManaged"):
                    return
            wait = 0 if action == "auto" else 4
            # Installation and controls use the same lock ordering as earlier releases.
            with lock("install.lock", wait=wait) as installer:
                if installer is None:
                    if action == "auto":
                        return
                    raise RuntimeError("busy")
                with lock("runtime.lock", wait=wait) as control:
                    if control is None:
                        if action == "auto":
                            return
                        raise RuntimeError("busy")
                    settings = read_config()
                    report = runtime_report(settings)
                    stage = report["install"]
                    allowed = {
                        "install-mpv": ("needs-mpv", "mpv-failed"),
                        "prepare": ("needs-script",),
                        "autostart": ("needs-autostart",),
                        "auto": ("installed",),
                        "silent-on": ("installed",),
                        "silent-off": ("installed",),
                        "uninstall": ("installed", "remove-pending"),
                    }
                    if stage not in allowed[action]:
                        if action == "auto":
                            return
                        raise RuntimeError("state")
                    if action == "install-mpv" and report["mpvAvailable"]:
                        atomic_write(mpv_marker, b"verified\n")
                        install_path.unlink(missing_ok=True)
                        return
                    if action == "prepare":
                        prepare_player(settings)
                        return
                    if action == "autostart":
                        activate_player(settings, install_startup=True)
                        return
                    if action == "silent-on":
                        activate_player(settings)
                        return
                    if action == "silent-off":
                        if playback(stop=True) != "off":
                            raise RuntimeError("player")
                        settings["silent"] = False
                        write_json(config_path, settings)
                        return
                    if action == "uninstall":
                        uninstall_player(settings)
                        return
                    if action == "auto":
                        if settings.get("silent") and report["mpvAvailable"] and report["playback"] != "on":
                            start_player()
                        return
                    # Retain the install lock over the package transaction, including a delayed callback.
                    atomic_write(install_path, b"update")
                if pkg_install(installer.fileno()) or not mpv_available():
                    raise RuntimeError("mpv")
                atomic_write(mpv_marker, b"verified\n")
                install_path.unlink(missing_ok=True)

        def main(action):
            if action == "apt-guard":
                return apt_guard()
            root_ready()
            if action == "status":
                print(json.dumps(runtime_state()))
                return 0
            os.umask(0o077)
            with contextlib.suppress(OSError):
                Path("/proc/self/comm").write_text("asph-runtime")
            if action == "worker":
                play_loop()
                return 0
            failure = None
            try:
                if action not in ("install-wake", "uninstall-wake", "auto"):
                    stage = runtime_state()["install"]
                    if stage in ("other", "external", "unknown"):
                        raise RuntimeError("state")
                root_ready(create=True)
                run(action)
            except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
                code = str(error)
                failure = code if code in ("busy", "state", "startup", "player", "cleanup", "mpv") else (
                    {"install-mpv": "mpv", "prepare": "audio", "autostart": "startup",
                     "silent-on": "player", "silent-off": "player", "uninstall": "cleanup"}.get(action, "startup")
                )
                print(f"Runtime command failed: {error}", file=sys.stderr)
            if action != "auto":
                print(json.dumps(dict(runtime_state(), failure=failure)))
            return int(failure is not None)

        if __name__ == "__main__":
            try:
                sys.exit(main(sys.argv[1]))
            except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
                print(f"Runtime state could not be verified: {error}", file=sys.stderr)
                sys.exit(1)
    """.trimIndent()
}
