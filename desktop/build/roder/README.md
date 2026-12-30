# roder

Zig key remapper and synthetic input daemon for M1 (`desktop/configs/keybindings/remap.edn`, `/run/roder.sock`). Design: `docs/input-stack.html`.

## Layout

- `src/{edn,config,keys,sys,client}.zig`: EDN tokenizer, config compiler, key/IPC helpers.
- `src/roder_engine.malm` -> `src/roder_engine_malm.zig` (`src/engine.zig` wrapper): remaps, layers, tap-hold, fork/app choices, unmod, macros, escape chord; `verify/roder_machine.malm` + `specs/malm/` verify `RoderMachine` via Z3/Quint/PBT.
- `src/limits/limits.malm` (`limits_malm.zig`) / `verify/small/limits.malm`: production vs proof table bounds.
- `src/{daemon,synth}.zig`: `roder run`, `io_uring` loop, 500 ms watchdog, escape chord, socket server.
- `src/{sim,sim_dst_test,bench}.zig`, `bench/`: simulator, 10k-seed DST, live latency & engine microbenchmarks.

## Commands

    roder run -c remap.edn --fallback /etc/roder/remap.edn
    roder check -c remap.edn
    roder sim [--trace] [--time] [FILE]
    roder reload
    roder chord ctrl+shift+t | type TEXT | key 29:1 29:0 | raw 29:1 29:0
    roder move DX DY | click left | wheel N
    roder focus CLASS | app NAME | state
    roder backlight [N|+N|-N]
    roder ungrab | grab
    sudo roder bench [N] [roder|kanata]

Safety: crash drops fd grab; 500 ms watchdog ungrabs; `LCtrl+Space+Esc` toggles grab.

## Checks

    snabb check                                          # full suite (FAST=1 snabb check for fast pass)
    bazel test --config=fast //desktop/build/roder/...
    (cd bench && guix shell -L ../../../modules -e '(@ (engstrand packages zig) zig-0.17)' -- zig build bench|perf|check-allocations|profile)
    malm emit-module src/roder_engine.malm -I src/limits -o src/roder_engine_malm.zig --fmt
    snabb live.bb status|standby|measure|swap|crash|escape|rollback|soak
    test-display -- snabb e2e.bb
