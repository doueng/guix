"""Push-to-talk dictation with eko's contract: start, stop [--print], toggle.

`start` forks a session that records at once and loads the model while you
speak. `stop` asks it, over a Unix socket, for the text. The session then
exits, so nothing stays resident. This module imports only the standard library
up front: numpy and ONNX Runtime load in the session, after the microphone opens.
"""

import contextlib
import fcntl
import os
import select
import signal
import socket
import subprocess
import sys
import threading
import time
import traceback
from pathlib import Path

MAX_BYTES = 300 * 16000 * 2
# PipeWire hands audio over about 20 ms late; eko measured that 80 ms holds
# the words said as the key goes up.
TAIL_S = 0.08
# On a quick tap the release's `stop` can overtake the press's `start`.
STOP_WAIT_S = 0.5
RECORDER = [
    *["pw-record", "--raw", "--rate", "16000", "--channels", "1"],
    *["--format", "s16", "--latency", "20ms", "-"],
]
OK, ERROR, SILENCE = 0, 1, 4


def socket_path():
    runtime = os.environ.get("XDG_RUNTIME_DIR", "/tmp")
    return os.environ.get("MOONSHINE_MINI_SOCKET") or f"{runtime}/moonshine-mini.sock"


def log_path():
    state = os.environ.get("XDG_STATE_HOME") or Path.home() / ".local/state"
    return Path(state) / "moonshine-mini" / "moonshine-mini.log"


def connect():
    client = socket.socket(socket.AF_UNIX)
    try:
        client.connect(socket_path())
        return client
    except OSError:
        client.close()
        return None


@contextlib.contextmanager
def locked(path):
    """Serialises looking for a session with creating or ending one."""
    with open(path + ".lock", "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def start(model_dir):
    """Starts a session, unless one is already recording."""
    path = socket_path()
    with locked(path):
        if running := connect():
            running.close()
            return OK
        Path(path).unlink(missing_ok=True)
        listener = socket.socket(socket.AF_UNIX)
        listener.bind(path)
        listener.listen(8)
        # Bound before the fork, so a `stop` that follows always finds it.
        if os.fork():
            return OK
    status = ERROR
    try:
        os.setsid()
        redirect_to_log()
        status = session(listener, path, model_dir)
    except BaseException:
        traceback.print_exc()
    finally:
        sys.stderr.flush()
        os._exit(status)


def redirect_to_log():
    log = log_path()
    log.parent.mkdir(parents=True, exist_ok=True)
    big = log.exists() and log.stat().st_size > 1 << 20
    fd = os.open(log, os.O_WRONLY | os.O_CREAT | os.O_APPEND | (os.O_TRUNC if big else 0), 0o600)
    null = os.open(os.devnull, os.O_RDONLY)
    os.dup2(null, 0)
    os.dup2(fd, 1)
    os.dup2(fd, 2)


def command_from(listener):
    """The next client's command, or None from one that only checks for a session."""
    client, _ = listener.accept()
    client.settimeout(0.2)
    try:
        command = client.recv(1)
    except OSError:
        command = b""
    if command in (b"s", b"p"):
        client.settimeout(None)
        return client, command
    client.close()
    return None, None


def record(listener, path, source, tail=TAIL_S):
    """Audio until a stop, the recorder's end or the limit, plus the tail after a stop."""
    audio, client, command, deadline = bytearray(), None, b"s", None

    def close():
        # Exactly once: from here a new `start` may put its own socket at this path.
        Path(path).unlink(missing_ok=True)
        listener.close()

    while len(audio) < MAX_BYTES:
        watched = [source] if client else [source, listener]
        wait = None if deadline is None else max(0, deadline - time.monotonic())
        ready = select.select(watched, [], [], wait)[0]
        if deadline is not None and not ready:
            break
        if listener in ready:
            # Under the lock, a `start` comes before this stop or after it,
            # and never takes a session that is ending for one that records.
            with locked(path):
                client, command_seen = command_from(listener)
                if client:
                    command, deadline = command_seen, time.monotonic() + tail
                    close()
        if source in ready:
            data = os.read(source, 65536)
            if not data:
                break
            audio += data
        if deadline is not None and time.monotonic() >= deadline:
            break
    if not client:
        with locked(path):
            close()
    return bytes(audio[:MAX_BYTES]), client, command


def session(listener, path, model_dir):
    recorder = subprocess.Popen(
        [r] if (r := os.environ.get("MOONSHINE_MINI_RECORDER")) else RECORDER,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
    )
    loaded = {}

    def load():
        try:
            from . import model, wav

            loaded.update(model=model.Model(model_dir), from_pcm=wav.from_pcm)
        except Exception as error:
            loaded["error"] = error

    loader = threading.Thread(target=load)
    loader.start()
    client = None
    status, text = ERROR, ""
    try:
        raw, client, command = record(listener, path, recorder.stdout.fileno())
        stopped = time.monotonic()
        recorder.send_signal(signal.SIGTERM)
        recorder.wait()
        loader.join()
        if "error" in loaded:
            raise loaded["error"]
        result = loaded["model"].transcribe(loaded["from_pcm"](raw))
        text = result.text
        status = OK if text else SILENCE
        if text and command == b"s":
            typer = os.environ.get("MOONSHINE_MINI_TYPER", "wtype")
            subprocess.run([typer, "--", text], check=True, stdin=subprocess.DEVNULL)
        print(
            f"{len(raw) / 32000:.2f}s audio, load {loaded['model'].load_ms:.0f}ms, "
            f"encode {result.encode_ms:.0f}ms, decode {result.decode_ms:.0f}ms, "
            f"stop to text {(time.monotonic() - stopped) * 1000:.0f}ms, {len(text)} characters",
            file=sys.stderr,
        )
    except Exception as error:
        status, text = ERROR, f"{type(error).__name__}: {error}"
        traceback.print_exc()
    finally:
        recorder.poll() is None and recorder.kill()
        if client:
            client.sendall(bytes([status]) + text.encode())
            client.close()
    return status


def stop(printing):
    """Ends the session. Returns (exit status, text); the text is the error on status 1."""
    deadline = time.monotonic() + STOP_WAIT_S
    while not (client := connect()):
        if time.monotonic() >= deadline:
            return (SILENCE if printing else OK), ""
        time.sleep(0.01)
    with client:
        try:
            client.sendall(b"p" if printing else b"s")
            reply = b"".join(iter(lambda: client.recv(65536), b""))
        except OSError as error:
            return ERROR, str(error)
    if not reply:
        return ERROR, f"the session died; see {log_path()}"
    return reply[0], reply[1:].decode()


def run(action, printing, model_dir):
    """One `dictation` command; returns its exit status."""
    if action == "toggle":
        running = connect()
        action = "stop" if running else "start"
        if running:
            running.close()
    if action == "start":
        return start(model_dir)
    status, text = stop(printing)
    if status == ERROR:
        print(f"moonshine-mini: {text}", file=sys.stderr)
    elif printing and status == OK:
        print(text)
    return status
