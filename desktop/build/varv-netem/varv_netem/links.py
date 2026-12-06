"""Impaired TCP links in front of the throwaway controller.

rex-netem's BoundedShaper (segel-netem's shaper with a 256 KB window per
direction) moved from Unix sockets to loopback TCP. The target is a function,
since a restarted controller listens on a new port. While the target refuses,
an accepted client is reset at once, which the client reads as the connection
refused or reset errors the person sees while varv super restarts."""
import socket

from rex_netem.links import BoundedShaper
from segel_netem.shaper import CLEAN, Profile  # noqa: F401  (re-exported)
import random
import threading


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
        self.cut_reply_pct = 0.0  # chance a reply is lost: the client is reset instead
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
            from segel_netem.shaper import _Pipe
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
        """The phone behind CLIENT_SOCK goes away without a FIN or a reset (it
        sleeps, or leaves coverage): its connection is cut here and the server
        side is held open, unread, for good."""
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
