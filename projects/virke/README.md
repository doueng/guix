# virke

Shared Zig 0.17 modules and `virke-guard` linter used across the repo's Zig/Malm projects (`ane-d`, `eko`, `jjui`, `kaj`, `malm`, `oilfm`, `roder`, `segel`, `skal`, `snabb`, `tern`).

## Modules (`build.zig`, `BUILD.bazel`)

| Module | Role |
| --- | --- |
| `sys` | POSIX wrappers (`EINTR`-retried), clocks, sleep, process-wide `Io`, `Mutex`, `Condition` (routed to `sim` under `-Dsim=true`) |
| `alloc` | `Tracking` allocator wrapper (counts, live/peak bytes, histogram, byte budget, `freeze(.fail \| .panic)`) |
| `perf` | Hardware PMU counters + `pinFast` (M1 P-cores 4–7) |
| `bench` | Microbenchmarks, JSON baselines, instruction/allocation/Mann-Whitney gates |
| `trace` | Tracy zones/frames/plots (no-op unless `-Dtracy=true`) |
| `sgtg2` | SGTG v2 terminal grid protocol |
| `sim` | Deterministic simulation substrate (`SimClock`, `RngTree`, `FaultProfile`, `Scheduler`, `SimTransport`, `.vsim`, `SimAllocator`, `ddmin`) |
| `facts` | Virke fact-store emitter |
| `runtime_ctx` | Runtime path/context abstraction |
| `j313_handoff` | J313 hardware handoff helpers |
| `malm_rt` | Shared Malm Zig runtime |

## `virke-guard` & benchmarks

- **`tools/guard.zig` (`guard` / `guardWith`):** Rejects cross-project `.path` deps (outside allowlist), `file://` URLs, out-of-project `@import`/`@embedFile`, duplicated virke modules, hardcoded live `/run` or `/sys/fs/bpf` paths (unless `--allow-live`), and 16 KB page-size assumptions (unless `--allow-page-align`).
- **`benchSteps` (`build.zig`, `docs/zig-perf-tooling.html`):** Adds `zig build bench`, `perf`, `check-allocations`, `check-budgets`, and `profile` (`profileOption(b)` for `-Dprofile`), writing `bench/baseline*.json` and `$XDG_STATE_HOME/virke/bench/<project>/`.

## Build & test

```sh
bazel test --config=fast //projects/virke/...
zig build test [-Dfast] [-Dsim=true] [-Dtracy=true]
zig build sim-test | bench | perf | check-allocations | check-budgets | profile
guix build -f guix.scm
```
