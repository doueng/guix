import array
import os
import random
import select
import socket
import subprocess
import threading
import time
from dataclasses import dataclass, field


@dataclass
class Profile:
    delay_ms: int = 0
    jitter_ms: int = 0
    loss_pct: float = 0.0
    reorder_pct: float = 0.0
    dup_pct: float = 0.0
    corrupt_pct: float = 0.0
    rate_kbit: int = 0
    fragment: bool = False

    def tc_args(self):
        a = ['netem']
        if self.delay_ms or self.jitter_ms:
            # tc refuses jitter with no base delay, so jitter alone is the delay.
            a += ['delay', f'{self.delay_ms or self.jitter_ms}ms']
            if self.jitter_ms:
                a += [f'{self.jitter_ms}ms', 'distribution', 'normal']
        if self.loss_pct:
            a += ['loss', f'{self.loss_pct}%']
        if self.reorder_pct and (self.delay_ms or self.jitter_ms):
            a += ['reorder', f'{self.reorder_pct}%']
        if self.dup_pct:
            a += ['duplicate', f'{self.dup_pct}%']
        if self.corrupt_pct:
            a += ['corrupt', f'{self.corrupt_pct}%']
        if self.rate_kbit:
            a += ['rate', f'{self.rate_kbit}kbit']
        return a

    def short(self):
        return ' '.join(self.tc_args()[1:]) or 'clean'


CLEAN = Profile()


def kernel_netem_available():
    r = subprocess.run(['unshare', '-rn', 'sh', '-c',
                        'ip link set lo up && tc qdisc add dev lo root netem delay 1ms'],
                       capture_output=True, text=True)
    return r.returncode == 0


class _Pipe:
    def __init__(self, shaper, src, dst):
        self.shaper = shaper
        self.src, self.dst = src, dst
        self.queue = []
        self.eof = False
        self.next_free = 0.0
        self.bytes = 0


class Shaper:
    def __init__(self, listen_path, target_path, profile=CLEAN, seed=0, max_queue_bytes=None):
        self.listen_path = listen_path
        self.target_path = target_path
        self.profile = profile
        self.rng = random.Random(seed)
        self.max_queue_bytes = max_queue_bytes
        self.partitioned_until = 0.0
        self.pipes = []
        self.conns = []
        self.lock = threading.Lock()
        self.stop_flag = False
        self.truncate_next = 0
        try:
            os.unlink(listen_path)
        except FileNotFoundError:
            pass
        self.lsock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.lsock.bind(listen_path)
        self.lsock.listen(64)
        self.lsock.setblocking(False)
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def _queued(self, p):
        return sum(len(d) for _, d, _ in p.queue if d)

    def _can_read(self, p):
        return self.max_queue_bytes is None or self._queued(p) < self.max_queue_bytes

    def set_profile(self, p):
        with self.lock:
            self.profile = p

    def partition(self, ms):
        with self.lock:
            self.partitioned_until = time.monotonic() + ms / 1000.0

    def heal(self):
        with self.lock:
            self.profile = CLEAN
            self.partitioned_until = 0.0
            now = time.monotonic()
            for p in self.pipes:
                p.queue = [(now, d, f) for _, d, f in p.queue]
                p.next_free = now

    def _close_queue_fds(self, pipe):
        for _, _, fds in pipe.queue:
            for fd in fds:
                try:
                    os.close(fd)
                except OSError:
                    pass
        pipe.queue.clear()

    def reset_all(self):
        with self.lock:
            for p in self.pipes:
                self._close_queue_fds(p)
            for a, b in self.conns:
                for s in (a, b):
                    try:
                        s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, b'\x01\0\0\0\0\0\0\0')
                        s.close()
                    except OSError:
                        pass
            self.conns.clear()
            self.pipes.clear()

    def idle(self):
        with self.lock:
            return all(not p.queue for p in self.pipes)

    def close(self):
        self.stop_flag = True
        self.thread.join(2)
        self.reset_all()
        self.lsock.close()
        try:
            os.unlink(self.listen_path)
        except FileNotFoundError:
            pass

    def _delay(self, p):
        d = p.delay_ms + (self.rng.gauss(0, p.jitter_ms) if p.jitter_ms else 0)
        rto = 0.0
        while p.loss_pct and self.rng.random() * 100 < p.loss_pct and rto < 3.2:
            rto = 0.2 if rto == 0 else rto * 2
        return max(0.0, d / 1000.0) + rto

    def _accept(self):
        while True:
            try:
                c, _ = self.lsock.accept()
            except BlockingIOError:
                return
            v = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                v.connect(self.target_path)
            except OSError:
                c.close()
                v.close()
                continue
            c.setblocking(False)
            v.setblocking(False)
            self.conns.append((c, v))
            self.pipes.append(_Pipe(self, c, v))
            self.pipes.append(_Pipe(self, v, c))

    def _read(self, pipe, now):
        try:
            data, anc, _, _ = pipe.src.recvmsg(65536, socket.CMSG_SPACE(28 * 4))
        except (BlockingIOError, InterruptedError):
            return
        except OSError:
            data, anc = b'', []
        fds = []
        for level, typ, cdata in anc:
            if level == socket.SOL_SOCKET and typ == socket.SCM_RIGHTS:
                a = array.array('i')
                a.frombytes(cdata[:len(cdata) - (len(cdata) % a.itemsize)])
                fds.extend(a)
        if not data:
            pipe.eof = True
            pipe.queue.append((now + self._delay(self.profile), None, fds))
            return
        p = self.profile
        if self.truncate_next and pipe.src is self._client_of(pipe):
            data = data[:self.truncate_next]
            self.truncate_next = 0
        chunks = [data]
        if p.fragment and len(data) > 1:
            cuts = sorted(self.rng.sample(range(1, len(data)), min(len(data) - 1, self.rng.randint(1, 4))))
            chunks = [data[i:j] for i, j in zip([0] + cuts, cuts + [len(data)])]
        due = now
        for i, ch in enumerate(chunks):
            d = self._delay(p)
            if p.rate_kbit:
                tx = len(ch) * 8 / (p.rate_kbit * 1000.0)
                start = max(now, pipe.next_free)
                pipe.next_free = start + tx
                d += pipe.next_free - now
            due = max(due, now + d)
            pipe.queue.append((due, ch, fds if i == 0 else []))
        pipe.bytes += len(data)

    def _client_of(self, pipe):
        for c, v in self.conns:
            if pipe.src is c or pipe.dst is c:
                return c
        return None

    def _write(self, pipe, now):
        while pipe.queue and pipe.queue[0][0] <= now and now >= self.partitioned_until:
            due, data, fds = pipe.queue[0]
            if data is None:
                try:
                    pipe.dst.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
                pipe.queue.pop(0)
                for fd in fds:
                    os.close(fd)
                continue
            try:
                if fds:
                    n = pipe.dst.sendmsg([data], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array('i', fds))])
                else:
                    n = pipe.dst.send(data)
            except (BlockingIOError, InterruptedError):
                return
            except OSError:
                self._close_queue_fds(pipe)
                pipe.eof = True
                return
            for fd in fds:
                os.close(fd)
            if n < len(data):
                pipe.queue[0] = (due, data[n:], [])
                return
            pipe.queue.pop(0)

    def _run(self):
        while not self.stop_flag:
            with self.lock:
                now = time.monotonic()
                self._accept()
                rs = [self.lsock] + [p.src for p in self.pipes
                                     if not p.eof and p.src.fileno() >= 0 and self._can_read(p)]
                for p in self.pipes:
                    if p.src.fileno() >= 0 and p.dst.fileno() >= 0:
                        self._write(p, now)
                dead = [(c, v) for c, v in self.conns
                        if all(p.eof and not p.queue for p in self.pipes if p.src in (c, v))]
                for c, v in dead:
                    self.pipes = [p for p in self.pipes if p.src not in (c, v)]
                    self.conns.remove((c, v))
                    c.close()
                    v.close()
                ws = []
                waits = []
                for p in self.pipes:
                    if not p.queue:
                        continue
                    due = max(p.queue[0][0], self.partitioned_until)
                    if due <= now:
                        if p.dst.fileno() >= 0:
                            ws.append(p.dst)
                    else:
                        waits.append(due)
            timeout = 0.05
            if waits:
                timeout = max(0.001, min(timeout, min(waits) - time.monotonic()))
            try:
                r, _, _ = select.select([s for s in rs if s.fileno() >= 0], [s for s in ws if s.fileno() >= 0], [], timeout)
            except (OSError, ValueError):
                continue
            with self.lock:
                now = time.monotonic()
                for p in list(self.pipes):
                    if p.src in r and self._can_read(p):
                        self._read(p, now)
                if self.lsock in r:
                    self._accept()


class KernelNetem:
    def __init__(self, listen_path, target_path, profile=CLEAN, port=7701):
        self.listen_path, self.target_path, self.port = listen_path, target_path, port
        sh = lambda *a: subprocess.run(a, check=True, capture_output=True)
        self.holder = subprocess.Popen(['unshare', '-n', 'sleep', 'infinity'])
        time.sleep(0.1)
        self.ns = ['nsenter', '-t', str(self.holder.pid), '-n']
        sh('ip', 'link', 'add', 'vn0', 'type', 'veth', 'peer', 'name', 'vn1')
        sh('ip', 'link', 'set', 'vn1', 'netns', str(self.holder.pid))
        sh('ip', 'addr', 'add', '10.77.0.1/24', 'dev', 'vn0')
        sh('ip', 'link', 'set', 'vn0', 'up')
        sh(*self.ns, 'ip', 'addr', 'add', '10.77.0.2/24', 'dev', 'vn1')
        sh(*self.ns, 'ip', 'link', 'set', 'vn1', 'up')
        sh(*self.ns, 'ip', 'link', 'set', 'lo', 'up')
        self.profile = None
        self._timer = None
        self._closed = False
        self._lock = threading.Lock()
        self.set_profile(profile)
        here = os.path.dirname(os.path.abspath(__file__))
        relay = [os.environ.get('PYTHON', 'python3'), '-I', os.path.join(here, 'relay.py')]
        self.server = subprocess.Popen(relay + ['tcp2unix', f'10.77.0.1:{port}', target_path])
        self.client = subprocess.Popen(self.ns + relay + ['unix2tcp', listen_path, f'10.77.0.1:{port}'])
        for _ in range(50):
            if os.path.exists(listen_path):
                break
            time.sleep(0.05)

    def _apply_profile(self, p):
        verb = 'add' if self.profile is None else 'change'
        for pre, dev in (([], 'vn0'), (self.ns, 'vn1')):
            subprocess.run(pre + ['tc', 'qdisc', verb, 'dev', dev, 'root'] + p.tc_args(),
                           check=True, capture_output=True)
        self.profile = p

    def _cancel_timer(self):
        if self._timer is not None:
            self._timer.cancel()
            self._timer = None

    def set_profile(self, p):
        with self._lock:
            self._cancel_timer()
            if not self._closed:
                self._apply_profile(p)

    def partition(self, ms):
        with self._lock:
            self._cancel_timer()
            if self._closed:
                return
            self._apply_profile(Profile(loss_pct=100))

            def _restore():
                with self._lock:
                    self._timer = None
                    if not self._closed:
                        self._apply_profile(CLEAN)

            t = threading.Timer(ms / 1000.0, _restore)
            t.daemon = True
            self._timer = t
            t.start()

    def heal(self):
        self.set_profile(CLEAN)

    def idle(self):
        return True

    def close(self):
        with self._lock:
            self._closed = True
            self._cancel_timer()
        for p in (self.client, self.server, self.holder):
            if p is not None:
                p.kill()
                p.wait()
        subprocess.run(['ip', 'link', 'del', 'vn0'], capture_output=True)
