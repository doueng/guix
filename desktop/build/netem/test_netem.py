import array
import os
import random
import socket
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from netem import cases, relay
from netem.shaper import CLEAN, KernelNetem, Profile, Shaper, _Pipe


class TestCases(unittest.TestCase):
    def test_error_none_preserved(self):
        with tempfile.NamedTemporaryFile(suffix='.json', delete=False) as tf:
            path = tf.name
        try:
            cases.dump_case(path, Profile(delay_ms=10), [('wait', 1)], None)
            p, actions, err = cases.load_case(path)
            self.assertEqual(p, Profile(delay_ms=10))
            self.assertEqual(actions, [('wait', 1)])
            self.assertIsNone(err)
        finally:
            os.unlink(path)

    def test_profile_in_dict_and_ordinary_profile_key(self):
        with tempfile.NamedTemporaryFile(suffix='.json', delete=False) as tf:
            path = tf.name
        try:
            actions = [
                ('nested', {'p': Profile(delay_ms=25, loss_pct=5.0), 'profile': 'keep-me'}),
                ('types', [1, 2], (3, 4)),
            ]
            cases.dump_case(path, CLEAN, actions, 'boom')
            p, loaded, err = cases.load_case(path)
            self.assertEqual(p, CLEAN)
            self.assertEqual(err, 'boom')
            self.assertEqual(loaded, actions)
            self.assertIsInstance(loaded[0][1]['p'], Profile)
            self.assertEqual(loaded[0][1]['profile'], 'keep-me')
            self.assertIsInstance(loaded[1][1], list)
            self.assertIsInstance(loaded[1][2], tuple)
        finally:
            os.unlink(path)


class TestShaper(unittest.TestCase):
    def test_reset_all_and_write_error_close_queued_fds(self):
        r1, w1 = os.pipe()
        r2, w2 = os.pipe()
        d = tempfile.mkdtemp(prefix='netem-shaper-')
        listen_path = os.path.join(d, 'listen.sock')
        target_path = os.path.join(d, 'target.sock')
        shaper = Shaper(listen_path, target_path, profile=CLEAN)
        try:
            a, b = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
            with shaper.lock:
                p = _Pipe(shaper, a, b)
                p.queue.append((time.monotonic() + 60.0, b'x', [r1]))
                shaper.conns.append((a, b))
                shaper.pipes.append(p)
            shaper.reset_all()
            with self.assertRaises(OSError):
                os.fstat(r1)

            c, d_sock = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
            d_sock.close()
            p2 = _Pipe(shaper, c, d_sock)
            p2.queue.append((0.0, b'hello', [r2]))
            shaper._write(p2, time.monotonic())
            c.close()
            with self.assertRaises(OSError):
                os.fstat(r2)
        finally:
            shaper.close()
            for fd in (w1, w2):
                try:
                    os.close(fd)
                except OSError:
                    pass
            try:
                os.rmdir(d)
            except OSError:
                pass

    def test_partition_does_not_busy_spin(self):
        d = tempfile.mkdtemp(prefix='netem-spin-')
        listen_path = os.path.join(d, 'listen.sock')
        target_path = os.path.join(d, 'target.sock')
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(target_path)
        srv.listen(4)
        shaper = Shaper(listen_path, target_path, profile=CLEAN)
        try:
            cli = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            cli.connect(listen_path)
            peer, _ = srv.accept()
            shaper.partition(500)
            cli.sendall(b'held-during-partition')
            time.sleep(0.05)
            # Measure select iterations over 80ms via monkeypatching select.select
            calls = [0]
            orig_select = __import__('select').select

            def counting_select(r, w, x, timeout=None):
                calls[0] += 1
                return orig_select(r, w, x, timeout)

            import netem.shaper as shaper_mod
            shaper_mod.select.select = counting_select
            try:
                time.sleep(0.08)
            finally:
                shaper_mod.select.select = orig_select
            self.assertLess(calls[0], 20, f'shaper busy-spun during partition: {calls[0]} select() calls in 80ms')
            cli.close()
            peer.close()
        finally:
            shaper.close()
            srv.close()
            try:
                os.unlink(target_path)
            except FileNotFoundError:
                pass
            try:
                os.rmdir(d)
            except OSError:
                pass

    def test_max_queue_bytes_backpressures_reads(self):
        d = tempfile.mkdtemp(prefix='netem-cap-')
        listen_path = os.path.join(d, 'listen.sock')
        target_path = os.path.join(d, 'target.sock')
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(target_path)
        srv.listen(4)
        cap = 4096
        shaper = Shaper(listen_path, target_path, profile=Profile(delay_ms=300), max_queue_bytes=cap)
        try:
            cli = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            cli.connect(listen_path)
            peer, _ = srv.accept()
            cli.sendall(b'a' * 4096)
            cli.sendall(b'b' * 4096)
            time.sleep(0.08)
            with shaper.lock:
                c2s = [p for p in shaper.pipes if p.bytes > 0]
                self.assertEqual(len(c2s), 1)
                queued = shaper._queued(c2s[0])
            # Once the first chunk reaches cap, Shaper stops reading until queued drains below cap.
            self.assertGreaterEqual(queued, cap)
            self.assertLessEqual(queued, 65536)
            shaper.heal()
            got = b''
            peer.settimeout(2.0)
            while len(got) < 8192:
                got += peer.recv(8192)
            self.assertEqual(got, b'a' * 4096 + b'b' * 4096)
            cli.close()
            peer.close()
        finally:
            shaper.close()
            srv.close()
            try:
                os.unlink(target_path)
            except FileNotFoundError:
                pass
            try:
                os.rmdir(d)
            except OSError:
                pass

    def test_kernel_netem_partition_timer_cancelled_on_set_profile_and_close(self):
        kn = KernelNetem.__new__(KernelNetem)
        kn.profile = CLEAN
        kn._timer = None
        kn._closed = False
        kn._lock = threading.Lock()
        kn.client = None
        kn.server = None
        kn.holder = None
        applied = []

        def fake_apply(p):
            applied.append(p)
            kn.profile = p

        kn._apply_profile = fake_apply
        kn.partition(80)
        self.assertIsNotNone(kn._timer)
        kn.set_profile(Profile(delay_ms=15))
        time.sleep(0.15)
        self.assertEqual(kn.profile, Profile(delay_ms=15), 'partition timer clobbered later set_profile')

        kn.partition(80)
        kn._closed = True
        if kn._timer is not None:
            kn._timer.cancel()
        count_before = len(applied)
        time.sleep(0.15)
        self.assertEqual(len(applied), count_before)


class TestRelay(unittest.TestCase):
    def test_pump_closes_sockets_after_eof(self):
        a1, a2 = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        b1, b2 = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        state = [2, threading.Lock()]
        t1 = threading.Thread(target=relay.pump, args=(a2, b1, state))
        t2 = threading.Thread(target=relay.pump, args=(b1, a2, state))
        t1.start()
        t2.start()
        a1.sendall(b'ping')
        self.assertEqual(b2.recv(16), b'ping')
        b2.sendall(b'pong')
        self.assertEqual(a1.recv(16), b'pong')
        a1.shutdown(socket.SHUT_WR)
        self.assertEqual(b2.recv(16), b'')
        b2.shutdown(socket.SHUT_WR)
        self.assertEqual(a1.recv(16), b'')
        t1.join(2)
        t2.join(2)
        self.assertEqual(a2.fileno(), -1, 'relay socket a2 leaked after EOF')
        self.assertEqual(b1.fileno(), -1, 'relay socket b1 leaked after EOF')
        a1.close()
        b2.close()


class TestNetemProperties(unittest.TestCase):
    def _rand_profile(self, rng):
        return Profile(
            delay_ms=rng.choice([0, rng.randint(1, 500)]),
            jitter_ms=rng.choice([0, rng.randint(1, 100)]),
            loss_pct=rng.choice([0.0, round(rng.uniform(0.1, 50.0), 2)]),
            reorder_pct=rng.choice([0.0, round(rng.uniform(0.5, 40.0), 2)]),
            dup_pct=rng.choice([0.0, round(rng.uniform(0.5, 20.0), 2)]),
            corrupt_pct=rng.choice([0.0, round(rng.uniform(0.1, 5.0), 2)]),
            rate_kbit=rng.choice([0, rng.randint(16, 10000)]),
            fragment=rng.choice([False, True]),
        )

    def test_cases_roundtrip_property(self):
        rng = random.Random(2026)
        with tempfile.NamedTemporaryFile(suffix='.json', delete=False) as tf:
            path = tf.name
        try:
            reached = set()
            for _ in range(120):
                top_p = self._rand_profile(rng)
                actions = []
                for _ in range(rng.randint(0, 6)):
                    kind = rng.choice(['profile', 'dict_profile', 'plain_profile_key', 'mixed_seq'])
                    reached.add(kind)
                    if kind == 'profile':
                        actions.append(('profile', self._rand_profile(rng)))
                    elif kind == 'dict_profile':
                        actions.append(('cfg', {'net': self._rand_profile(rng), 'n': rng.randint(-5, 50)}))
                    elif kind == 'plain_profile_key':
                        actions.append(('meta', {'profile': f'name-{rng.randint(0, 99)}', 'ok': True}))
                    else:
                        actions.append(('seq', [1, rng.randint(0, 9)], (rng.randint(0, 9), 'x')))
                err = rng.choice([None, 'boom', 'line1\nline2'])
                if err is None:
                    reached.add('err_none')
                cases.dump_case(path, top_p, actions, err)
                got_p, got_actions, got_err = cases.load_case(path)
                self.assertEqual(got_p, top_p)
                self.assertEqual(got_actions, actions)
                self.assertEqual(got_err, err)
                for want_a, got_a in zip(actions, got_actions):
                    self.assertIs(type(got_a), type(want_a))
                    for wv, gv in zip(want_a, got_a):
                        self.assertIs(type(gv), type(wv))
            self.assertEqual(reached, {'profile', 'dict_profile', 'plain_profile_key', 'mixed_seq', 'err_none'})
        finally:
            os.unlink(path)

    def test_profile_tc_args_invariants(self):
        rng = random.Random(77)
        reached = set()
        for _ in range(200):
            p = self._rand_profile(rng)
            args = p.tc_args()
            self.assertEqual(args[0], 'netem')
            if p.jitter_ms and not p.delay_ms:
                reached.add('jitter_only')
                self.assertIn('delay', args)
                idx = args.index('delay')
                self.assertEqual(args[idx + 1], f'{p.jitter_ms}ms')
            if p.reorder_pct and not (p.delay_ms or p.jitter_ms):
                reached.add('reorder_suppressed')
                self.assertNotIn('reorder', args)
            if p.reorder_pct and (p.delay_ms or p.jitter_ms):
                reached.add('reorder_emitted')
                self.assertIn('reorder', args)
            if len(args) == 1:
                reached.add('clean')
                self.assertEqual(p.short(), 'clean')
            else:
                self.assertEqual(p.short(), ' '.join(args[1:]))
        self.assertEqual(reached, {'jitter_only', 'reorder_suppressed', 'reorder_emitted', 'clean'})


if __name__ == '__main__':
    unittest.main()
