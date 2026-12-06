"""Hegel properties: a throwaway varv super under random commands, clients,
restarts and netem.

Each case boots a fresh controller (controller.bb) in a scratch dir inside
the harness's private user and network namespace, puts impaired links in
front of its command socket (ctl) and website (web), plays a drawn list of
actions, then heals the network and checks that

  * the controller never exited on its own and logged no errors,
  * the store's state breaks none of super.qnt's invariants
    (varv.super-property-test/violations),
  * every outbox row to a live session is acked (done) and was delivered,
  * every message reached its session once (exactly once in effect),
  * a command the client saw succeed is in the state (nothing lost), and a
    retried one is there once (no duplicate threads, steers or says),
  * every phone client's view equals the controller's,
  * nothing is left in flight and no stream outlives its client.

A failing case is shrunk by Hegel and written to $VARV_NETEM_OUT/<name>.json,
which repro.py replays.
"""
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
    corrupt_pct=gs.just(0.0),     # TCP's checksum drops it: the shaper's loss covers it
    rate_kbit=gs.sampled_from([0, 0, 64, 512, 4000]),
    fragment=gs.booleans(),
)
link = gs.sampled_from(['ctl', 'web', 'both'])
ti = gs.integers(0, 3)
retry = gs.sampled_from(['none', 'same', 'new'])
# What callers that resend under the same id do; 'new' (a fresh call!) is
# test_retries_never_duplicate's, which finds the duplicates it makes.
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
    gs.tuples(gs.just('crash_mid'), gs.one_of(
        gs.tuples(gs.just('thread'), safe),
        gs.tuples(gs.just('start'), ti, safe),
        gs.tuples(gs.just('steer'), ti, safe),
        gs.tuples(gs.just('say'), safe)), gs.sampled_from([0, 5, 20, 100])),
)

# Every case starts with a thread and a Worker, so commands have something to act on.
PRELUDE = [('thread', 'none'), ('start', 0, 'none')]


def play(tc, name, actions_gen, max_actions, before_check=None):
    actions = PRELUDE + tc.draw(gs.lists(actions_gen, max_size=max_actions), name='actions')
    seed = tc.draw(gs.integers(0, 1 << 16), name='seed')
    w = World(seed=seed)
    try:
        w.run(actions)
        if before_check:
            before_check(w)
        w.heal_and_check()
    except AssertionError as e:
        dump_case(os.path.join(OUT, name + '.json'), name, seed, actions, e)
        raise
    finally:
        tc.note(f'root {w.root}; ops {[(o["op"], o["tag"], o["attempts"]) for o in w.ops]}; '
                f'controller log tail:\n{w.ctl.tail(12)}')
        w.close()


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_smoke(tc):
    play(tc, 'smoke', gs.one_of(commands, network), 6)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_mail_exactly_once(tc):
    """Commands, Worker sessions that stall or die, jobs exiting at odd times."""
    play(tc, 'mail', gs.one_of(commands, workers, network), 12)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_retries_never_duplicate(tc):
    """Creating and steering under resets and partitions, retried as each
    caller does today."""
    play(tc, 'retries', gs.one_of(
        gs.tuples(gs.just('thread'), retry),
        gs.tuples(gs.just('steer'), ti, retry),
        gs.tuples(gs.just('say'), retry),
        gs.tuples(gs.just('post'), gs.sampled_from(['none', 'new'])),
        network), 10)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_busy_views_never_block_commands(tc):
    """Inbox views (Tern, Emacs) that stop accepting for a while, on a clean
    network: no command may time out, and no view may be forgotten."""
    def no_timeouts(w):
        for op in w.ops:
            if 'timeout' in op['attempts']:
                w.findings.append(('command-blocked', f"{op['op']} {op['attempts']} with views busy"))
    play(tc, 'views', gs.one_of(
        gs.tuples(gs.just('view_open')),
        gs.tuples(gs.just('view_busy'), gs.integers(0, 2), gs.booleans()),
        gs.tuples(gs.just('burst'), gs.sampled_from([5, 30, 60])),
        gs.tuples(gs.just('steer'), ti, gs.just('none')),
        gs.tuples(gs.just('note'), ti)), 8, before_check=no_timeouts)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_phone_messages_never_duplicate(tc):
    """The phone's composer on a session tab under a flaky web link."""
    play(tc, 'phone-post', gs.one_of(gs.tuples(gs.just('post'), gs.sampled_from(['none', 'new'])), network), 8)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_vanished_phones_release_streams(tc):
    """Phones that vanish mid-stream, without a FIN, past the stream's 25 s
    ping: the server should notice and drop their streams."""
    play(tc, 'vanish', gs.one_of(
        gs.tuples(gs.just('sse_open')),
        gs.tuples(gs.just('sse_vanish'), gs.integers(0, 3)),
        gs.tuples(gs.just('note'), ti),
        gs.tuples(gs.just('sleep'), gs.sampled_from([1000, 30000]))), 6)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_retry_with_same_id_is_exactly_once(tc):
    """The store's own guarantee: a command repeated under its id commits once."""
    same = gs.just('same')
    play(tc, 'same-id', gs.one_of(
        gs.tuples(gs.just('thread'), same),
        gs.tuples(gs.just('steer'), ti, same),
        gs.tuples(gs.just('say'), same),
        network), 10)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_restarts_lose_nothing(tc):
    """Controller restarts and kill -9 mid-command."""
    play(tc, 'restart', gs.one_of(commands, restarts, workers), 8)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_clients_converge(tc):
    """Phone clients connecting, dropping and reading slowly mid-SSE."""
    play(tc, 'clients', gs.one_of(commands, clients, network, gs.tuples(gs.just('restart'), gs.booleans())), 12)
