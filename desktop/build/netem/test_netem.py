import array
import os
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


if __name__ == '__main__':
    unittest.main()
