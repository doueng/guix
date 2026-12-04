"""A throwaway Rex server and the clients that talk to it.

RexServer runs `rex server run` in a scratch directory with its own HOME,
runtime dir, socket, state and config, --restore=false, so it never sees the
person's Rex (whose socket is under /run/user/UID/rex). The harness runs it
inside `unshare -rn`, a fresh user and network namespace.

Control is one control connection (/api/control, rex.control.v1); Stream is
one data connection (/api/data, rex.data.terminal.v1) that counts its bytes so
it can RESUME, and finds Rex's APC messages and the pane program's @TAG@
markers in what follows the snapshot."""
import base64
import ctypes
import itertools
import json
import os
import re
import shutil
import signal
import struct
import subprocess
import tempfile
import threading
import time

from .ws import WS, Closed

API_REVISION = 24
PANE_PROG = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'pane_prog.py')
FLAVOR = 'com.superlogical.terminal.shell'


def _die_with_parent():
    ctypes.CDLL(None, use_errno=True).prctl(1, signal.SIGKILL)


def rex_binary():
    for c in (os.environ.get('REX_BIN'), shutil.which('rex')):
        if c and os.access(c, os.X_OK):
            return c
    raise RuntimeError('no rex binary: set REX_BIN')


class RexError(Exception):
    def __init__(self, code, message):
        super().__init__(f'{code}: {message}')
        self.code = code


class Timeout(Exception):
    pass


class Control:
    """A control connection. request() waits for the response; send()
    does not. Events land in .events (seq, payload)."""

    def __init__(self, path, label='netem', kind='app', platform='linux', token=None,
                 timeout=5.0, name='rex-netem'):
        self.path = path
        self.ws = WS(path, '/api/control', 'rex.control.v1', timeout=timeout)
        hello = {'type': 'hello', 'api_revision': API_REVISION,
                 'client': {'kind': kind, 'platform': platform, 'name': name, 'version': '0', 'label': label}}
        if token:
            hello['reconnect_token'] = token
        self.ws.send_text(json.dumps(hello))
        m = self.ws.recv(timeout)
        if m is None:
            self.ws.drop()
            raise Timeout(f'no welcome in {timeout}s')
        if m[0] != 1:
            self.ws.drop()
            raise Closed(f'expected a welcome, got opcode {m[0]} {m[1][:100]!r}')
        w = json.loads(m[1])
        if w.get('type') != 'welcome':
            raise Closed(f'expected a welcome, got {w}')
        self.welcome = w
        cl = w.get('client') or {}
        self.client_id = cl.get('id')
        self.token = cl.get('reconnect_token')
        self.resumed = cl.get('resumed', False)
        self.ids = itertools.count(1)
        self.pending = {}           # id -> [Event, response]
        self.events = []
        self.lock = threading.Lock()
        self.t = threading.Thread(target=self._run, daemon=True)
        self.t.start()

    @property
    def closed(self):
        return self.ws.closed

    def _run(self):
        while True:
            try:
                m = self.ws.recv(1.0)
            except Closed:
                break
            if m is None:
                continue
            if m[0] != 1:
                continue
            try:
                d = json.loads(m[1])
            except ValueError:
                continue
            if d.get('type') == 'response':
                with self.lock:
                    p = self.pending.get(d.get('id'))
                if p:
                    p[1] = d
                    p[0].set()
            elif d.get('type') == 'event':
                self.events.append((d.get('seq'), d.get('payload')))
        with self.lock:
            for p in self.pending.values():
                p[0].set()

    def send(self, method, payload):
        rid = str(next(self.ids))
        with self.lock:
            self.pending[rid] = [threading.Event(), None]
        self.ws.send_text(json.dumps({'type': 'request', 'id': rid, 'method': method, 'payload': payload}))
        return rid

    def wait(self, rid, timeout=5.0):
        with self.lock:
            p = self.pending.get(rid)
        if p is None:
            raise KeyError(rid)
        if not p[0].wait(timeout):
            raise Timeout(f'no response to request {rid} in {timeout}s')
        with self.lock:
            self.pending.pop(rid, None)
        d = p[1]
        if d is None:
            raise Closed(f'connection ended before the response: {self.ws.close_reason}')
        if d.get('error') is not None:
            e = d['error']
            raise RexError(e.get('code'), e.get('message'))
        return d.get('payload')

    def request(self, method, payload, timeout=5.0):
        return self.wait(self.send(method, payload), timeout)

    def block(self, method, sid, bid, args=None, timeout=5.0):
        return self.request(method, {'session_id': sid, 'block_id': bid, 'args': args or {}}, timeout)

    def close(self):
        self.ws.close()

    def drop(self):
        self.ws.drop()


class Feed:
    """What a terminal stream has shown, parsed as it arrives and not kept:
    the byte count (for RESUME), Rex's messages, and the @TAG@ markers the
    pane program printed after the snapshot. One Feed spans every
    connection of a stream, across resumes."""

    PART = re.compile(rb'\x1b_rex1;(\d+);(.*?)\x1b\\|@([A-Za-z0-9.:_-]+)@', re.S)
    KEEP = 8192     # longer than any Rex message or tag, so none is cut

    def __init__(self, nonce):
        self.nonce = str(nonce).encode()
        self.count = 0
        self.tail = b''
        self.live = False      # past the snapshot (the first Rex message)
        self.tags = []
        self.msgs = []

    def feed(self, b):
        self.count += len(b)
        buf = self.tail + b
        end = 0
        for m in self.PART.finditer(buf):
            if m.group(3) is not None:
                if self.live:
                    self.tags.append(m.group(3).decode())
            elif m.group(1) == self.nonce:
                self.live = True
                try:
                    self.msgs.append(json.loads(m.group(2)))
                except ValueError:
                    self.msgs.append({'type': '<bad json>'})
            end = m.end()
        self.tail = buf[max(end, len(buf) - self.KEEP):]


class Stream:
    """A terminal data connection. Its Feed (.feed) counts and parses what
    arrives; pass the old stream's Feed with resume= to continue it."""

    def __init__(self, path, ticket=None, resume=None, timeout=5.0, feed=None):
        self.path = path
        self.ws = WS(path, '/api/data', 'rex.data.terminal.v1', timeout=timeout)
        if ticket is not None:
            raw = base64.urlsafe_b64decode(ticket + '=' * (-len(ticket) % 4))
            self.ws.send_binary(b'\x01' + raw)
        else:
            tok, count = resume
            self.ws.send_binary(b'\x02' + tok + struct.pack('<Q', count))
        m = self.ws.recv(timeout)
        if m is None:
            self.ws.drop()
            raise Timeout(f'no data WELCOME in {timeout}s')
        if m[0] == 8:
            raise Closed(f'data connection closed before WELCOME: {self.ws.close_reason}')
        b = m[1]
        if b[:1] == b'\x82':
            self.ws.drop()
            raise RexError('reject', f'data handshake rejected, reason {b[1] if len(b) > 1 else None}')
        if b[:1] != b'\x81' or len(b) < 32:
            self.ws.drop()
            raise Closed(f'bad data WELCOME {b[:40]!r}')
        self.token = b[1:17]
        self.keep_ms = struct.unpack('<I', b[20:24])[0]
        self.nonce = struct.unpack('<Q', b[24:32])[0]
        self.feed = feed if feed is not None else Feed(self.nonce)
        self.lock = threading.Lock()
        self.t = threading.Thread(target=self._run, daemon=True)
        self.t.start()

    def _run(self):
        while True:
            try:
                m = self.ws.recv(1.0)
            except Closed:
                return
            if m is None:
                continue
            if m[0] == 2:
                with self.lock:
                    self.feed.feed(m[1])

    @property
    def closed(self):
        return self.ws.closed

    @property
    def count(self):
        return self.feed.count

    def messages(self):
        return list(self.feed.msgs)

    def last_size(self):
        r = [m for m in self.feed.msgs if m.get('type') == 'resize']
        return (r[-1]['cols'], r[-1]['rows']) if r else None

    def ends_with_tag(self, tag, n=256):
        return tag in self.feed.tags[-n:]

    def tags(self):
        return list(self.feed.tags)

    def close(self):
        self.ws.close()

    def drop(self):
        self.ws.drop()


class RexServer:
    def __init__(self, keep=False, limits=None):
        self.dir = tempfile.mkdtemp(prefix='rex-netem.')
        self.keep = keep
        self.run_dir = os.path.join(self.dir, 'run')
        os.makedirs(self.run_dir, mode=0o700)
        os.makedirs(os.path.join(self.dir, 'config', 'rex'))
        self.cfg = os.path.join(self.dir, 'config', 'rex', 'init.lua')
        open(self.cfg, 'w').close()
        self.sock = os.path.join(self.run_dir, 'rex.sock')
        self.log_path = os.path.join(self.dir, 'server.log')
        env = {k: v for k, v in os.environ.items()
               if not k.startswith(('REX_', 'WAYLAND', 'HYPRLAND', 'DBUS', 'TMUX'))}
        env.update(HOME=self.dir, XDG_RUNTIME_DIR=self.run_dir,
                   XDG_CONFIG_HOME=os.path.join(self.dir, 'config'),
                   XDG_STATE_HOME=os.path.join(self.dir, 'state'),
                   XDG_DATA_HOME=os.path.join(self.dir, 'data'),
                   TERM='xterm-256color', REX_SERVER='unix://' + self.sock)
        self.env = env
        self.bin = rex_binary()
        args = [self.bin, 'server', 'run', '--listen', 'unix://' + self.sock,
                '--state-dir', os.path.join(self.dir, 'state', 'srv'), '--restore=false',
                '--config', self.cfg, '--log-level', 'debug']
        for k, v in (limits or {}).items():
            args += [f'--{k}', str(v)]
        self.log = open(self.log_path, 'wb')
        self.proc = subprocess.Popen(args, env=env, stdout=self.log, stderr=subprocess.STDOUT,
                                     start_new_session=True, preexec_fn=_die_with_parent)
        self.pid = self.proc.pid
        end = time.monotonic() + 15
        while time.monotonic() < end:
            if self.proc.poll() is not None:
                raise RuntimeError(f'rex exited at start: {self.tail()}')
            if os.path.exists(self.sock):
                try:
                    c = Control(self.sock, label='probe', kind='cli', timeout=2)
                    c.close()
                    break
                except (OSError, Closed, Timeout):
                    pass
            time.sleep(0.05)
        else:
            self.stop()
            raise RuntimeError(f'rex did not come up: {self.tail()}')

    def alive(self):
        return self.proc.poll() is None

    def exit_status(self):
        rc = self.proc.poll()
        if rc is None:
            return None
        return f'killed by {signal.Signals(-rc).name}' if rc < 0 else f'exit {rc}'

    def panics(self):
        try:
            txt = open(self.log_path, errors='replace').read()
        except FileNotFoundError:
            return []
        return [l for l in txt.splitlines()
                if re.search(r'panic|fatal error|goroutine \d+ \[|SIGSEGV|data race', l)]

    def fds(self, samples=4):
        best = None
        for i in range(samples):
            try:
                n = len(os.listdir(f'/proc/{self.pid}/fd'))
            except FileNotFoundError:
                return -1
            best = n if best is None else min(best, n)
            if i + 1 < samples:
                time.sleep(0.05)
        return best

    def fd_kinds(self):
        kinds = {}
        try:
            for f in os.listdir(f'/proc/{self.pid}/fd'):
                try:
                    t = os.readlink(f'/proc/{self.pid}/fd/{f}')
                except OSError:
                    continue
                k = t.split(':')[0] if ':' in t else t.rsplit('/', 1)[0]
                kinds[k] = kinds.get(k, 0) + 1
        except FileNotFoundError:
            pass
        return kinds

    def rss_kb(self):
        try:
            for line in open(f'/proc/{self.pid}/status'):
                if line.startswith('VmRSS:'):
                    return int(line.split()[1])
        except FileNotFoundError:
            return -1
        return -1

    def threads(self):
        try:
            for line in open(f'/proc/{self.pid}/status'):
                if line.startswith('Threads:'):
                    return int(line.split()[1])
        except FileNotFoundError:
            return -1
        return -1

    def children(self):
        """Live processes in the server's session other than the server."""
        n = 0
        for p in os.listdir('/proc'):
            if not p.isdigit() or int(p) == self.pid:
                continue
            try:
                st = open(f'/proc/{p}/stat').read().rsplit(')', 1)[1].split()
            except (FileNotFoundError, IndexError, ProcessLookupError):
                continue
            if st[0] != 'Z' and int(st[3]) == self.pid:
                n += 1
        return n

    def cli(self, *args, path=None, timeout=10):
        """The rex CLI against this server (or the socket at path)."""
        return subprocess.run([self.bin, '--autostart=false', '-S', 'unix://' + (path or self.sock)] + list(args),
                              env=self.env, capture_output=True, text=True, timeout=timeout)

    def tail(self, n=40):
        try:
            lines = open(self.log_path, errors='replace').read().splitlines()
        except FileNotFoundError:
            return ''
        return '\n'.join(lines[-n:])

    def stop(self):
        if self.proc.poll() is None:
            self.proc.send_signal(signal.SIGTERM)
            try:
                self.proc.wait(5)
            except subprocess.TimeoutExpired:
                pass
        try:
            os.killpg(self.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
        if self.proc.poll() is None:
            self.proc.kill()
            self.proc.wait()
        self.log.close()
        if not self.keep:
            shutil.rmtree(self.dir, ignore_errors=True)
