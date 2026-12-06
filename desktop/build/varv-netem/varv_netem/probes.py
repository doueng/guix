"""Deterministic probes of one throwaway controller, for what a random
search reaches slowly: what clients see across a restart, what stalled
connections hold, and what a frozen controller does to its callers. Each
returns a dict of measurements."""
import os
import signal
import socket
import threading
import time

from varv_netem.actions import World
from varv_netem.world import CallError, call


def _hammer(port_of, token, stop, out, command='threads', args=None, mutate=False):
    n = 0
    while not stop.is_set():
        n += 1
        try:
            if mutate:
                r = call(port_of(), token, 'thread!', {':title': f'hammer-{threading.get_ident()}-{n}'}, None, timeout=5)
            else:
                r = call(port_of(), token, command, args or {}, None, timeout=5)
            out.append('ok' if ':ok' in r else 'err')
        except CallError as e:
            out.append(e.kind)
        time.sleep(0.005)


def restart_window(graceful=True, clients=8, mutate=False):
    """CLIENTS call the controller in a loop, as Workers and the Router do,
    straight at the port file's port (call! reads it per call), while it is
    stopped (SIGTERM, as on a code change, or SIGKILL) and started again."""
    w = World()
    try:
        port_file = os.path.join(w.ctl.dir, 'port')

        def port_of():
            try:
                return int(open(port_file).read())
            except (OSError, ValueError):
                return None
        stop, outs = threading.Event(), [[] for _ in range(clients)]
        ts = [threading.Thread(target=_hammer, args=(port_of, w.token, stop, o), kwargs={'mutate': mutate}, daemon=True)
              for o in outs]
        for t in ts:
            t.start()
        time.sleep(1.0)
        t0 = time.monotonic()
        w.ctl.stop(crash=not graceful)
        down = time.monotonic() - t0
        stale = os.path.exists(port_file)
        w.ctl.start()
        up = time.monotonic() - t0
        time.sleep(1.0)
        stop.set()
        for t in ts:
            t.join(10)
        kinds = {}
        for o in outs:
            for k in o:
                kinds[k] = kinds.get(k, 0) + 1
        res = {'graceful': graceful, 'stop_s': round(down, 2), 'back_s': round(up, 2),
               'port_file_left': stale, 'results': kinds}
        if mutate:
            st = w.ctl.inspect()
            res['threads_committed'] = len(st[':threads'])
            res['ok_replies'] = kinds.get('ok', 0) + 1   # + the prelude-free world's none
        return res
    finally:
        w.close()


def stalled_connections(n=200, hold_s=3.0):
    """N clients connect and send half a request, then hold: what the
    controller's thread per connection keeps, and whether a well-behaved
    caller still gets through."""
    w = World()
    try:
        before = w._resources()
        socks = []
        for _ in range(n):
            try:
                s = socket.create_connection(('127.0.0.1', w.ctl.ctl_port), timeout=2)
                s.sendall(b'{:command :threads')
                socks.append(s)
            except OSError:
                break
        time.sleep(0.5)
        during = w._resources()
        t0 = time.monotonic()
        try:
            call(w.ctl.ctl_port, w.token, 'threads', {}, None, timeout=10)
            ok_s = round(time.monotonic() - t0, 3)
        except CallError as e:
            ok_s = e.kind
        time.sleep(hold_s)
        # A trickle: one byte every 8 s keeps a connection past the 10 s read timeout.
        trickle = socket.create_connection(('127.0.0.1', w.ctl.ctl_port), timeout=2)
        for _ in range(3):
            trickle.sendall(b' ')
            time.sleep(8)
        trickling = w._resources()['in_flight']
        for s in socks:
            s.close()
        trickle.close()
        time.sleep(1.0)
        after = w._resources()
        return {'opened': len(socks), 'before': before, 'during': during, 'call_while_stalled_s': ok_s,
                'in_flight_with_one_trickle_after_24s': trickling, 'after': after}
    finally:
        w.close()


def frozen_controller(freeze_s=8.0):
    """SIGSTOP the controller (a swap storm or a stuck GC does the same) and
    see what a caller with call!'s settings, no connect or read timeout,
    gets: here bounded at 30 s."""
    w = World()
    try:
        os.kill(w.ctl.proc.pid, signal.SIGSTOP)
        res = {}
        t0 = time.monotonic()

        def cont():
            time.sleep(freeze_s)
            os.kill(w.ctl.proc.pid, signal.SIGCONT)
        threading.Thread(target=cont, daemon=True).start()
        try:
            call(w.ctl.ctl_port, w.token, 'threads', {}, None, timeout=30)
            res['answered_after_s'] = round(time.monotonic() - t0, 2)
        except CallError as e:
            res['error'] = e.kind
        res['alive'] = w.ctl.alive()
        return res
    finally:
        w.close()


def frozen_view(commands=12, backlog=1, call_timeout=60):
    """An Inbox view (the Emacs varv-super daemon, Tern) that registered its
    port and is now busy: it listens but does not accept. Every commit tells
    it to reload by connecting to that port, inside the command."""
    w = World()
    try:
        view = socket.socket()
        view.bind(('127.0.0.1', 0))
        view.listen(backlog)
        port = view.getsockname()[1]
        d = os.path.join(w.ctl.dir, 'listeners')
        os.makedirs(d, exist_ok=True)
        open(os.path.join(d, str(port)), 'w').write(str(port))
        times = []
        for n in range(commands):
            t0 = time.monotonic()
            try:
                call(w.ctl.ctl_port, w.token, 'thread!', {':title': f'view-{n}'}, f'v-{n}', timeout=call_timeout)
                times.append(round(time.monotonic() - t0, 2))
            except CallError as e:
                times.append(e.kind)
        t0 = time.monotonic()
        try:
            call(w.ctl.ctl_port, w.token, 'threads', {}, None, timeout=60)
            read_s = round(time.monotonic() - t0, 2)
        except CallError as e:
            read_s = e.kind
        left = os.listdir(d)
        view.close()
        fast = [t for t in times if isinstance(t, float) and t < 1]
        slow = [t for t in times if not (isinstance(t, float) and t < 1)]
        return {'backlog': backlog, 'commits': commands, 'fast': len(fast), 'slow_or_timeout': slow,
                'first_slow_at': next((i for i, t in enumerate(times) if not (isinstance(t, float) and t < 1)), None),
                'read_after_s': read_s, 'listener_still_registered': bool(left)}
    finally:
        w.close()


if __name__ == '__main__':
    import json
    import sys
    which = sys.argv[1:] or ['restart', 'crash', 'mutate', 'stalled', 'frozen']
    for k in which:
        r = {'restart': lambda: restart_window(True), 'crash': lambda: restart_window(False),
             'mutate': lambda: restart_window(True, mutate=True), 'mutate-crash': lambda: restart_window(False, mutate=True),
             'stalled': stalled_connections, 'frozen': frozen_controller, 'view': frozen_view,
             'view50': lambda: frozen_view(commands=56, backlog=50, call_timeout=20)}[k]()
        print(k, json.dumps(r, default=str))
        sys.stdout.flush()
