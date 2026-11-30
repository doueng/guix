# keyway

The M1's key remapper and synthetic input in one Zig daemon (T259). It grabs the
internal keyboard, applies `desktop/configs/keybindings/remap.edn` (the port of
`desktop/kanata.kbd` and its per-app layers) and writes a uinput keyboard and
pointer. It also serves `/run/keyway.sock`, which replaces kanata's TCP layer
port and ydotoold. The design and the old stack's costs are in
`docs/input-stack.html`.

## Layout

- `src/edn.zig`: tokenises remap.edn in place (slices into the mmap, no copy).
- `src/config.zig`: compiles it into fixed tables, one action slot per key per layer.
- `src/engine.zig`: remaps, layers, tap-hold, app layers, macros. Pure: no syscalls,
  static state, bounded queues, assertions.
- `src/daemon.zig`: `keyway run`, epoll over keyboard, trackpad, socket and timers;
  watchdog and escape chord. `src/synth.zig`: socket requests to events.
- `src/sim.zig`: `keyway sim`, kanata-sim's text format, for the tests.
- `src/bench.zig`: `keyway bench`, added latency of the live remapper (root).

## Commands

    keyway run -c remap.edn --fallback /etc/keyway/remap.edn   the daemon (Shepherd runs it)
    keyway check -c remap.edn                                  compile and report
    keyway reload                                              re-read remap.edn
    keyway chord ctrl+shift+t | type TEXT | key 29:1 29:0      synthetic keys, through the remaps
    keyway raw 29:1 29:0                                       synthetic keys, past them
    keyway move DX DY | click left | wheel N                   pointer
    keyway focus CLASS | app NAME | state                      app layers
    keyway backlight [N|+N|-N]                                 keyboard backlight
    keyway ungrab | grab                                       let go of the keyboard, take it back
    sudo keyway bench [N] [keyway|kanata]                      added latency of either, side by side

## Safety

Started while another process (kanata) holds the keyboard, keyway stands by:
it serves the socket but does not take the keyboard until `keyway grab`. A
crash closes the grabbed fd, so the raw keyboard types again. A watchdog
thread ends the grab when one batch takes over 500 ms. Left Ctrl+Space+Escape
ends the grab from the keyboard; press it again to take it back. kanata and
ydotoold stay installed, not started; `%remapper` in
`modules/engstrand/features/input.scm` picks which runs.

## Checks

    bb check          build, unit tests, remap.edn, diff against kanata-sim, properties
    bb verify:quint   the tap-hold and layer model, verify/quint/keyway.qnt
    bb live.bb status|standby|measure|swap|crash|escape|rollback|soak   on the live system, through the sudo rules
    test-display -- bb e2e.bb   the client and engine path into Chrome on the test display

`make test` runs the first two when these files change (checks.edn rule keyway).
