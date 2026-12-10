# roder

The M1's key remapper and synthetic input in one Zig daemon (T259). It grabs the
internal keyboard, applies `desktop/configs/keybindings/remap.edn` (the port of
`desktop/kanata.kbd` and its per-app layers) and writes a uinput keyboard and
pointer. It also serves `/run/roder.sock`, which replaces kanata's TCP layer
port and ydotoold. The design and the old stack's costs are in
`docs/input-stack.html`.

## Layout

- `src/edn.zig`: tokenises remap.edn in place (slices into the mmap, no copy).
- `src/config.zig`: compiles it into fixed tables, one action slot per key per layer.
- `src/engine.zig`: remaps, layers, tap-hold, app layers, macros. Pure: no syscalls,
  static state, bounded queues, assertions.
- `src/daemon.zig`: `roder run`, epoll over keyboard, trackpad, socket and timers;
  watchdog and escape chord. `src/synth.zig`: socket requests to events.
- `src/sim.zig`: `roder sim`, kanata-sim's text format, for the tests.
- `src/bench.zig`: `roder bench`, added latency of the live remapper (root).
- `bench/`: microbenchmarks of the engine per key event and of remap.edn's compile,
  a package of its own on virke's harness, so roder's build has no dependency.

## Commands

    roder run -c remap.edn --fallback /etc/roder/remap.edn   the daemon (Shepherd runs it)
    roder check -c remap.edn                                  compile and report
    roder reload                                              re-read remap.edn
    roder chord ctrl+shift+t | type TEXT | key 29:1 29:0      synthetic keys, through the remaps
    roder raw 29:1 29:0                                       synthetic keys, past them
    roder move DX DY | click left | wheel N                   pointer
    roder focus CLASS | app NAME | state                      app layers
    roder backlight [N|+N|-N]                                 keyboard backlight
    roder ungrab | grab                                       let go of the keyboard, take it back
    sudo roder bench [N] [roder|kanata]                      added latency of either, side by side

## Safety

Started while another process (kanata) holds the keyboard, roder stands by:
it serves the socket but does not take the keyboard until `roder grab`. A
crash closes the grabbed fd, so the raw keyboard types again. A watchdog
thread ends the grab when one batch takes over 500 ms. Left Ctrl+Space+Escape
ends the grab from the keyboard; press it again to take it back. kanata and
ydotoold stay installed, not started; `%remapper` in
`modules/engstrand/features/input.scm` picks which runs.

## Checks

    snabb check         build, unit tests, microbenchmarks, remap.edn, diff against kanata-sim, properties
    cd bench && zig build bench|perf|check-allocations|profile   the engine on a P-core vs bench/baseline.json
    snabb verify:quint  the tap-hold and layer model, verify/quint/roder.qnt
    snabb live.bb status|standby|measure|swap|crash|escape|rollback|soak   on the live system, through the sudo rules
    test-display -- snabb e2e.bb   the client and engine path into Chrome on the test display

`make test` runs the first two when these files change (checks.edn rule roder).
