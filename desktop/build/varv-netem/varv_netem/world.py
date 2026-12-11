"""One throwaway varv super per test case, its fake Workers and clients.

Layout under a scratch ROOT (inside the harness's private user and network
namespace, so nothing here can reach the person's controller on loopback):

  ROOT/data/varv/super          the controller's dir: super.db, port, token, lock
  ROOT/data/varv/conversations  each Worker's and the Router's conversation dir,
                               whose mailbox/ the dispatcher writes
  ROOT/opened.ednl             each Worker's token, as the stub launch saw it

The controller is the real one (controller.bb runs varv.super/start! and the
website). The model side is fake: a FakeSession plays the Worker's Emacs
session, taking mailbox files and acking them after a turn, as agent-shell
does, and the Worker's own commands (ask!, note!, finish-worker!) come from
the harness with the Worker's token. No model is called and no session runs.

Two impaired links sit in front of it, as in the person's setup:
  ctl  the controller's EDN line socket, which the CLI, the Router, Workers and
       Emacs use (varv.super.client/call!: one request per connection)
  web  the website, which the phone reaches through tailscale serve
"""
import http.client
import json
import os
import re
import signal
import socket
import subprocess
import threading
import time

from varv_netem import edn
from varv_netem.links import CLEAN, TcpLink

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# varv's own checkout (T359).
VARV = os.environ.get('VARV_CHECKOUT') or os.path.expanduser('~/projects/varv')
CONTROLLER = os.path.join(HERE, 'controller.bb')
CALL_TIMEOUT = float(os.environ.get('VARV_NETEM_CALL_TIMEOUT', '6'))
SETTLE_S = float(os.environ.get('VARV_NETEM_SETTLE_S', '12'))


class CallError(Exception):
    def __init__(self, kind, detail=''):
        super().__init__(f'{kind} {detail}'.strip())
        self.kind = kind


def scrubbed_env(root):
    keep = {k: v for k, v in os.environ.items()
            if not re.match(r'^(VARV_(?!SQLITE_LIB)|WF_|PI_|DBUS_|EMACS|REX_|SEGEL_|GHOSTTY|TERM_PROGRAM|WAYLAND|DISPLAY|XDG_)', k)}
    keep.update(HOME=root, XDG_DATA_HOME=os.path.join(root, 'data'), XDG_STATE_HOME=os.path.join(root, 'state'),
                XDG_CONFIG_HOME=os.path.join(root, 'config'), XDG_RUNTIME_DIR=os.path.join(root, 'run'),
                XDG_CACHE_HOME=os.path.join(root, 'cache'))
    for d in ('state', 'config', 'run', 'cache'):
        os.makedirs(os.path.join(root, d), exist_ok=True)
    os.chmod(os.path.join(root, 'run'), 0o700)
    return keep


class Controller:
    """The controller process. ctl_port is None while it is down."""

    def __init__(self, root, web_port):
        self.root, self.web_port = root, web_port
        self.dir = os.path.join(root, 'data', 'varv', 'super')
        self.proc = None
        self.ctl_port = None
        self.starts = 0
        self.log_path = os.path.join(root, 'controller.log')
        self.expected_exit = False

    def start(self, timeout=90):
        self.starts += 1
        log = open(self.log_path, 'a')
        log.write(f'--- start {self.starts}\n')
        log.flush()
        self.proc = subprocess.Popen(['bb', '--config', os.path.join(VARV, 'bb.edn'), CONTROLLER, self.root, str(self.web_port)],
                                     cwd=self.root, env=scrubbed_env(self.root), stdout=subprocess.PIPE,
                                     stderr=log, text=True, start_new_session=True)
        deadline = time.monotonic() + timeout
        ready = None
        while time.monotonic() < deadline:
            line = self.proc.stdout.readline()
            if not line:
                break
            log.write(line)
            log.flush()
            if line.startswith('READY'):
                ready = line.split()
                break
        if not ready:
            self.proc.kill()
            raise AssertionError(f'controller did not start: {self.tail()}')
        self.ctl_port = int(ready[1])
        self.expected_exit = False

        def pump(f=self.proc.stdout):
            for line in f:
                log.write(line)
                log.flush()
        threading.Thread(target=pump, daemon=True).start()
        return self

    def stop(self, crash=False):
        if not self.proc:
            return
        self.expected_exit = True
        self.ctl_port = None
        try:
            os.killpg(self.proc.pid, signal.SIGKILL if crash else signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            self.proc.wait(40)
        except subprocess.TimeoutExpired:
            os.killpg(self.proc.pid, signal.SIGKILL)
            self.proc.wait(5)

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def inspect(self):
        port = int(open(os.path.join(self.root, 'inspect-port')).read())
        with socket.create_connection(('127.0.0.1', port), timeout=10) as s:
            buf = b''
            while not buf.endswith(b'\n'):
                b = s.recv(65536)
                if not b:
                    break
                buf += b
        return edn.loads(buf.decode())

    def fds(self):
        try:
            return len(os.listdir(f'/proc/{self.proc.pid}/fd'))
        except OSError:
            return -1

    def rss_kb(self):
        try:
            for line in open(f'/proc/{self.proc.pid}/status'):
                if line.startswith('VmRSS'):
                    return int(line.split()[1])
        except OSError:
            pass
        return -1

    def owner_token(self):
        return open(os.path.join(self.dir, 'token')).read().strip()

    def tail(self, n=20):
        try:
            return ''.join(open(self.log_path).readlines()[-n:])
        except OSError:
            return ''

    def errors(self):
        """Log lines that say the controller or its website failed, minus the
        ones a test's own connection drops cause."""
        try:
            lines = open(self.log_path).read().splitlines()
        except OSError:
            return []
        bad = re.compile(r'Exception|dispatch:|failed|Error|panic|varv web:', re.I)
        benign = re.compile(r'Broken pipe|Connection reset|Read timed out|Socket closed|inspect:|warming')
        return [l for l in lines if bad.search(l) and not benign.search(l)]


def call(port, token, command, args, cid, timeout=CALL_TIMEOUT):
    """varv.super.client/call! over PORT: one EDN line out, one in."""
    if not port:
        raise CallError('refused')
    req = {':token': token, ':command': ':' + command, ':args': args}
    if cid:
        req[':id'] = cid
    try:
        with socket.create_connection(('127.0.0.1', port), timeout=timeout) as s:
            s.settimeout(timeout)
            s.sendall((edn.dumps(req) + '\n').encode())
            buf = b''
            while not buf.endswith(b'\n'):
                b = s.recv(65536)
                if not b:
                    raise CallError('eof', f'after {len(buf)} bytes')
                buf += b
    except ConnectionRefusedError:
        raise CallError('refused')
    except ConnectionResetError:
        raise CallError('reset')
    except socket.timeout:
        raise CallError('timeout')
    except OSError as e:
        raise CallError('oserror', str(e))
    return edn.loads(buf.decode())


def web_request(port, method, path, body=None, timeout=CALL_TIMEOUT):
    """One request to the website as the phone makes it through tailscale serve."""
    if not port:
        raise CallError('refused')
    try:
        c = http.client.HTTPConnection('127.0.0.1', port, timeout=timeout)
        headers = {'Tailscale-User-Login': 'owner', 'Host': 'node.ts.net', 'Origin': 'https://node.ts.net'}
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers['Content-Type'] = 'application/json'
        c.request(method, path, body=data, headers=headers)
        r = c.getresponse()
        text = r.read().decode()
        c.close()
    except ConnectionRefusedError:
        raise CallError('refused')
    except ConnectionResetError:
        raise CallError('reset')
    except socket.timeout:
        raise CallError('timeout')
    except (OSError, http.client.HTTPException) as e:
        raise CallError('oserror', str(e))
    try:
        return r.status, json.loads(text)
    except ValueError:
        return r.status, text


class FakeSession:
    """A Worker's or the Router's session: it takes its mailbox's messages,
    oldest first, and acks each (deletes its file) once a turn of TURN_MS
    holds it, as agent-shell does. MODE ok takes and acks, stalled takes
    nothing (a long turn, or a model call that hangs), dead is gone."""

    def __init__(self, root, conversation, turn_ms=50):
        self.conversation = conversation
        self.mailbox = os.path.join(root, conversation, 'mailbox')
        self.turn_ms = turn_ms
        self.mode = 'ok'
        self.taken = []          # (message id, text)
        self.seen = set()
        self.retaken = []        # ids written again after this session acked them
        self.acked = set()
        self.stop_flag = False
        self.thread = threading.Thread(target=self._run, daemon=True, name='session-' + conversation)
        self.thread.start()

    def _run(self):
        while not self.stop_flag:
            if self.mode == 'ok' and os.path.isdir(self.mailbox):
                try:
                    names = sorted(n for n in os.listdir(self.mailbox) if n[:1].isdigit() and n.endswith('.json'))
                except OSError:
                    names = []
                for n in names[:1]:
                    p = os.path.join(self.mailbox, n)
                    try:
                        m = json.load(open(p))
                    except (OSError, ValueError):
                        continue
                    if m['id'] in self.acked:
                        self.retaken.append(m['id'])
                    elif m['id'] not in self.seen:
                        self.seen.add(m['id'])
                        self.taken.append((m['id'], m.get('text', '')))
                    time.sleep(self.turn_ms / 1000.0)
                    try:
                        os.unlink(p)
                    except FileNotFoundError:
                        pass
                    self.acked.add(m['id'])
            time.sleep(0.03)

    def close(self):
        self.stop_flag = True


class SseClient:
    """The phone page's EventSource on /api/super/stream: on open and on each
    `changed` it refetches /api/super/threads (after 250 ms, as app.cljs does);
    after a network error it reconnects in 3 s (the stream's retry); after a
    non-200 answer it stays closed, as EventSource does, and the page falls
    back to polling every 2 s."""

    def __init__(self, world, name):
        self.world, self.name = world, name
        self.sock = None
        self.live = False
        self.closed_for_good = False
        self.view = None
        self.view_at = 0.0
        self.pending_fetch = 0.0
        self.stop_flag = False
        self.paused = False      # a slow reader: stops reading the stream
        self.events = 0
        self.opens = 0
        self.thread = threading.Thread(target=self._run, daemon=True, name='sse-' + name)
        self.thread.start()

    def _connect(self):
        s = socket.create_connection(('127.0.0.1', self.world.web.port), timeout=CALL_TIMEOUT)
        s.sendall(b'GET /api/super/stream HTTP/1.1\r\nHost: node.ts.net\r\nTailscale-User-Login: owner\r\n'
                  b'Accept: text/event-stream\r\n\r\n')
        head = b''
        while b'\r\n\r\n' not in head:
            b = s.recv(4096)
            if not b:
                raise CallError('eof')
            head += b
        status = int(head.split(b' ', 2)[1])
        if status != 200:
            s.close()
            self.closed_for_good = True
            raise CallError('status', str(status))
        self.sock = s
        self.opens += 1
        self.live = True
        self.pending_fetch = time.monotonic()
        return head.split(b'\r\n\r\n', 1)[1]

    def _fetch(self):
        try:
            st, body = web_request(self.world.web.port, 'GET', '/api/super/threads')
            if st == 200:
                self.view = normalize(body)
                self.view_at = time.monotonic()
        except CallError:
            pass

    def _run(self):
        buf = b''
        next_try = 0.0
        last_poll = 0.0
        while not self.stop_flag:
            now = time.monotonic()
            if self.pending_fetch and now >= self.pending_fetch:
                self.pending_fetch = 0.0
                self._fetch()
            if not self.live:
                if not self.closed_for_good and now >= next_try:
                    try:
                        buf = self._connect()
                    except (CallError, OSError):
                        next_try = now + 3.0
                if now - last_poll >= 2.0:       # the page's fallback poll
                    last_poll = now
                    self._fetch()
                time.sleep(0.05)
                continue
            if self.paused:
                time.sleep(0.05)
                continue
            try:
                self.sock.settimeout(0.1)
                b = self.sock.recv(65536)
                if not b:
                    raise CallError('eof')
                buf += b
                n = buf.count(b'event: changed')
                if n:
                    self.events += n
                    buf = buf[buf.rfind(b'event: changed') + 14:]
                    self.pending_fetch = time.monotonic() + 0.25
                buf = buf[-64:]
            except socket.timeout:
                pass
            except (CallError, OSError):
                self.live = False
                try:
                    self.sock.close()
                except OSError:
                    pass
                next_try = time.monotonic() + 3.0

    def drop(self):
        """The phone closes the tab or loses the network with a reset."""
        if self.sock:
            try:
                self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, b'\x01\0\0\0\0\0\0\0')
                self.sock.close()
            except OSError:
                pass

    def close(self):
        self.stop_flag = True
        self.drop()


class FakeView:
    """An Inbox view (Tern, the Emacs Inbox) registered in <dir>/listeners:
    the controller connects and POSTs `changed` after each commit that changes
    what views show. BUSY stops accepting, as a view does while its single
    thread is busy; it listens with Tern's backlog of 50."""

    def __init__(self, controller_dir, backlog=50):
        self.sock = socket.socket()
        self.sock.bind(('127.0.0.1', 0))
        self.sock.listen(backlog)
        self.sock.settimeout(0.05)
        self.port = self.sock.getsockname()[1]
        self.file = os.path.join(controller_dir, 'listeners', str(self.port))
        os.makedirs(os.path.dirname(self.file), exist_ok=True)
        open(self.file, 'w').write(str(self.port))
        self.busy = False
        self.reloads = 0
        self.stop_flag = False
        threading.Thread(target=self._run, daemon=True, name='view').start()

    def _run(self):
        while not self.stop_flag:
            if self.busy:
                time.sleep(0.05)
                continue
            try:
                c, _ = self.sock.accept()
            except (socket.timeout, OSError):
                continue
            try:
                c.settimeout(1)
                if c.recv(4096):
                    self.reloads += 1
            except OSError:
                pass
            c.close()

    def registered(self):
        return os.path.exists(self.file)

    def close(self):
        self.stop_flag = True
        self.sock.close()


def normalize(body):
    """What a view of /api/super/threads must agree on: each thread's id,
    section and status, and the badge."""
    if not isinstance(body, dict):
        return None
    rows = []
    for sec in body.get('sections') or []:
        for t in sec.get('threads') or []:
            rows.append((t.get('id'), sec.get('section') or sec.get('title'), t.get('status')))
    return (body.get('badge'), tuple(sorted(rows, key=str)))
