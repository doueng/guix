import os

import hegel
from hegel import generators as gs

from varv_netem.actions import World, dump_case
from varv_netem.links import Profile

OUT = os.environ.get('VARV_NETEM_OUT', '/tmp/varv-netem-out')
CASES = int(os.environ.get('VARV_NETEM_CASES', '20'))
os.makedirs(OUT, exist_ok=True)
SLOW = [hegel.HealthCheck.too_slow]

profiles = gs.builds(
    Profile,
    delay_ms=gs.sampled_from([0, 5, 40, 150, 400]),
    jitter_ms=gs.sampled_from([0, 0, 10, 80]),
    loss_pct=gs.sampled_from([0.0, 0.0, 1.0, 10.0, 30.0]),
    reorder_pct=gs.sampled_from([0.0, 25.0]),
    dup_pct=gs.sampled_from([0.0, 5.0]),
    corrupt_pct=gs.just(0.0),
    rate_kbit=gs.sampled_from([0, 0, 64, 512, 4000]),
    fragment=gs.booleans(),
)
link = gs.sampled_from(['ctl', 'web', 'both'])
ti = gs.integers(0, 3)
retry = gs.sampled_from(['none', 'same', 'new'])
safe = gs.sampled_from(['none', 'same'])

network = gs.one_of(
    gs.tuples(gs.just('profile'), link, profiles),
    gs.tuples(gs.just('partition'), link, gs.sampled_from([200, 1000, 3000, 8000])),
    gs.tuples(gs.just('reset'), link),
    gs.tuples(gs.just('flaky'), link, gs.sampled_from([10.0, 50.0])),
    gs.tuples(gs.just('sleep'), gs.sampled_from([50, 300, 1000])),
)
commands = gs.one_of(
    gs.tuples(gs.just('thread'), safe),
    gs.tuples(gs.just('start'), ti, safe),
    gs.tuples(gs.just('steer'), ti, safe),
    gs.tuples(gs.just('cancel'), ti),
    gs.tuples(gs.just('ask'), ti, gs.booleans()),
    gs.tuples(gs.just('reply'), ti, safe),
    gs.tuples(gs.just('say'), safe),
    gs.tuples(gs.just('post'), gs.just('none')),
    gs.tuples(gs.just('note'), ti),
    gs.tuples(gs.just('finish'), ti, gs.sampled_from(['done', 'failed'])),
)
workers = gs.one_of(
    gs.tuples(gs.just('job'), ti, gs.sampled_from([0, 1, 137]), gs.sampled_from([0, 50, 400, 2000])),
    gs.tuples(gs.just('session'), ti, gs.sampled_from(['ok', 'stalled', 'dead'])),
)
clients = gs.one_of(
    gs.tuples(gs.just('sse_open')),
    gs.tuples(gs.just('sse_drop'), gs.integers(0, 3)),
    gs.tuples(gs.just('sse_pause'), gs.integers(0, 3), gs.booleans()),
    gs.tuples(gs.just('stall'), gs.integers(0, 20)),
)
restarts = gs.one_of(
    gs.tuples(gs.just('restart'), gs.booleans()),
    gs.tuples(gs.just('crash_mid'), commands, gs.sampled_from([0, 5, 20, 100])),
)

PRELUDE = [('thread', 'none'), ('start', 0, 'none')]

def play(tc, name, actions_gen, max_actions, before_check=None, prelude=PRELUDE):
    actions = list(prelude) + tc.draw(gs.lists(actions_gen, max_size=max_actions), name='actions')
    seed = tc.draw(gs.integers(0, 1 << 16), name='seed')
    w = World(seed=seed)
    try:
        w.run(actions)
        for a in actions:
            tc.event(f'action:{a[0]}')
        if getattr(w, 'vanished', 0) > 0:
            tc.event('sse:vanished')
        if any(v.busy for v in w.views):
            tc.event('view:busy')
        if before_check:
            before_check(w)
        w.heal_and_check()
    except AssertionError as e:
        dump_case(os.path.join(OUT, name + '.json'), name, seed, actions, e)
        raise
    finally:
        tc.note(f'root {w.root}; vanished={getattr(w, "vanished", 0)}; ops {[(o["op"], o["tag"], o["attempts"]) for o in w.ops]}; '
                f'controller log tail:\n{w.ctl.tail(12)}')
        w.close()

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_smoke(tc):
    play(tc, 'smoke', gs.one_of(commands, network), 6)

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_mail_exactly_once(tc):
    play(tc, 'mail', gs.one_of(commands, workers, network), 12)

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_retries_never_duplicate(tc):
    play(tc, 'retries', gs.one_of(
        gs.tuples(gs.just('thread'), retry),
        gs.tuples(gs.just('start'), ti, retry),
        gs.tuples(gs.just('steer'), ti, retry),
        gs.tuples(gs.just('ask'), ti, gs.booleans()),
        gs.tuples(gs.just('reply'), ti, retry),
        gs.tuples(gs.just('say'), retry),
        gs.tuples(gs.just('post'), gs.sampled_from(['none', 'new'])),
        network), 10)

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_busy_views_never_block_commands(tc):
    def no_timeouts(w):
        for op in w.ops:
            if 'timeout' in op['attempts']:
                w.findings.append(('command-blocked', f"{op['op']} {op['attempts']} with views busy"))
    play(tc, 'views', gs.one_of(
        gs.tuples(gs.just('view_open')),
        gs.tuples(gs.just('view_busy'), gs.integers(0, 2), gs.booleans()),
        gs.tuples(gs.just('burst'), gs.sampled_from([5, 30, 60])),
        gs.tuples(gs.just('steer'), ti, gs.just('none')),
        gs.tuples(gs.just('note'), ti)), 8,
        before_check=no_timeouts,
        prelude=PRELUDE + [('view_open',), ('view_busy', 0, True)])

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_phone_messages_never_duplicate(tc):
    play(tc, 'phone-post', gs.one_of(gs.tuples(gs.just('post'), gs.sampled_from(['none', 'new'])), network), 8)

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_vanished_phones_release_streams(tc):
    def check_vanished(w):
        if w.vanished == 0:
            tc.event('sse:vanish_missed')
    play(tc, 'vanish', gs.one_of(
        gs.tuples(gs.just('sse_open')),
        gs.tuples(gs.just('sse_vanish'), gs.integers(0, 3)),
        gs.tuples(gs.just('note'), ti),
        gs.tuples(gs.just('sleep'), gs.sampled_from([1000, 30000]))), 6,
        before_check=check_vanished,
        prelude=PRELUDE + [('sse_open',), ('sleep', 300), ('sse_vanish', 0)])

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_retry_with_same_id_is_exactly_once(tc):
    same = gs.just('same')
    play(tc, 'same-id', gs.one_of(
        gs.tuples(gs.just('thread'), same),
        gs.tuples(gs.just('start'), ti, same),
        gs.tuples(gs.just('steer'), ti, same),
        gs.tuples(gs.just('ask'), ti, gs.booleans()),
        gs.tuples(gs.just('reply'), ti, same),
        gs.tuples(gs.just('say'), same),
        network), 10)

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_restarts_lose_nothing(tc):
    play(tc, 'restart', gs.one_of(commands, restarts, workers), 8)

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_clients_converge(tc):
    play(tc, 'clients', gs.one_of(commands, clients, network, gs.tuples(gs.just('restart'), gs.booleans())), 12)
