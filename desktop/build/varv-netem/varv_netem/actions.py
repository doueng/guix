"""Actions on a throwaway varv, the invariants checked after the network
heals, and the case format repro.py replays."""
import json
import os
import random
import shutil
import socket
import tempfile
import threading
import time
from dataclasses import asdict

from varv_netem import edn
from varv_netem.links import CLEAN, Profile, TcpLink
from varv_netem.world import (CALL_TIMEOUT, SETTLE_S, CallError, Controller, FakeSession, FakeView,
                             SseClient, call, normalize, web_request)

WEB_PORT = 18766
KEEP = os.environ.get('VARV_NETEM_KEEP') == '1'


class World:
    def __init__(self, seed=0, turn_ms=50):
        self.seed = seed
        self.rng = random.Random(seed)
        self.root = tempfile.mkdtemp(prefix='varv-netem-')
        self.conversations = os.path.join(self.root, 'data', 'varv', 'conversations')
        self.turn_ms = turn_ms
        self.log = []
        self.findings = []           # (kind, detail): what the checks found
        self.ctl = Controller(self.root, WEB_PORT).start()
        self.ctl_link = TcpLink(lambda: self.ctl.ctl_port, seed=seed, name='ctl')
        self.web = TcpLink(lambda: WEB_PORT, seed=seed + 1, name='web')
        self.token = self.ctl.owner_token()
        self.sessions = {}
        self.clients = []
        self.stalls = []
        self.views = []
        self.k = 0
        self.ops = []                # every mutating op: {op, tag, retry, attempts, ok, result}
        self.thread_ids = []
        self.worker_of = {}          # thread -> worker id (latest)
        self.jobs = 0
        self.stop_flag = False
        threading.Thread(target=self._watch_sessions, daemon=True).start()
        r = call(self.ctl.ctl_port, self.token, 'register-router!', {':conversation': 'router'}, 'reg-router')
        assert ':ok' in r, r
        self._announce('router')
        self.baseline = self._resources()

    # -- plumbing ---------------------------------------------------------
    def _watch_sessions(self):
        while not self.stop_flag:
            try:
                for d in os.listdir(self.conversations):
                    if d not in self.sessions and (d == 'router' or d.startswith('super-W')):
                        self.sessions[d] = FakeSession(self.conversations, d, self.turn_ms)
            except OSError:
                pass
            time.sleep(0.05)

    def _announce(self, conversation):
        """agent.json for CONVERSATION naming this process, as a live session
        writes it, so the website lists it and takes the phone's messages."""
        d = os.path.join(self.conversations, conversation)
        os.makedirs(d, exist_ok=True)
        s = open('/proc/self/stat').read()
        start = s[s.rindex(')') + 2:].split()[19]
        tmp = os.path.join(d, '.agent.tmp')
        json.dump({'pid': os.getpid(), 'start': start, 'project': self.root, 'busy': False}, open(tmp, 'w'))
        os.rename(tmp, os.path.join(d, 'agent.json'))

    def _tag(self, kind):
        self.k += 1
        return f'{kind}-{self.k:03d}'

    def _token_of(self, worker):
        try:
            for line in open(os.path.join(self.root, 'opened.ednl')):
                m = edn.loads(line)
                if m.get(':conversation') == 'super-' + worker:
                    tok = m.get(':token')
            return tok
        except (OSError, UnboundLocalError):
            return None

    def _new_id(self):
        return 'c-%d-%04x' % (int(time.time() * 1000), self.rng.randrange(0x10000))

    def _call(self, op, tag, command, args, retry='none', token=None):
        """A mutating command as a CLI or Worker sends it, retried as RETRY
        says when the call fails: none, same (the same command id) or new (a
        fresh call!, which is what a Router or Worker does when varv super
        fails, since call! names every call anew)."""
        rec = {'op': op, 'tag': tag, 'retry': retry, 'attempts': [], 'ok': False, 'result': None}
        self.ops.append(rec)
        cid = self._new_id()
        for i in range(3 if retry != 'none' else 1):
            if i and retry == 'new':
                cid = self._new_id()
            try:
                r = call(self.ctl_link.port, token or self.token, command, args, cid)
            except CallError as e:
                rec['attempts'].append(e.kind)
                time.sleep(0.3)
                continue
            rec['attempts'].append('ok' if ':ok' in r else 'error:' + str(r.get(':error')))
            if ':ok' in r:
                rec['ok'], rec['result'] = True, r[':ok']
            else:
                rec['result'] = r
            return r
        return None

    def _thread(self, i):
        return self.thread_ids[i % len(self.thread_ids)] if self.thread_ids else 'T1'

    def _resources(self):
        try:
            s = self.ctl.inspect()
        except OSError:
            s = {}
        return {'fds': self.ctl.fds(), 'rss_kb': self.ctl.rss_kb(), 'jvm_threads': s.get(':jvm-threads'),
                'in_flight': s.get(':in-flight'), 'streams': s.get(':streams')}

    # -- actions ----------------------------------------------------------
    def act(self, a):
        self.log.append(list(a) if not isinstance(a[-1], Profile) else list(a[:-1]) + [asdict(a[-1])])
        getattr(self, 'do_' + a[0])(*a[1:])
        if not self.ctl.alive() and not self.ctl.expected_exit:
            raise AssertionError(f'controller exited during {a[0]}: {self.ctl.tail()}')

    def do_thread(self, retry):
        tag = self._tag('title')
        r = self._call('thread', tag, 'thread!', {':title': tag}, retry)
        if r and ':ok' in r:
            self.thread_ids.append(r[':ok'])

    def do_start(self, i, retry):
        if not self.thread_ids:
            return self.do_thread('none')
        t, tag = self._thread(i), self._tag('brief')
        r = self._call('start', tag, 'start-worker!', {':thread': t, ':workflow': ':investigation', ':brief': tag,
                                                       ':repo': self.root}, retry)
        if r and isinstance(r.get(':ok'), dict):
            self.worker_of[t] = r[':ok'].get(':id')

    def do_steer(self, i, retry):
        t, tag = self._thread(i), self._tag('steer')
        self._call('steer', tag, 'steer!', {':thread': t, ':text': tag}, retry)

    def do_cancel(self, i):
        self._call('cancel', None, 'cancel!', {':thread': self._thread(i), ':reason': 'netem'}, 'same')

    def _worker_call(self, i, op, command, args, tag=None):
        w = self.worker_of.get(self._thread(i))
        tok = w and self._token_of(w)
        if tok:
            self._call(op, tag, command, args, 'same', token=tok)

    def do_ask(self, i, stopped):
        tag = self._tag('ask')
        self._worker_call(i, 'ask', 'ask!', {':kind': ':question', ':text': tag + '?', ':stopped': stopped,
                                             ':options': [{':id': 'y', ':label': 'Yes'}], ':recommended': 'y'}, tag)

    def do_note(self, i):
        self._worker_call(i, 'note', 'note!', {':text': self._tag('note')})

    def do_finish(self, i, state):
        self._worker_call(i, 'finish', 'finish-worker!', {':state-after': ':' + state, ':reason': 'netem'})

    def do_job(self, i, exit_code, delay_ms):
        w = self.worker_of.get(self._thread(i))
        if not w:
            return
        self.jobs += 1
        d = os.path.join(self.conversations, 'super-' + w, 'jobs')
        os.makedirs(d, exist_ok=True)
        base = os.path.join(d, f'job{self.jobs}')
        open(base + '.cmd', 'w').write('true\n')
        open(base + '.log', 'w').write('')

        def done():
            tmp = base + '.exit.tmp'
            open(tmp, 'w').write(f'{exit_code}\n')
            os.rename(tmp, base + '.exit')
        threading.Timer(delay_ms / 1000.0, done).start()

    def do_session(self, i, mode):
        w = self.worker_of.get(self._thread(i))
        s = self.sessions.get('super-' + w) if w else None
        if s:
            s.mode = mode

    def do_say(self, retry):
        """The phone's Inbox composer: a POST with an id the page makes once
        per tap. retry same is a resend of that body; new is the person
        tapping Send again after an error, which makes a new id."""
        tag = self._tag('say')
        rec = {'op': 'say', 'tag': tag, 'retry': retry, 'attempts': [], 'ok': False, 'result': None}
        self.ops.append(rec)
        sid = 's-' + self._new_id()
        for i in range(3 if retry != 'none' else 1):
            if i and retry == 'new':
                sid = 's-' + self._new_id()
            try:
                st, body = web_request(self.web.port, 'POST', '/api/super/say', {'id': sid, 'text': tag})
            except CallError as e:
                rec['attempts'].append(e.kind)
                time.sleep(0.3)
                continue
            rec['attempts'].append(st)
            if st == 202:
                rec['ok'] = True
                return
            if st != 503:
                return
            time.sleep(0.3)

    def do_post(self, retry):
        """The phone's composer on a session's tab (the Router's here): a POST
        with no id, sent again when the person taps Send after an error."""
        tag = self._tag('post')
        rec = {'op': 'post', 'tag': tag, 'retry': retry, 'attempts': [], 'ok': False, 'result': None}
        self.ops.append(rec)
        for i in range(3 if retry != 'none' else 1):
            try:
                st, body = web_request(self.web.port, 'POST', '/api/agents/router/messages', {'text': tag, 'images': []})
            except CallError as e:
                rec['attempts'].append(e.kind)
                time.sleep(0.3)
                continue
            rec['attempts'].append(st)
            rec['ok'] = st == 202
            return

    def do_reply(self, i, retry):
        t, tag = self._thread(i), self._tag('reply')
        try:
            st, th = web_request(self.web.port, 'GET', f'/api/super/threads/{t}')
        except CallError:
            return
        if st != 200:
            return
        asks = [a for a in th.get('asks') or [] if a.get('state') == 'open']
        if not asks:
            return
        rec = {'op': 'reply', 'tag': tag, 'retry': retry, 'attempts': [], 'ok': False, 'result': None}
        self.ops.append(rec)
        rid = 'p-' + self._new_id()
        for n in range(3 if retry != 'none' else 1):
            if n and retry == 'new':
                rid = 'p-' + self._new_id()
            try:
                st, body = web_request(self.web.port, 'POST', f'/api/super/threads/{t}/reply',
                                       {'id': rid, 'asks-version': th.get('asks-version'),
                                        'picks': {asks[0]['id']: 'y'}, 'note': tag})
            except CallError as e:
                rec['attempts'].append(e.kind)
                time.sleep(0.3)
                continue
            rec['attempts'].append(st)
            rec['ok'] = st == 202
            return

    def do_sse_open(self):
        self.clients.append(SseClient(self, f'c{len(self.clients)}'))

    def do_sse_drop(self, ci):
        if self.clients:
            self.clients[ci % len(self.clients)].drop()

    def do_sse_vanish(self, ci):
        if self.clients:
            c = self.clients[ci % len(self.clients)]
            if c.sock and self.web.vanish(c.sock):
                c.close()
                self.clients.remove(c)
                self.vanished = getattr(self, 'vanished', 0) + 1

    def do_sse_pause(self, ci, paused):
        if self.clients:
            self.clients[ci % len(self.clients)].paused = paused

    def do_burst(self, n):
        """N quick commits, as a busy afternoon of notes and milestones makes."""
        for k in range(n):
            self._call('burst', None, 'read!', {':threads': [self._thread(k)], ':read': k % 2 == 0}, 'same')

    def do_view_open(self):
        self.views.append(FakeView(self.ctl.dir))

    def do_view_busy(self, vi, busy):
        if self.views:
            self.views[vi % len(self.views)].busy = busy

    def do_stall(self, nbytes):
        """A client that connects to the controller and sends part of a line."""
        try:
            s = socket.create_connection(('127.0.0.1', self.ctl_link.port), timeout=2)
            s.sendall(b'{:command :threads :token "'[:nbytes])
            self.stalls.append(s)
        except OSError:
            pass

    def do_restart(self, crash):
        self.ctl.stop(crash=crash)
        self.ctl.start()

    def do_crash_mid(self, op, after_ms):
        """Kill -9 the controller AFTER_MS into OP, then start it again."""
        t = threading.Thread(target=lambda: self.act(op), daemon=True)
        t.start()
        time.sleep(after_ms / 1000.0)
        self.ctl.stop(crash=True)
        t.join(CALL_TIMEOUT * 4)
        self.ctl.start()

    def _link(self, which):
        return {'ctl': [self.ctl_link], 'web': [self.web], 'both': [self.ctl_link, self.web]}[which]

    def do_profile(self, which, p):
        for l in self._link(which):
            l.set_profile(p)

    def do_partition(self, which, ms):
        for l in self._link(which):
            l.partition(ms)

    def do_flaky(self, which, pct):
        """Lose PCT% of replies: the client is reset after its request went through."""
        for l in self._link(which):
            l.cut_reply_pct = pct

    def do_reset(self, which):
        for l in self._link(which):
            l.reset_all()

    def do_sleep(self, ms):
        time.sleep(ms / 1000.0)

    def run(self, actions):
        for a in actions:
            self.act(a)

    # -- heal and check ---------------------------------------------------
    def heal(self):
        for l in (self.ctl_link, self.web):
            l.heal()
        for s in self.stalls:
            s.close()
        self.stalls = []
        for c in self.clients:
            c.paused = False
        for v in self.views:
            v.busy = False
        for s in self.sessions.values():
            s.mode = 'ok'
        if not self.ctl.alive():
            if not self.ctl.expected_exit:
                self.findings.append(('controller-exited', self.ctl.tail()))
            self.ctl.start()

    def settled(self, st):
        working = {w[':conversation'] for w in st[':workers'] if w.get(':state') in (':working', ':cancelling')}
        working.add('router')
        return all(o.get(':state') not in (':pending', ':sent') or o.get(':conversation') not in working
                   for o in st[':outbox'])

    def heal_and_check(self):
        self.heal()
        deadline = time.monotonic() + SETTLE_S
        st = self.ctl.inspect()
        while time.monotonic() < deadline and not self.settled(st):
            time.sleep(0.2)
            st = self.ctl.inspect()
        time.sleep(1.0)
        st = self.ctl.inspect()
        self.final = st
        self.check_state(st)
        self.check_mail(st)
        self.check_ops(st)
        self.check_responsive()
        self.check_views()
        self.check_clients()
        self.check_leaks()
        errs = self.ctl.errors()
        if errs:
            self.findings.append(('controller-logged-errors', errs[:8]))
        if self.findings:
            raise AssertionError('; '.join(f'{k}: {d}' for k, d in self.findings))

    def check_state(self, st):
        if st.get(':violations'):
            self.findings.append(('state-machine-violations', st[':violations']))

    def check_mail(self, st):
        working = {w[':conversation']: w for w in st[':workers'] if w.get(':conversation')}
        for o in st[':outbox']:
            conv, state = o.get(':conversation'), o.get(':state')
            w = working.get(conv)
            live = conv == 'router' or (w and w.get(':state') in (':working', ':cancelling'))
            if state in (':pending', ':sent') and live:
                self.findings.append(('outbox-never-acked', f"{o[':id']} {state} to {conv}"))
            s = self.sessions.get(conv)
            if state == ':done' and s and o.get(':message') not in s.seen:
                self.findings.append(('acked-but-not-delivered', f"{o[':id']} ({o.get(':message')}) to {conv}"))
        # Exactly once in effect: each tag the harness sent reaches its session in one message.
        for conv, s in list(self.sessions.items()):
            per_tag = {}
            for mid, text in s.taken:
                for tag in set(_tags(text)):
                    per_tag.setdefault(tag, set()).add(mid)
            for tag, mids in per_tag.items():
                if len(mids) > 1:
                    self.findings.append(('delivered-twice', f'{tag} to {conv} as {sorted(mids)}'))

    def check_ops(self, st):
        titles = {}
        for t in st[':threads']:
            titles.setdefault(t.get(':title'), []).append(t[':id'])
        rows = {}
        for o in st[':outbox']:
            for tag in _tags(o.get(':text') or ''):
                rows.setdefault(tag, []).append(o[':id'])
        for op in self.ops:
            tag = op['tag']
            if op['op'] == 'thread':
                ids = titles.get(tag, [])
                if len(ids) > 1:
                    self.findings.append(('duplicate-thread', f"{tag} as {ids} after {op['retry']} retries {op['attempts']}"))
                if op['ok'] and not ids:
                    self.findings.append(('lost-thread', tag))
            elif op['op'] == 'post':
                s = self.sessions.get('router')
                mids = {m for m, text in (s.taken if s else []) if tag in _tags(text)}
                if len(mids) > 1:
                    self.findings.append(('duplicate-post', f"{tag} as {sorted(mids)} after {op['retry']} retries {op['attempts']}"))
                if op['ok'] and not mids:
                    self.findings.append(('lost-post', f"{tag} {op['attempts']}"))
            elif op['op'] in ('steer', 'say', 'start') and tag:
                n = len(rows.get(tag, []))
                if n > 1:
                    self.findings.append(('duplicate-' + op['op'], f"{tag} as {rows[tag]} after {op['retry']} retries {op['attempts']}"))
                if op['ok'] and n == 0 and op['op'] != 'start':
                    self.findings.append(('lost-' + op['op'], f"{tag} {op['attempts']}"))

    def check_responsive(self):
        """Once healed, a command answers on a clean link within 2 s."""
        t0 = time.monotonic()
        try:
            call(self.ctl.ctl_port, self.token, 'thread!', {':title': 'probe'}, 'probe-after-heal', timeout=30)
            took = time.monotonic() - t0
            if took > 2:
                self.findings.append(('slow-command-after-heal', f'{took:.1f} s'))
        except CallError as e:
            self.findings.append(('no-answer-after-heal', e.kind))

    def check_views(self):
        for v in self.views:
            if not v.registered():
                self.findings.append(('view-forgotten', f'port {v.port}: the controller dropped a view that was only busy'))

    def check_clients(self):
        if not self.clients:
            return
        time.sleep(3.5)   # past the stream's retry and one fallback poll
        try:
            st, body = web_request(self.web.port, 'GET', '/api/super/threads')
        except CallError as e:
            self.findings.append(('web-down-after-heal', e.kind))
            return
        truth = normalize(body)
        for c in self.clients:
            if c.view != truth:
                self.findings.append(('client-diverged', f'{c.name} live={c.live} closed={c.closed_for_good} '
                                      f'opens={c.opens} view={c.view} truth={truth}'))

    def check_leaks(self):
        live_streams = sum(1 for c in self.clients if c.live)
        for c in self.clients:
            c.close()
        time.sleep(0.5)
        r = self._resources()
        self.end_resources = r
        if r['in_flight']:
            self.findings.append(('in-flight-after-heal', r))
        if r['streams'] and r['streams'] > 0:
            self.findings.append(('streams-after-clients-closed', f"{r['streams']} (had {live_streams} live)"))

    def close(self):
        self.stop_flag = True
        for c in self.clients:
            c.close()
        for v in self.views:
            v.close()
        for s in self.sessions.values():
            s.close()
        for l in (self.ctl_link, self.web):
            l.close()
        self.ctl.stop()
        if not KEEP:
            shutil.rmtree(self.root, ignore_errors=True)


def _tags(text):
    import re
    return re.findall(r'\b(?:steer|say|brief|reply|title|post)-\d{3}\b', text or '')


def dump_case(path, prop, seed, actions, error):
    def enc(a):
        return [asdict(x) if isinstance(x, Profile) else (enc(x) if isinstance(x, (list, tuple)) else x) for x in a]
    with open(path, 'w') as f:
        json.dump({'property': prop, 'seed': seed, 'actions': [enc(a) for a in actions], 'error': str(error)[:4000]}, f, indent=1)


def load_case(path):
    case = json.load(open(path))

    def dec(a):
        out = []
        for x in a:
            if isinstance(x, dict) and 'delay_ms' in x:
                out.append(Profile(**x))
            elif isinstance(x, list):
                out.append(tuple(dec(x)))
            else:
                out.append(x)
        return tuple(out)
    case['actions'] = [dec(a) for a in case['actions']]
    return case
