"""segel-netem's shaper with backpressure.

segel_netem.shaper.Shaper reads its source as fast as it can and queues what
the profile holds back, so behind it a slow link or a client that stops
reading never pushes back on the server: the shaper takes the backlog. A Rex
data stream is mostly server to client, so here each direction stops reading
once CAP bytes wait in it, as a TCP window would fill. The kernel backend
needs nothing of this: its relay writes with blocking sends."""
import dataclasses
import select
import subprocess
import time

from segel_netem.shaper import CLEAN, KernelNetem, Shaper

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
    """segel-netem's kernel netem link, healed by replacing the qdisc: tc
    qdisc change keeps the packets netem already holds on their old schedule,
    so a 64 kbit backlog would take minutes to drain after healing. Deleting
    the qdisc drops them, and TCP resends them at once over the clean link."""

    def set_profile(self, p):
        # tc refuses jitter, and reorder, with no base delay (segel-netem's
        # tc_args emits delay 0ms Jms), so jitter alone becomes the delay.
        if p is not None and (p.reorder_pct or p.jitter_ms) and not p.delay_ms:
            p = dataclasses.replace(p, delay_ms=max(1, p.jitter_ms))
        super().set_profile(p)

    def heal(self):
        for pre, dev in (([], 'vn0'), (self.ns, 'vn1')):
            subprocess.run(pre + ['tc', 'qdisc', 'del', 'dev', dev, 'root'], capture_output=True)
        self.profile = None
        self.set_profile(CLEAN)
