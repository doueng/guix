# roder

Zig key remapper and synthetic input daemon for M1 (`desktop/configs/keybindings/remap.edn`, `/run/roder.sock`). Design: `docs/input-stack.html`.

## Layout

- `src/edn.zig`: zero-copy EDN tokenizer.
- `src/config.zig`: compiles `remap.edn` into fixed per-key/layer tables.
- `src/engine.zig`: pure static state machine (remaps, layers, tap-hold, app layers, macros).
- `src/daemon.zig` / `src/synth.zig`: `roder run`, io_uring loop, watchdog, escape chord, socket requests.
- `src/sim.zig` / `src/bench.zig` / `bench/`: simulator, live latency bench, engine microbenchmarks.

## Commands

    roder run -c remap.edn --fallback /etc/roder/remap.edn
    roder check -c remap.edn
    roder reload
    roder chord ctrl+shift+t | type TEXT | key 29:1 29:0 | raw 29:1 29:0
    roder move DX DY | click left | wheel N
    roder focus CLASS | app NAME | state
    roder backlight [N|+N|-N]
    roder ungrab | grab
    sudo roder bench [N] [roder|kanata]

Safety: crash drops fd grab; 500 ms watchdog ungrabs; Left Ctrl+Space+Escape toggles grab.

## Checks

    snabb check
    cd bench && zig build bench|perf|check-allocations|profile
    snabb verify:quint
    snabb live.bb status|standby|measure|swap|crash|escape|rollback|soak
    test-display -- snabb e2e.bb
