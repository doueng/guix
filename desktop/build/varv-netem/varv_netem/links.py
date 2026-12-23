import random
import select
import socket
import threading
import time

from netem.shaper import CLEAN, Profile, Shaper  # noqa: F401

CAP = 256 * 1024

class BoundedShaper(Shaper):
    def _queued(self, p):
        return sum(len(d) for _, d, _ in p.queue if d)

    def _run(self):
        while not self.stop_flag:
            with self.lock:
                now = time.monotonic()
                self._accept()
                for p in self.pipes:
                    if p.src.fileno() >= 0 and p.dst.fileno() >= 0:
                        self._write(p, now)
                rs = [self.lsock] + [p.src for p in self.pipes
                                     if not p.eof and p.src.fileno() >= 0 and self._queued(p) < CAP]
                ws = [p.dst for p in self.pipes if p.queue and p.queue[0][0] <= now
                      and now >= self.partitioned_until and p.dst.fileno() >= 0]
                waits = [q[0][0] for q in (p.queue for p in self.pipes) if q]
                dead = [(c, v) for c, v in self.conns
                        if all(p.eof and not p.queue for p in self.pipes if p.src in (c, v))]
                for c, v in dead:
                    self.pipes = [p for p in self.pipes if p.src not in (c, v)]
                    self.conns.remove((c, v))
                    c.close()
                    v.close()
            timeout = 0.05
            if waits:
                timeout = max(0.0, min(timeout, min(waits) - time.monotonic()))
            if self.partitioned_until:
                timeout = min(timeout, max(0.0, self.partitioned_until - time.monotonic()) or 0.05)
            try:
                r, _, _ = select.select([s for s in rs if s.fileno() >= 0],
                                        [s for s in ws if s.fileno() >= 0], [], timeout)
            except (OSError, ValueError):
                continue
            with self.lock:
                now = time.monotonic()
                for p in list(self.pipes):
                    if p.src in r and self._queued(p) < CAP:
                        self._read(p, now)
                if self.lsock in r:
                    self._accept()

class TcpLink(BoundedShaper):
    def __init__(self, target_port, profile=CLEAN, seed=0, name='link'):
        self.name = name
        self.target_port = target_port
        self.profile = profile
        self.rng = random.Random(seed)
        self.partitioned_until = 0.0
        self.pipes = []
        self.conns = []
        self.lock = threading.Lock()
        self.stop_flag = False
        self.truncate_next = 0
        self.accepted = 0
        self.refused = 0
        self.cut_reply_pct = 0.0
        self.cut = 0
        self.lsock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.lsock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.lsock.bind(('127.0.0.1', 0))
        self.lsock.listen(128)
        self.lsock.setblocking(False)
        self.port = self.lsock.getsockname()[1]
        self.listen_path = None
        self.thread = threading.Thread(target=self._run, daemon=True, name=name)
        self.thread.start()

    def _accept(self):
        while True:
            try:
                c, _ = self.lsock.accept()
            except (BlockingIOError, OSError):
                return
            self.accepted += 1
            port = self.target_port()
            v = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            try:
                if not port:
                    raise ConnectionRefusedError
                v.settimeout(1.0)
                v.connect(('127.0.0.1', port))
            except OSError:
                self.refused += 1
                c.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, b'\x01\0\0\0\0\0\0\0')
                c.close()
                v.close()
                continue
            c.setblocking(False)
            v.setblocking(False)
            self.conns.append((c, v))
            from netem.shaper import _Pipe
            self.pipes.append(_Pipe(self, c, v))
            self.pipes.append(_Pipe(self, v, c))

    def _write(self, pipe, now):
        if self.cut_reply_pct and pipe.queue and pipe.queue[0][1] and pipe.queue[0][0] <= now \
                and any(pipe.src is v for _, v in self.conns) and self.rng.random() * 100 < self.cut_reply_pct:
            for c, v in list(self.conns):
                if pipe.src is v:
                    self.cut += 1
                    for s in (c, v):
                        try:
                            s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, b'\x01\0\0\0\0\0\0\0')
                            s.close()
                        except OSError:
                            pass
                    self.conns.remove((c, v))
                    self.pipes = [p for p in self.pipes if p.src not in (c, v)]
            return
        return super()._write(pipe, now)

    def vanish(self, client_sock):
        try:
            name = client_sock.getsockname()
        except OSError:
            return False
        with self.lock:
            for c, v in list(self.conns):
                try:
                    peer = c.getpeername()
                except OSError:
                    continue
                if peer == name:
                    self.conns.remove((c, v))
                    self.pipes = [p for p in self.pipes if p.src not in (c, v)]
                    self.zombies = getattr(self, 'zombies', []) + [v]
                    c.close()
                    return True
        return False

    def heal(self):
        self.cut_reply_pct = 0.0
        super().heal()

    def close(self):
        self.stop_flag = True
        self.thread.join(2)
        self.reset_all()
        self.lsock.close()
