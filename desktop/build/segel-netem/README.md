# segel-netem

Property tests for the segel compositor (~/projects/segel) under network
impairment. Hegel (hegel.dev, Python client `hegeltest`) draws a netem profile
and a list of client actions; the harness plays them against a fresh headless
segel and checks that it

- never exits (probed after every action),
- answers a clean-path `segel ctl` within 1 s,
- keeps sending a well-behaved client frame callbacks (no gap over 1 s),
- converges once the network heals: a new client maps, shaped ctl answers,
  the window list is the sentinel alone, and the event queue dropped nothing,
- levels off in RSS and fds when the same actions repeat (`test_no_growth_over_laps`).

Hegel shrinks each failure. The shrunk case is written to
`$SEGEL_NETEM_OUT/<property>.json` (default /tmp/segel-netem-out), which
`repro` replays. `repros/` keeps the minimal cases behind the findings in
docs/segel-netem.html; `test_repro` replays each one as a regression test, so a
new finding's shrunk case goes there once segel is fixed.

## Run

    bb run.bb self-test                  # every property (2 cases) and every repro
    bb run.bb --cases 40 -k ipc          # one property
    bb run.bb -k test_repro              # the regressions only, about 20 s
    bb run.bb repro repros/ipc-idle-lockout.json --times 5

Everything runs in `unshare -rn` (a fresh user and network namespace), with
segel started `--headless` in a scratch directory with its own runtime dir,
IPC socket, roder socket and state, and no session bus or autostart. The
first run creates a venv in ~/.cache/segel-netem with hegeltest and pytest.
`SEGEL_BIN` picks the segel binary (default: the one on PATH).

## Network paths

segel listens on two Unix sockets: Wayland and IPC ($SEGEL_SOCKET, which
`segel ctl`, desktop/lib/segel_ipc.clj and brygga use). Remote traffic reaches them
through a relay (Rex over Tailscale into brygga, waypipe for Wayland), so the
harness puts a relay with an impaired link in front of each:

- `shaper` (default): a userspace proxy applying the netem profile to the
  byte stream as TCP hands it to the application. Loss becomes a
  retransmission stall (200 ms, doubling), duplication and reordering are
  absorbed, rate and delay hold chunks, and writes are cut at random byte
  boundaries. It forwards SCM_RIGHTS fds, so Wayland works through it, as
  through waypipe. It also partitions and resets.
- `kernel`: `tc qdisc netem` on a veth pair between two namespaces, with the
  IPC stream relayed over TCP across it. Needs CONFIG_NET_SCH_NETEM, which
  the Asahi kernel lacks; guix-builder has it. Wayland stays on the shaper,
  since its fds cannot cross TCP. `--backend auto` picks kernel when present.

## Files

- `segel_netem/wire.py`: raw Wayland client (SHM toplevels, resize, titles,
  fullscreen, data-control copy and paste, drag, malformed bytes).
- `segel_netem/shaper.py`: profiles, the shaper and the kernel backend.
- `segel_netem/segel.py`: the headless segel, its probes, and the sentinel client.
- `segel_netem/actions.py`: actions, invariants, laps, case dump and load.
- `segel_netem/repro.py`: replays a dumped case.
- `test_segel_netem.py`: the Hegel properties.
