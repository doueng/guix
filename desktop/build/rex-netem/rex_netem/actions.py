"""Rex clients against a throwaway Rex server through impaired links.

A test case is a netem profile for the remote link plus a list of actions;
World.run plays them, probing after each, and World.heal_and_check heals the
links, reconnects every client and asserts the invariants. Cases are dumped
and loaded in the netem JSON case format (desktop/build/netem).

Links: 'wan' is the phone's path (Rex over Tailscale), shaped by the drawn
profile; 'lan' is the laptop's own path, clean unless an action shapes,
partitions or resets it (a laptop that sleeps). The probe is a client on the
server's own socket, attached to block 0, which it types into after every
action, so a stalled or slow client that holds up others shows there."""
import json
import os
import random
import re
import resource
import socket
import struct
import sys
import time

from netem.shaper import CLEAN, KernelNetem, Profile, Shaper
from netem.cases import dump_case, load_case  # noqa: F401  (same repro format)

from . import ws as wsmod
from .links import BoundedShaper, KernelLink
from .rex import FLAVOR, PANE_PROG, Closed, Control, RexError, RexServer, Stream, Timeout

RESPONSIVE_S = 1.0        # a clean-path request, and the probe's echo, must take at most this
CONVERGE_S = 8.0          # after healing, every client must show the final tags within this
FD_SLACK = 8
RSS_SLACK_KB = int(os.environ.get('REX_NETEM_RSS_MB', '192')) * 1024   # after everyone left
PEAK_RSS_KB = int(os.environ.get('REX_NETEM_PEAK_MB', '256')) * 1024   # at any moment
SIZES = {'laptop': (200, 50), 'phone': (49, 45), 'cli': (80, 24)}

_soft, _hard = resource.getrlimit(resource.RLIMIT_NOFILE)
resource.setrlimit(resource.RLIMIT_NOFILE, (_hard, _hard))


class InvariantBroken(AssertionError):
    pass


def pane_options(log):
    return {'command': [sys.executable, PANE_PROG, log], 'shell': 'none'}


class Client:
    """One Rex client: a control connection and a stream per pane it shows.
    A laptop claims what it shows (take) at its window's size, as brygga
    does after every connect (T248); a phone asks in line (request) at its
    size, as the Rex app does; a cli client only types."""

    def __init__(self, world, n, kind, link, size):
        self.w, self.n, self.kind, self.link = world, n, kind, link
        self.size = tuple(size)
        self.ctl = None
        self.token = None
        self.streams = {}        # bid -> Stream
        self.dead_streams = []   # streams replaced by a fresh HELLO (not resumed)
        self.seq = 0
        self.gone = False        # left for good (detach or drop)
        self.dropped_at = None
        self.stalled = False

    @property
    def path(self):
        return self.w.link_path[self.link]

    def label(self):
        return f'{self.kind}{self.n}'

    def connect(self, timeout=5.0, streams=True):
        old = self.ctl
        self.ctl = Control(self.path, label=self.label(), kind='app',
                           platform='ios' if self.kind == 'phone' else 'linux',
                           token=self.token, timeout=timeout)
        self.w.conns.append(self.ctl)
        self.token = self.ctl.token
        sid = self.w.sid
        self.ctl.request('session.attach', {'session_id': sid}, timeout)
        if self.kind != 'cli':
            self.claim(timeout, streams)
        return old

    def shown(self):
        """The blocks of the active window, from a fresh view."""
        return self.w.active_blocks(self.ctl)

    def claim(self, timeout=5.0, streams=True):
        bids = self.shown()
        if not bids:
            return
        mode = 'take' if self.kind == 'laptop' else 'request'
        self.ctl.request('session.own_block', {'session_id': self.w.sid, 'block_ids': bids, 'mode': mode}, timeout)
        for b in bids:
            self.ctl.block('com.superlogical.terminal.resize', self.w.sid, b,
                           {'columns': self.size[0], 'rows': self.size[1]}, timeout)
            if streams and (b not in self.streams or self.streams[b].closed):
                self.open_stream(b, timeout)

    def open_stream(self, bid, timeout=5.0):
        old = self.streams.get(bid)
        if old is not None:
            # Resume when we can: exact byte count, the latest token.
            try:
                old.drop()
                old.t.join(2.0)   # every byte it got is counted before we RESUME
                s = Stream(self.path, resume=(old.token, old.count), timeout=timeout, feed=old.feed)
                s.resumes = getattr(old, 'resumes', 0) + 1
                self.streams[bid] = s
                self.w.conns.append(s)
                return s
            except RexError as e:
                self.w.note(f'{self.label()}: resume of {bid[-6:]} refused ({e}); fresh HELLO')
                self.dead_streams.append((bid, old))
        t = self.ctl.request('data.connect', {'session_id': self.w.sid, 'block_id': bid, 'data_ref_id': 'terminal',
                                              'subprotocol': 'rex.data.terminal.v1'}, timeout)
        s = Stream(self.path, ticket=t['ticket'], timeout=timeout)
        s.resumes = 0
        self.streams[bid] = s
        self.w.conns.append(s)
        return s

    def tag(self):
        self.seq += 1
        return f'c{self.n}.{self.seq}'

    def alive(self):
        return self.ctl is not None and not self.ctl.closed and not self.gone

    def set_stalled(self, on):
        self.stalled = on
        for x in [self.ctl] + list(self.streams.values()):
            if x is not None:
                (x.ws.paused.set if on else x.ws.paused.clear)()

    def drop_all(self):
        for x in [self.ctl] + list(self.streams.values()):
            if x is not None:
                x.drop()


class World:
    def __init__(self, backend='shaper', seed=0, keep=False, limits=None):
        self.rng = random.Random(seed)
        self.backend = backend
        self.rex = RexServer(keep=keep, limits=limits)
        d = self.rex.dir
        self.link_path = {'lan': os.path.join(d, 'lan.sock'), 'wan': os.path.join(d, 'wan.sock')}
        self.lan = BoundedShaper(self.link_path['lan'], self.rex.sock, seed=seed)
        if backend == 'kernel':
            self.wan = KernelLink(self.link_path['wan'], self.rex.sock)
        else:
            self.wan = BoundedShaper(self.link_path['wan'], self.rex.sock, seed=seed + 1)
        self.links = {'lan': self.lan, 'wan': self.wan}
        self.clients = []
        self.conns = []          # every connection we opened, for close()
        self.raw = []            # raw sockets held open on purpose
        self.log = []
        self.notes = []
        self.acked = {}          # tag -> bid (the write's response arrived)
        self.sent = {}           # tag -> bid (sent; may or may not have run)
        self.ordered = []        # lists of tags sent in order on one connection
        self.cli_worst = 0.0
        self.worst = 0.0
        self.blocks = {}         # bid -> program log path
        # The session, its first pane, and the probe on the clean path.
        self.probe = Control(self.rex.sock, label='probe', kind='cli')
        self.conns.append(self.probe)
        self.sid = self.probe.request('session.create', {'label': 'netem'})['session_id']
        self.probe.request('session.attach', {'session_id': self.sid})
        self.b0 = self.new_window(self.probe)[0]
        self.probe.request('session.disown_block', {'session_id': self.sid, 'block_ids': [self.b0]})
        t = self.probe.request('data.connect', {'session_id': self.sid, 'block_id': self.b0, 'data_ref_id': 'terminal',
                                                'subprotocol': 'rex.data.terminal.v1'})
        self.probe_stream = Stream(self.rex.sock, ticket=t['ticket'])
        self.conns.append(self.probe_stream)
        self.pseq = 0
        self.b0_floods = []
        self._wait_ready(self.b0)
        time.sleep(0.2)
        self.base_fds = self.rex.fds()
        self.base_rss = self.rex.rss_kb()
        self.base_threads = self.rex.threads()

    # -- helpers ----------------------------------------------------------------
    def note(self, s):
        self.notes.append(s)

    def new_window(self, c, label=None):
        log = os.path.join(self.rex.dir, f'pane-{len(self.blocks)}.log')
        r = c.request('session.new_window', {'session_id': self.sid,
                                             'layout': {'block': {'flavor': FLAVOR, 'options': pane_options(log)}}})
        for b in r['block_ids']:
            self.blocks[b] = log
        return r['block_ids']

    def new_split(self, c, beside, direction):
        log = os.path.join(self.rex.dir, f'pane-{len(self.blocks)}.log')
        r = c.request('session.new_split', {'session_id': self.sid, 'anchor_id': beside, 'direction': direction,
                                            'side': 'after',
                                            'layout': {'block': {'flavor': FLAVOR, 'options': pane_options(log)}}})
        for b in r.get('block_ids') or []:
            self.blocks[b] = log
        return r.get('block_ids') or []

    def _wait_ready(self, bid, timeout=5.0):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            try:
                if os.path.exists(self.blocks[bid]):
                    return True
            except KeyError:
                return False
            time.sleep(0.02)
        return False

    def view(self, c=None):
        return (c or self.probe).request('session.view', {'session_id': self.sid})

    def active_blocks(self, c=None):
        v = self.view(c)
        wins = v.get('windows') or []
        act = v.get('active_window_id')
        for w in wins:
            if w.get('window_id') == act or (act is None and w is wins[0]):
                return [b for b in re.findall(r"'block_id': '([^']+)'", repr(w)) if b in self.blocks]
        return []

    def all_blocks(self):
        r = self.probe.request('session.list_blocks', {'session_id': self.sid})
        return [b['block_id'] for b in r.get('blocks') or [] if b.get('block_id') in self.blocks]

    def client(self, i, alive=True):
        live = [c for c in self.clients if (c.alive() if alive else not c.gone)]
        return live[i % len(live)] if live else None

    def write(self, c, bid, tags, ordered=False, timeout=3.0):
        """Type tags into bid, one terminal.write per tag, each awaited."""
        for t in tags:
            self.sent[t] = bid
            try:
                c.block('com.superlogical.terminal.write', self.sid, bid, {'data': f't{t}\n'}, timeout)
                self.acked[t] = bid
            except (Timeout, Closed, RexError, OSError) as e:
                self.note(f'write {t} -> {e}')
                if isinstance(e, Timeout):
                    break

    # -- the probe: after every action ----------------------------------------------
    def check_alive(self, where):
        if not self.rex.alive():
            raise InvariantBroken(f'rex server died after {where}: {self.rex.exit_status()}\n{self.rex.tail()}')
        p = self.rex.panics()
        if p:
            raise InvariantBroken(f'rex logged a panic after {where}: {p[:3]}')

    def probe_once(self, where):
        self.check_alive(where)
        # Big outputs into block 0 first reach the probe's stream; its echo
        # comes after them, so wait for them (not timed).
        end = time.monotonic() + 120
        while self.b0_floods and time.monotonic() < end:
            self.b0_floods = [t for t in self.b0_floods if not self.probe_stream.ends_with_tag(t, 1 << 16)]
            time.sleep(0.02)
        if self.b0_floods:
            raise InvariantBroken(f'output {self.b0_floods} never reached the clean-path stream after {where}')
        t0 = time.monotonic()
        try:
            self.probe.request('server.status', {}, timeout=RESPONSIVE_S * 3)
        except (Timeout, Closed, RexError, OSError) as e:
            self.check_alive(where)
            raise InvariantBroken(f'a clean-path request failed after {where}: {e}')
        dt = time.monotonic() - t0
        # The probe's echo: typed on the clean path into block 0, which slow
        # and stalled clients also watch.
        self.pseq += 1
        tag = f'p.{self.pseq}'
        self.sent[tag] = self.b0
        try:
            self.probe.block('com.superlogical.terminal.write', self.sid, self.b0, {'data': f't{tag}\n'},
                             timeout=RESPONSIVE_S * 3)
            self.acked[tag] = self.b0
        except (Timeout, Closed, RexError, OSError) as e:
            raise InvariantBroken(f'the probe could not type after {where}: {e}')
        end = time.monotonic() + RESPONSIVE_S * 3
        while time.monotonic() < end and not self.probe_stream.ends_with_tag(tag):
            time.sleep(0.01)
        dt = max(dt, time.monotonic() - t0)
        self.worst = max(self.worst, dt)
        if not self.probe_stream.ends_with_tag(tag):
            if self.probe_stream.closed:
                raise InvariantBroken(f'the probe\'s clean-path stream closed after {where}: {self.probe_stream.ws.close_reason}')
            raise InvariantBroken(f'the probe\'s echo {tag} did not reach its clean-path stream in '
                                  f'{RESPONSIVE_S * 3:.0f}s after {where}')
        if dt > RESPONSIVE_S:
            raise InvariantBroken(f'the clean path took {dt:.2f}s (request plus echo) after {where}')
        rss = self.rex.rss_kb()
        self.peak_rss = max(getattr(self, 'peak_rss', 0), rss)
        if rss - self.base_rss > PEAK_RSS_KB:
            raise InvariantBroken(f'rex grew {(rss - self.base_rss) // 1024} MB of memory after {where}')

    # -- playing ----------------------------------------------------------------
    def run(self, profile, actions):
        self.wan.set_profile(profile)
        if not any(c.alive() for c in self.clients):
            # The cast: a laptop on the lan and a phone on the wan.
            self.do_connect('laptop', *SIZES['laptop'])
            self.do_connect('phone', *SIZES['phone'])
        for a in actions:
            self.log.append(a)
            try:
                getattr(self, 'do_' + a[0])(*a[1:])
            except (Timeout, Closed, OSError) as e:
                self.note(f'{a!r}: {e}')
            except RexError as e:
                self.note(f'{a!r}: rex said {e}')
            self.probe_once(a)

    # -- network actions --------------------------------------------------------
    def do_profile(self, link, p):
        self.links[link].set_profile(p)

    def do_partition(self, link, ms):
        self.links[link].partition(ms)

    def do_reset(self, link):
        if hasattr(self.links[link], 'reset_all'):
            self.links[link].reset_all()
        else:
            # Kernel netem has no reset: the link's clients drop their
            # sockets, as a phone that loses its network does.
            for c in self.clients:
                if c.link == link and c.alive():
                    c.drop_all()
                    c.dropped_at = time.monotonic()

    def do_sleep(self, ms):
        time.sleep(ms / 1000.0)

    # -- client actions ---------------------------------------------------------
    def do_connect(self, kind, cols, rows):
        link = 'lan' if kind == 'laptop' else 'wan'
        c = Client(self, len(self.clients), kind, link, (cols, rows))
        self.clients.append(c)
        try:
            c.connect(timeout=4.0)
        except (Timeout, Closed, OSError, RexError) as e:
            self.note(f'connect {c.label()}: {e}')

    def do_type(self, ci, n):
        c = self.client(ci)
        if not c:
            return
        bids = list(c.streams) or [self.b0]
        bid = bids[n % len(bids)]
        self.write(c.ctl, bid, [c.tag() for _ in range(n)])

    def do_paste(self, ci, n, pipelined):
        """n tags as block.event pastes: one paste, or n pipelined pastes on
        one connection, which Rex runs in order."""
        c = self.client(ci)
        if not c:
            return
        bid = (list(c.streams) or [self.b0])[0]
        tags = [c.tag() for _ in range(n)]
        for t in tags:
            self.sent[t] = bid
        if not pipelined:
            text = ''.join(f't{t}\n' for t in tags)
            ev = {'session_id': self.sid, 'block_id': bid, 'event': {'type': 'paste', 'payload': {'text': text}}}
            try:
                c.ctl.request('block.event', ev, 3.0)
                for t in tags:
                    self.acked[t] = bid
            except (Timeout, Closed, RexError) as e:
                self.note(f'paste: {e}')
            self.ordered.append(tags)
            return
        rids = []
        for t in tags:
            ev = {'session_id': self.sid, 'block_id': bid,
                  'event': {'type': 'paste', 'payload': {'text': f't{t}\n'}}}
            try:
                rids.append((t, c.ctl.send('block.event', ev)))
            except Closed:
                break
        self.ordered.append([t for t, _ in rids])
        for t, r in rids:
            try:
                c.ctl.wait(r, 4.0)
                self.acked[t] = bid
            except (Timeout, Closed, RexError):
                pass

    def do_flood(self, ci, kb):
        c = self.client(ci)
        if not c:
            return
        bid = (list(c.streams) or [self.b0])[-1]
        t = 'F' + c.tag()
        self.sent[t] = bid
        c.ctl.block('com.superlogical.terminal.write', self.sid, bid, {'data': f'f{t} {kb * 1024}\n'}, 3.0)
        self.acked[t] = bid
        if bid == self.b0:
            self.b0_floods.append(t)   # only once it surely runs

    def do_probe_flood(self, kb):
        """kb kilobytes of output in block 0, typed on the clean path."""
        self.pseq += 1
        t = f'Fp.{self.pseq}'
        self.sent[t] = self.b0
        self.probe.block('com.superlogical.terminal.write', self.sid, self.b0, {'data': f'f{t} {kb * 1024}\n'}, 3.0)
        self.acked[t] = self.b0
        self.b0_floods.append(t)

    def do_resume(self, ci):
        """A dropped client comes back and RESUMEs each stream at its exact
        byte count; a refusal breaks the invariant (strict, unlike reconnect)."""
        c = self.client(ci, alive=False)
        if not c:
            return
        if c.alive():
            c.drop_all()
        c.connect(timeout=4.0, streams=False)
        for b, old in list(c.streams.items()):
            try:
                old.drop()
                old.t.join(2.0)
                s = Stream(c.path, resume=(old.token, old.count), timeout=4.0, feed=old.feed)
            except RexError as e:
                raise InvariantBroken(f'{c.label()}: RESUME of {b[-6:]} at byte {old.count} refused: {e}')
            s.resumes = getattr(old, 'resumes', 0) + 1
            c.streams[b] = s
            self.conns.append(s)

    def do_image(self, ci, kb):
        c = self.client(ci)
        if not c:
            return
        bid = (list(c.streams) or [self.b0])[-1]
        t = 'G' + c.tag()
        self.sent[t] = bid
        c.ctl.block('com.superlogical.terminal.write', self.sid, bid, {'data': f'g{t} {kb * 1024}\n'}, 3.0)
        self.acked[t] = bid
        if bid == self.b0:
            self.b0_floods.append(t)

    def do_resize(self, ci, cols, rows):
        """The client's window changes size: it asks for that size for each
        pane it shows."""
        c = self.client(ci)
        if not c:
            return
        c.size = (cols, rows)
        for b in list(c.streams):
            c.ctl.block('com.superlogical.terminal.resize', self.sid, b, {'columns': cols, 'rows': rows}, 3.0)

    def do_new_tab(self, ci):
        c = self.client(ci)
        if not c or len(self.blocks) > 12:
            return
        b = self.new_window(c.ctl)
        self._wait_ready(b[0])
        if c.kind != 'cli':
            c.claim(3.0)

    def do_split(self, ci, vertical):
        c = self.client(ci)
        if not c or len(self.blocks) > 12:
            return
        shown = c.shown()
        if not shown:
            return
        b = self.new_split(c.ctl, shown[-1], 'vertical' if vertical else 'horizontal')
        if b:
            self._wait_ready(b[0])
        if c.kind != 'cli':
            c.claim(3.0)

    def do_close_pane(self, ci, k):
        c = self.client(ci)
        if not c:
            return
        bids = [b for b in self.all_blocks() if b != self.b0]
        if not bids:
            return
        c.ctl.request('block.close', {'session_id': self.sid, 'block_id': bids[k % len(bids)]}, 3.0)

    def do_focus_tab(self, ci, k):
        c = self.client(ci)
        if not c:
            return
        wins = self.view(c.ctl).get('windows') or []
        if wins:
            c.ctl.request('session.focus_window', {'session_id': self.sid,
                                                   'window_id': wins[k % len(wins)]['window_id']}, 3.0)
            if c.kind != 'cli':
                c.claim(3.0)

    def do_swap(self, ci, k):
        c = self.client(ci)
        bids = self.all_blocks()
        if not c or len(bids) < 2:
            return
        a, b = bids[k % len(bids)], bids[(k + 1) % len(bids)]
        c.ctl.request('session.swap_blocks', {'session_id': self.sid, 'block_id': a, 'other_block_id': b}, 3.0)

    def do_stall(self, ci):
        """The client stops reading its connections: a slow or frozen reader."""
        c = self.client(ci)
        if c:
            c.set_stalled(True)

    def do_unstall_all(self):
        for c in self.clients:
            c.set_stalled(False)

    def do_detach(self, ci):
        """The client closes cleanly and is gone."""
        c = self.client(ci)
        if not c:
            return
        for s in c.streams.values():
            s.close()
        c.ctl.close()
        c.gone = True

    def do_drop(self, ci):
        """The client vanishes without a close frame (sleep, lost network)."""
        c = self.client(ci)
        if not c:
            return
        c.drop_all()
        c.dropped_at = time.monotonic()

    def do_reconnect(self, ci, flood_kb):
        """Drop mid-stream and come back with the reconnect token, resuming
        every stream at its exact byte count. With flood_kb, a big output is
        on its way when the connection drops."""
        c = self.client(ci, alive=False)
        if not c:
            return
        if flood_kb and c.alive():
            try:
                self.do_flood(ci, flood_kb)
            except (Timeout, Closed, RexError):
                pass
            time.sleep(0.05)
        c.drop_all()
        c.dropped_at = time.monotonic()
        time.sleep(0.05)
        c.set_stalled(False)
        c.connect(timeout=4.0)
        if c.kind == 'cli':
            return
        for b in list(c.streams):
            if c.streams[b].closed:
                c.open_stream(b, 4.0)

    def do_cli(self, what):
        """The rex CLI over the remote link: it must answer or give up within
        its --timeout, never hang."""
        args = {'status': ['api', 'call', 'server.status'],
                'ls': ['ls'],
                'capture': ['capture', '-s', 'netem']}[what]
        t0 = time.monotonic()
        try:
            self.rex.cli('--timeout', '2s', *args, path=self.link_path['wan'], timeout=15)
        except Exception as e:
            raise InvariantBroken(f'rex {" ".join(args)} over the remote link hung past 15 s with --timeout 2s ({e})')
        self.cli_worst = max(self.cli_worst, time.monotonic() - t0)

    # -- broken peers -----------------------------------------------------------
    def do_malformed(self, kind, n):
        p = self.link_path['wan']
        rng = random.Random(n)
        if kind == 'hold_upgrade':
            # Half an HTTP request, held open: a slowloris.
            for _ in range(min(n, 400)):
                try:
                    s = wsmod.open_unix(p, 2)
                    s.sendall(b'GET /api/control HTTP/1.1\r\nHost: x\r\n')
                    self.raw.append(s)
                except OSError:
                    break
            return
        if kind == 'hold_nohello':
            for _ in range(min(n, 400)):
                try:
                    self.raw.append(wsmod.WS(p, '/api/control', 'rex.control.v1', timeout=2, read=False))
                except (OSError, Closed):
                    break
            return
        if kind == 'http_garbage':
            s = wsmod.open_unix(p, 2)
            s.sendall(bytes(rng.getrandbits(8) for _ in range(rng.randint(1, 2048))))
            self.raw.append(s)
            return
        if kind in ('bad_ticket', 'bad_resume'):
            w = wsmod.WS(p, '/api/data', 'rex.data.terminal.v1', timeout=2)
            if kind == 'bad_ticket':
                w.send_binary(b'\x01' + rng.randbytes(16))
            else:
                w.send_binary(b'\x02' + rng.randbytes(16) + struct.pack('<Q', n))
            w.recv(1.0)
            self.raw.append(w)
            return
        if kind == 'wrong_subprotocol':
            try:
                self.raw.append(wsmod.WS(p, '/api/control', 'rex.data.terminal.v1', timeout=2))
            except Closed:
                pass
            return
        # The rest speak hello first, then break the protocol.
        w = wsmod.WS(p, '/api/control', 'rex.control.v1', timeout=3)
        self.raw.append(w)
        w.send_text(json.dumps({'type': 'hello', 'api_revision': 24}))
        w.recv(3.0)
        if kind == 'binary':
            w.send_binary(rng.randbytes(16))
        elif kind == 'bad_utf8':
            w.send(1, b'{"type":"request","id":"1","method":"\xff\xfe"}')
        elif kind == 'huge_len':
            w.send_raw(struct.pack('!BBQ', 0x81, 0xff, 1 << 40) + os.urandom(4) + b'x' * (n % 4096))
        elif kind == 'oversize':
            w.send_text('{"type":"request","id":"1","method":"server.status","payload":{"x":"' + 'a' * (1 << 21) + '"}}')
        elif kind == 'frag_forever':
            w.send_raw(wsmod.frame(1, b'{"type":', fin=False))
            for _ in range(min(n, 2000)):
                w.send_raw(wsmod.frame(0, b' ' * 512, fin=False))
        elif kind == 'deep_json':
            d = 1000 + n * 50
            w.send_text('{"type":"request","id":"1","method":"server.status","payload":' + '[' * d + ']' * d + '}')
        elif kind == 'dup_id':
            for _ in range(3):
                w.send_text(json.dumps({'type': 'request', 'id': '7', 'method': 'session.view',
                                        'payload': {'session_id': self.sid}}))
        elif kind == 'ping_flood':
            w.paused.set()
            for _ in range(min(n, 5000)):
                w.send_raw(wsmod.frame(9, b'p' * 125))
        elif kind == 'truncated_frame':
            w.send_raw(wsmod.frame(1, json.dumps({'type': 'request', 'id': '1', 'method': 'server.status',
                                                  'payload': {}}).encode())[:rng.randint(1, 20)])
            w.drop()
        elif kind == 'unmasked':
            w.send_raw(wsmod.frame(1, b'{"type":"request","id":"1","method":"server.status"}', mask=False))
        elif kind == 'rsv_bits':
            w.send_raw(wsmod.frame(1, b'{}', rsv=7))
        elif kind == 'event_hog':
            # Attaches with every event and never reads.
            w.send_text(json.dumps({'type': 'request', 'id': '1', 'method': 'session.attach_all',
                                    'payload': {'event_scope': 'all'}}))
            w.send_text(json.dumps({'type': 'request', 'id': '2', 'method': 'session.attach',
                                    'payload': {'session_id': self.sid}}))
            time.sleep(0.1)
            w.paused.set()
        elif kind == 'stream_hog':
            # Opens a data stream to block 0 and never reads it.
            w.send_text(json.dumps({'type': 'request', 'id': '1', 'method': 'session.attach',
                                    'payload': {'session_id': self.sid}}))
            w.send_text(json.dumps({'type': 'request', 'id': '2', 'method': 'data.connect',
                                    'payload': {'session_id': self.sid, 'block_id': self.b0, 'data_ref_id': 'terminal',
                                                'subprotocol': 'rex.data.terminal.v1'}}))
            end = time.monotonic() + 3
            ticket = None
            while time.monotonic() < end and not ticket:
                m = w.recv(0.5)
                if m and m[0] == 1:
                    d = json.loads(m[1])
                    if d.get('id') == '2':
                        ticket = (d.get('payload') or {}).get('ticket')
            if ticket:
                s = Stream(p, ticket=ticket, timeout=3)
                s.ws.paused.set()
                self.raw.append(s)
        else:
            raise ValueError(kind)

    # -- the end: heal, reconnect, converge -------------------------------------------
    def heal_and_check(self):
        self.lan.heal()
        self.wan.heal()
        for c in self.clients:
            c.set_stalled(False)
        for r in self.raw:
            try:
                r.close() if hasattr(r, 'close') else os.close(r)
            except OSError:
                pass
        self.raw = []
        time.sleep(0.3)
        self.probe_once('healing')
        problems = []
        # Reconnect works: every client that is not gone for good comes back
        # (resuming when it dropped less than a minute ago).
        for c in self.clients:
            if c.gone:
                continue
            try:
                if c.ctl is None or c.ctl.closed:
                    was = c.token
                    c.connect(timeout=5.0)
                    if was and c.dropped_at and time.monotonic() - c.dropped_at < 50 and not c.ctl.resumed:
                        problems.append(f'{c.label()} reconnected with its token {time.monotonic() - c.dropped_at:.0f}s '
                                        f'after dropping but was not resumed')
                elif c.kind != 'cli':
                    c.claim(5.0)
                for b in list(c.streams):
                    if c.streams[b].closed and b in self.all_blocks():
                        c.open_stream(b, 5.0)
            except (Timeout, Closed, OSError, RexError) as e:
                problems.append(f'after healing, {c.label()} could not reconnect: {e}')
        # A last tag from every live client into every pane it shows, then wait.
        finals = {}
        for c in self.clients:
            if not c.alive():
                continue
            for b in list(c.streams):
                if b not in self.blocks:
                    continue
                t = c.tag()
                self.write(c.ctl, b, [t], timeout=5.0)
                finals[t] = b
        live_blocks = set(self.all_blocks())
        end = time.monotonic() + CONVERGE_S
        while time.monotonic() < end and not self._caught_up(finals, live_blocks):
            time.sleep(0.05)
        time.sleep(0.5)
        problems += self.check_input()
        problems += self.check_streams(live_blocks)
        problems += self.check_sizes()
        if problems:
            raise InvariantBroken('; '.join(problems[:6]) + (f' (+{len(problems) - 6} more)' if len(problems) > 6 else ''))
        # Everyone leaves; the server lets go of what they held.
        problems += self.check_release()
        if problems:
            raise InvariantBroken('; '.join(problems))

    def _caught_up(self, finals, live_blocks):
        printed = {b: self._printed(b) for b in live_blocks}
        if any(t not in printed[b] for t, b in finals.items() if b in live_blocks):
            return False
        for c in self.clients:
            if not c.alive():
                continue
            for b, s in c.streams.items():
                if b in live_blocks and printed[b] and (s.tags() or [None])[-1] != printed[b][-1]:
                    return False
        return True

    def _lines(self, bid):
        try:
            return open(self.blocks[bid]).read().splitlines()
        except (FileNotFoundError, KeyError):
            return []

    def _printed(self, bid):
        """The tags the pane program printed, in order."""
        out = []
        for l in self._lines(bid):
            if l[:1] == 't':
                out.append(l[1:])
            elif l[:1] in 'fg' and ' ' in l:
                out.append(l[1:].split(' ', 1)[0])
        return out

    def check_input(self):
        problems = []
        seen = {}
        for b in self.blocks:
            for t in self._printed(b):
                seen[t] = seen.get(t, 0) + 1
                if self.sent.get(t, b) != b:
                    problems.append(f'input {t} meant for {self.sent[t][-6:]} reached {b[-6:]}')
        dups = sorted(t for t, k in seen.items() if k > 1)
        if dups:
            problems.append(f'input arrived twice: {dups[:8]}')
        alive = set(self.all_blocks())
        lost = sorted(t for t, b in self.acked.items() if t not in seen and b in alive)
        if lost:
            problems.append(f'acknowledged input never arrived: {lost[:8]} (of {len(lost)})')
        for tags in self.ordered:
            b = self.sent.get(tags[0]) if tags else None
            got = [t for t in self._printed(b) if t in set(tags)] if b else []
            if got != [t for t in tags if t in set(got)]:
                problems.append(f'ordered input arrived out of order: sent {tags[:6]}, got {got[:6]}')
        return problems

    def check_streams(self, live_blocks):
        """Each client's stream of a pane shows exactly what the program
        printed from where its snapshot ended: no gap, no repeat, and it has
        caught up."""
        problems = []
        for c in [x for x in self.clients if x.alive()]:
            for b, s in c.streams.items():
                if b not in live_blocks:
                    continue
                printed = self._printed(b)
                got = s.tags()
                if not got:
                    if printed and s.count:
                        problems.append(f'{c.label()}: stream of {b[-6:]} shows none of {len(printed)} tags '
                                        f'({s.count} bytes, {len(s.messages())} Rex messages)')
                    continue
                try:
                    i = printed.index(got[0])
                except ValueError:
                    problems.append(f'{c.label()}: stream of {b[-6:]} shows a tag the program never printed: {got[0]}')
                    continue
                want = printed[i:]
                if got != want:
                    k = next((j for j, (x, y) in enumerate(zip(got, want)) if x != y), min(len(got), len(want)))
                    problems.append(f'{c.label()}: stream of {b[-6:]} diverges at tag {k} '
                                    f'(after {s.resumes} resumes): got {got[k:k + 4]}, program printed {want[k:k + 4]}; '
                                    f'{len(got)} vs {len(want)} tags')
        return problems

    def check_sizes(self):
        """T248: a pane a connected laptop shows has the laptop's size, and
        its stream says so, whatever phones did."""
        problems = []
        laptops = [c for c in self.clients if c.kind == 'laptop' and c.alive()]
        if not laptops:
            return problems
        lap = laptops[-1]
        try:
            lap.claim(5.0)
        except (Timeout, Closed, RexError) as e:
            return [f'the laptop could not claim its panes after healing: {e}']
        time.sleep(0.3)
        for b in lap.shown():
            z = self.probe.block('com.superlogical.terminal.size', self.sid, b)
            if (z['columns'], z['rows']) != lap.size or z.get('owner') != lap.ctl.client_id:
                problems.append(f'pane {b[-6:]} is {z["columns"]}x{z["rows"]} owned by '
                                f'{(z.get("owner") or "nobody")[-6:]}, not the laptop\'s {lap.size[0]}x{lap.size[1]}')
            s = lap.streams.get(b)
            if s and s.last_size() and s.last_size() != lap.size:
                problems.append(f'the laptop\'s stream of {b[-6:]} last said {s.last_size()}, not {lap.size}')
        return problems

    def check_release(self):
        problems = []
        for c in self.clients:
            if c.alive():
                for s in c.streams.values():
                    s.close()
                c.ctl.close()
                c.gone = True
        for b in self.all_blocks():
            if b != self.b0:
                try:
                    self.probe.request('block.close', {'session_id': self.sid, 'block_id': b})
                except RexError:
                    pass
        end = time.monotonic() + 5
        while time.monotonic() < end:
            cl = self.probe.request('client.list', {}).get('clients') or []
            conn = [x for x in cl if x.get('connection_state') == 'connected' and x.get('client_id') != self.probe.client_id]
            if not conn and self.rex.fds() <= self.base_fds + FD_SLACK:
                break
            time.sleep(0.2)
        if conn:
            problems.append(f'{len(conn)} clients still connected after every client closed: '
                            f'{[(x.get("info") or {}).get("label") for x in conn][:6]}')
        fds = self.rex.fds()
        if fds > self.base_fds + FD_SLACK:
            problems.append(f'fd leak: {self.base_fds} -> {fds} ({self.rex.fd_kinds()})')
        rss = self.rex.rss_kb()
        if rss - self.base_rss > RSS_SLACK_KB:
            problems.append(f'memory grew {(rss - self.base_rss) // 1024} MB')
        self.check_alive('everyone leaving')
        return problems

    def laps(self, profile, actions, n=6):
        """Play the same actions n times, everyone leaving cleanly and the
        extra panes closing in between. A leak shows as fds, threads or RSS
        that keep growing after the first laps."""
        fds, thr, rss = [], [], []
        for lap in range(n):
            self.run(profile, actions)
            self.lan.heal()
            self.wan.heal()
            for r in self.raw:
                try:
                    r.close() if hasattr(r, 'close') else os.close(r)
                except OSError:
                    pass
            self.raw = []
            for c in self.clients:
                c.set_stalled(False)
                if c.alive():
                    for s in c.streams.values():
                        s.close()
                    c.ctl.close()
                c.gone = True
            for b in self.all_blocks():
                if b != self.b0:
                    try:
                        self.probe.request('block.close', {'session_id': self.sid, 'block_id': b})
                    except RexError:
                        pass
            time.sleep(1.5)
            fds.append(self.rex.fds())
            thr.append(self.rex.threads())
            rss.append(self.rex.rss_kb() // 1024)
            self.probe_once(f'lap {lap}')
        self.lap_stats = (fds, thr, rss)
        if fds[-1] > fds[1] + 2 and fds[-2] > fds[1]:
            raise InvariantBroken(f'fds keep growing over laps: {fds} ({self.rex.fd_kinds()})')
        if thr[-1] > thr[1] + 4 and thr[-2] > thr[1] + 2:
            raise InvariantBroken(f'threads keep growing over laps: {thr}')
        if rss[-1] - rss[1] > 48:
            raise InvariantBroken(f'RSS keeps growing over laps: {rss} MB')

    def close(self):
        for x in self.conns + self.raw:
            try:
                x.drop() if hasattr(x, 'drop') else x.close()
            except Exception:
                pass
        for s in (self.lan, self.wan):
            try:
                s.close()
            except Exception:
                pass
        self.rex.stop()
