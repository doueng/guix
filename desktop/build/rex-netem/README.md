# rex-netem

Hegel property tests for the Rex server under network impairment (using `desktop/build/netem`), run inside `unshare -rn` against an isolated `rex server run --restore=false`.

## Run

    snabb run.bb self-test
    snabb run.bb --cases 20 -k reconnect
    snabb run.bb repro repros/resume-in-flight.json --times 3

Env: `REX_BIN`, `REX_NETEM_OUT` (default `/tmp/rex-netem-out`), `REX_NETEM_PEAK_MB`, `REX_NETEM_RSS_MB`.
`--backend kernel` uses `tc netem` over veth (requires kernel netem; available on `guix-builder`, not Asahi).

## Layout

- `rex_netem/ws.py` — WebSocket client over Unix socket
- `rex_netem/rex.py` — throwaway Rex server, control/data clients, `Feed` parser
- `rex_netem/pane_prog.py` — pane test program (tags, floods, Kitty images)
- `rex_netem/links.py` — `BoundedShaper` (backpressure) and `KernelLink`
- `rex_netem/actions.py` — actions, invariants, laps
- `rex_netem/repro.py` — case replayer
- `test_rex_netem.py` — Hegel properties
