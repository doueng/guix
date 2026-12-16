import dataclasses
import select
import subprocess
import time

from netem.shaper import CLEAN, KernelNetem, Shaper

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

class KernelLink(KernelNetem):
    def set_profile(self, p):
        # tc refuses reorder with no base delay.
        if p is not None and p.reorder_pct and not p.delay_ms:
            p = dataclasses.replace(p, delay_ms=max(1, p.jitter_ms))
        super().set_profile(p)

    def heal(self):
        # tc qdisc change keeps already-queued packets on the old schedule; deleting drops them so TCP resends immediately.
        for pre, dev in (([], 'vn0'), (self.ns, 'vn1')):
            subprocess.run(pre + ['tc', 'qdisc', 'del', 'dev', dev, 'root'], capture_output=True)
        self.profile = None
        self.set_profile(CLEAN)
