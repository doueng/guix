"""Hegel properties: Rex under random client actions and random netem.

Each case boots a throwaway Rex server (rex_netem.rex.RexServer), puts a lan
link (the laptop's) and a wan link (the phone's, over Tailscale) in front of
its socket, plays a drawn netem profile and a drawn list of actions, then
heals the links and checks that Rex

  * never exits or logs a panic (after every action),
  * answers a clean-path request, and echoes a clean-path keystroke to a
    clean-path stream, within RESPONSIVE_S, whatever slow or stalled clients
    do (after every action),
  * loses, repeats and reorders no input (the pane program logs every line),
  * gives every client a stream with exactly what the program printed from
    its snapshot on, once healed, across drops and resumes,
  * keeps a pane a laptop shows at the laptop's size whatever a phone does (T248),
  * lets every client reconnect, resuming when it dropped,
  * lets go of every client, fd and most memory once they leave.

A failing case is shrunk by Hegel and the shrunk one is written to
$REX_NETEM_OUT/<name>.json, which rex_netem.repro replays.
"""
import os

import hegel
from hegel import generators as gs

from rex_netem.actions import World, dump_case
from segel_netem.shaper import CLEAN as CLEAN_PROFILE, Profile

OUT = os.environ.get('REX_NETEM_OUT', '/tmp/rex-netem-out')
BACKEND = os.environ.get('REX_NETEM_BACKEND', 'shaper')
CASES = int(os.environ.get('REX_NETEM_CASES', '30'))
os.makedirs(OUT, exist_ok=True)
SLOW = [hegel.HealthCheck.too_slow]

profiles = gs.builds(
    Profile,
    delay_ms=gs.sampled_from([0, 5, 40, 150, 400]),
    jitter_ms=gs.sampled_from([0, 0, 10, 80]),
    loss_pct=gs.sampled_from([0.0, 0.0, 1.0, 10.0, 30.0]),
    reorder_pct=gs.sampled_from([0.0, 25.0]),
    dup_pct=gs.sampled_from([0.0, 5.0]),
    corrupt_pct=gs.sampled_from([0.0, 0.0, 1.0]),
    rate_kbit=gs.sampled_from([0, 0, 64, 512, 4000]),
    fragment=gs.booleans(),
)

ci = gs.integers(0, 5)
link = gs.sampled_from(['lan', 'wan'])
kinds = gs.one_of(
    gs.tuples(gs.just('connect'), gs.just('laptop'), gs.integers(60, 300), gs.integers(20, 90)),
    gs.tuples(gs.just('connect'), gs.just('phone'), gs.integers(30, 60), gs.integers(20, 100)),
    gs.tuples(gs.just('connect'), gs.just('cli'), gs.just(80), gs.just(24)),
)

client_actions = gs.one_of(
    kinds,
    gs.tuples(gs.just('type'), ci, gs.integers(1, 20)),
    gs.tuples(gs.just('paste'), ci, gs.integers(1, 60), gs.booleans()),
    gs.tuples(gs.just('flood'), ci, gs.sampled_from([16, 256, 2048])),
    gs.tuples(gs.just('image'), ci, gs.sampled_from([4, 64, 700])),
    gs.tuples(gs.just('resize'), ci, gs.integers(1, 400), gs.integers(1, 200)),
    gs.tuples(gs.just('new_tab'), ci),
    gs.tuples(gs.just('split'), ci, gs.booleans()),
    gs.tuples(gs.just('close_pane'), ci, gs.integers(0, 8)),
    gs.tuples(gs.just('focus_tab'), ci, gs.integers(0, 8)),
    gs.tuples(gs.just('swap'), ci, gs.integers(0, 8)),
    gs.tuples(gs.just('stall'), ci),
    gs.tuples(gs.just('unstall_all')),
    gs.tuples(gs.just('detach'), ci),
    gs.tuples(gs.just('drop'), ci),
    gs.tuples(gs.just('reconnect'), ci, gs.sampled_from([0, 0, 512, 4096])),
    gs.tuples(gs.just('cli'), gs.sampled_from(['status', 'ls', 'capture'])),
)

network_actions = gs.one_of(
    gs.tuples(gs.just('profile'), link, profiles),
    gs.tuples(gs.just('partition'), link, gs.sampled_from([100, 500, 1500, 4000])),
    gs.tuples(gs.just('reset'), link),
    gs.tuples(gs.just('sleep'), gs.sampled_from([20, 200, 800])),
)

MALFORMED = ['hold_upgrade', 'hold_nohello', 'http_garbage', 'bad_ticket', 'bad_resume',
             'wrong_subprotocol', 'binary', 'bad_utf8', 'huge_len', 'oversize', 'frag_forever',
             'deep_json', 'dup_id', 'ping_flood', 'truncated_frame', 'unmasked', 'rsv_bits',
             'event_hog', 'stream_hog']
malformed_actions = gs.tuples(gs.just('malformed'), gs.sampled_from(MALFORMED), gs.integers(0, 400))


def play(tc, name, actions_gen, max_actions):
    profile = tc.draw(profiles, name='profile')
    actions = tc.draw(gs.lists(actions_gen, max_size=max_actions), name='actions')
    seed = tc.draw(gs.integers(0, 1 << 16), name='seed')
    w = World(backend=BACKEND, seed=seed)
    try:
        w.run(profile, actions)
        w.heal_and_check()
    except AssertionError as e:
        dump_case(os.path.join(OUT, name + '.json'), profile, w.log, e)
        raise
    finally:
        tc.note(f'worst clean path {w.worst * 1000:.0f} ms; notes: {w.notes[-8:]}\nrex log tail:\n{w.rex.tail(10)}')
        w.close()


# What Rex survives today: the harness self-test, so known findings do not
# fail it. A failure here is new.
smoke_actions = gs.one_of(
    gs.tuples(gs.just('type'), ci, gs.integers(1, 5)),
    gs.tuples(gs.just('paste'), ci, gs.integers(1, 10), gs.booleans()),
    gs.tuples(gs.just('flood'), ci, gs.just(16)),
    gs.tuples(gs.just('new_tab'), ci),
    gs.tuples(gs.just('sleep'), gs.sampled_from([20, 200])),
)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_smoke(tc):
    play(tc, 'smoke', smoke_actions, 5)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_clients_under_netem(tc):
    play(tc, 'clients', gs.one_of(client_actions, network_actions), 14)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_reconnect_under_netem(tc):
    """Drops, resets, partitions and resumes, with output on the way."""
    acts = gs.one_of(
        gs.tuples(gs.just('reconnect'), ci, gs.sampled_from([0, 512, 4096])),
        gs.tuples(gs.just('drop'), ci),
        gs.tuples(gs.just('flood'), ci, gs.sampled_from([64, 1024])),
        gs.tuples(gs.just('type'), ci, gs.integers(1, 10)),
        network_actions,
    )
    play(tc, 'reconnect', acts, 10)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_sizes_under_netem(tc):
    """T248: phones come and go at their sizes; the laptop's panes keep its size."""
    acts = gs.one_of(
        gs.tuples(gs.just('connect'), gs.just('phone'), gs.integers(20, 60), gs.integers(20, 100)),
        gs.tuples(gs.just('resize'), ci, gs.integers(1, 300), gs.integers(1, 120)),
        gs.tuples(gs.just('detach'), ci),
        gs.tuples(gs.just('drop'), ci),
        gs.tuples(gs.just('reconnect'), ci, gs.just(0)),
        gs.tuples(gs.just('new_tab'), ci),
        gs.tuples(gs.just('split'), ci, gs.booleans()),
        gs.tuples(gs.just('focus_tab'), ci, gs.integers(0, 4)),
        network_actions,
    )
    play(tc, 'sizes', acts, 10)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_slow_clients_block_nobody(tc):
    """Stalled readers, hogs and big outputs: the clean path stays quick."""
    acts = gs.one_of(
        gs.tuples(gs.just('stall'), ci),
        gs.tuples(gs.just('flood'), ci, gs.sampled_from([256, 2048, 8192, 65536])),
        gs.tuples(gs.just('image'), ci, gs.sampled_from([64, 700])),
        gs.tuples(gs.just('malformed'), gs.sampled_from(['event_hog', 'stream_hog', 'ping_flood']), gs.integers(0, 400)),
        gs.tuples(gs.just('type'), ci, gs.integers(1, 10)),
        gs.tuples(gs.just('paste'), ci, gs.integers(1, 60), gs.booleans()),
        network_actions,
    )
    play(tc, 'slow', acts, 10)


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_malformed_peers(tc):
    play(tc, 'malformed', gs.one_of(malformed_actions, network_actions,
                                    gs.tuples(gs.just('type'), ci, gs.integers(1, 5))), 8)



# -- focused properties: one knob each, so Hegel shrinks to a threshold ------
# The default cast is laptop0 on the lan and phone1 on the wan, both showing
# block 0, which the probe floods on the clean path.

@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_stalled_reader_memory(tc):
    """The phone's link stops draining (it stops reading, or a slow cellular
    link) while block 0 prints: Rex's memory stays within REX_NETEM_PEAK_MB
    (default 256) of where it started."""
    mb = tc.draw(gs.integers(1, 384), name='output_mb')
    how = tc.draw(gs.sampled_from(['stall', 'slow_link']), name='how')
    acts = [('stall', 1)] if how == 'stall' else [('profile', 'wan', Profile(rate_kbit=64, delay_ms=150))]
    acts += [('probe_flood', min(32, mb - i) * 1024) for i in range(0, mb, 32)]
    w = World(backend=BACKEND)
    try:
        w.run(CLEAN_PROFILE, acts)
    except AssertionError as e:
        dump_case(os.path.join(OUT, 'stalled-memory.json'), CLEAN_PROFILE, w.log, e)
        raise
    finally:
        tc.note(f'peak rss {getattr(w, "peak_rss", 0) // 1024} MB from {w.base_rss // 1024} MB')
        w.close()


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_resume_after_output(tc):
    """The phone drops, block 0 prints kb kilobytes, and the phone resumes
    within seconds: Rex takes the RESUME, as llms.txt (Resuming a Data
    Connection) says it keeps the stream 60 seconds and holds on to its output."""
    kb = tc.draw(gs.integers(1, 8192), name='kb_while_away')
    w = World(backend=BACKEND)
    try:
        w.run(CLEAN_PROFILE, [('drop', 1), ('probe_flood', kb), ('resume', 1)])
    except AssertionError as e:
        dump_case(os.path.join(OUT, 'resume-window.json'), CLEAN_PROFILE, w.log, e)
        raise
    finally:
        w.close()


@hegel.test(test_cases=CASES, suppress_health_check=SLOW)
def test_resume_mid_output(tc):
    """The phone's link is slow, block 0 prints kb kilobytes, and the link
    resets while some of it is still on its way: the phone RESUMEs at the
    count it got and Rex replays the rest. This is the drop RESUME exists
    for (a phone changing networks while a pane prints)."""
    kb = tc.draw(gs.integers(1, 1024), name='kb')
    rate = tc.draw(gs.sampled_from([64, 512, 4000]), name='rate_kbit')
    acts = [('profile', 'wan', Profile(rate_kbit=rate)), ('probe_flood', kb), ('reset', 'wan'), ('resume', 1)]
    w = World(backend=BACKEND)
    try:
        w.run(CLEAN_PROFILE, acts)
    except AssertionError as e:
        dump_case(os.path.join(OUT, 'resume-mid-output.json'), CLEAN_PROFILE, w.log, e)
        raise
    finally:
        w.close()


@hegel.test(test_cases=max(3, CASES // 3), suppress_health_check=SLOW)
def test_no_growth_over_laps(tc):
    """The same drawn actions six times over, everyone leaving and the extra
    panes closing after each: fds, threads and RSS level off (no slot,
    socket or client record leaks)."""
    profile = tc.draw(profiles, name='profile')
    acts = tc.draw(gs.lists(gs.one_of(
        kinds,
        gs.tuples(gs.just('type'), ci, gs.integers(1, 10)),
        gs.tuples(gs.just('new_tab'), ci),
        gs.tuples(gs.just('split'), ci, gs.booleans()),
        gs.tuples(gs.just('close_pane'), ci, gs.integers(0, 8)),
        gs.tuples(gs.just('drop'), ci),
        gs.tuples(gs.just('reconnect'), ci, gs.sampled_from([0, 64])),
        gs.tuples(gs.just('detach'), ci),
        gs.tuples(gs.just('reset'), link),
        gs.tuples(gs.just('malformed'), gs.sampled_from(['hold_nohello', 'bad_ticket', 'bad_resume', 'stream_hog', 'event_hog']),
                  gs.integers(0, 20)),
    ), min_size=1, max_size=8), name='actions')
    w = World(backend=BACKEND)
    try:
        w.laps(profile, acts)
    except AssertionError as e:
        dump_case(os.path.join(OUT, 'laps.json'), profile, w.log, e)
        raise
    finally:
        tc.note(f'laps (fds, threads, rss MB): {getattr(w, "lap_stats", None)}')
        w.close()
