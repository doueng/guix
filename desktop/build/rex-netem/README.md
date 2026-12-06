# rex-netem

Property tests for the Rex server (the pinned release binary,
modules/engstrand/packages/rex.scm) under network impairment, built on
segel-netem's pieces: its shaper and kernel netem backend, its venv and its
repro format. Hegel (hegel.dev, Python client `hegeltest`) draws a netem
profile and a list of client actions; the harness plays them against a
throwaway Rex server and checks that it

- never exits or logs a panic (after every action),
- answers a clean-path request, and echoes a clean-path keystroke to a
  clean-path stream, within 1 s, whatever slow or stalled clients do,
- stays within `REX_NETEM_PEAK_MB` (256) of its starting memory,
- loses, repeats and reorders no input (the pane program logs every line it reads),
- gives every client's stream exactly what the pane printed from its
  snapshot on, once the links heal, across drops and resumes,
- keeps a pane a laptop shows at the laptop's size whatever a phone does (T248),
- lets every client reconnect, resumed when it dropped,
- lets go of every client and fd once they leave, and levels off over laps.

Hegel shrinks each failure to `$REX_NETEM_OUT/<name>.json` (default
/tmp/rex-netem-out), which `repro` replays. `repros/` keeps the minimal cases
behind the findings in docs/rex-netem.html.

## Run

    bb run.bb self-test                    # 3 cases of test_smoke, about 15 s
    bb run.bb --cases 20 -k reconnect      # one property
    bb run.bb repro repros/resume-in-flight.json --times 3

Everything runs in `unshare -rn`. The server runs `rex server run
--restore=false` in a scratch directory with its own HOME, XDG dirs, socket,
state and empty init.lua, so the person's Rex under /run/user/UID/rex is never
reached. `REX_BIN` picks the binary (default: rex on PATH).
`REX_NETEM_PEAK_MB` and `REX_NETEM_RSS_MB` raise the memory bounds, so a broad
run is not stopped by the known memory finding.

## Clients and links

The protocol is the server's own `/llms.txt` (API revision 24): a control
WebSocket (`/api/control`, JSON requests and events) and a data WebSocket per
pane (`/api/data`, HELLO or RESUME, then the terminal stream). The cast is a
laptop on the `lan` link that claims what it shows at its size, as ghostty-rex
does after every connect, and a phone on the `wan` link (Rex over Tailscale)
that asks in line at its size, as the Rex app does. A probe on the server's
own socket types into pane 0 after every action and times the echo.

- `wan` and `lan` are `BoundedShaper`s (`rex_netem/links.py`): segel-netem's
  userspace shaper with backpressure, so a slow link or a client that stops
  reading pushes back on Rex as a full TCP window would. segel-netem's plain
  shaper reads everything and would hide Rex's buffering.
- `--backend kernel` puts `wan` on `tc netem` over a veth pair (segel-netem's
  `KernelNetem`). The Asahi kernel lacks netem; guix-builder has it (aarch64,
  where the same Rex binary runs).

## Files

- `rex_netem/ws.py`: a WebSocket client that can also break the protocol.
- `rex_netem/rex.py`: the throwaway server, control connections, data streams
  and their parsing (`Feed`).
- `rex_netem/pane_prog.py`: the program in every pane (tags, floods, Kitty images).
- `rex_netem/links.py`: the shaper with backpressure.
- `rex_netem/actions.py`: actions, invariants, laps, case dump and load.
- `rex_netem/repro.py`: replays a dumped case.
- `test_rex_netem.py`: the Hegel properties.
