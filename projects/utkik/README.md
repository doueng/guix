# utkik

Z3-verified Super-Agent Desk and multi-provider control plane (`varv`, `agy`, `claude`, `pi`, `replay`) built in Malm + Zig (`malm/utkik_core.malm` -> `utkik_core`), `snabb`, SQLite WAL, Tern 2-pane UI, and Scittle/Replicant web UI.

## Primitives

- **Desk:** Persistent conversational Super-Agent; meta-ops (`status`, `sync`, `mode`, `show M1`) resolve directly without spawning Missions.
- **Mission (`M1`, `M2`, …):** One user intent = one row; multi-stage work nests sequential Runs (`R1`, `R2`, …) with Z3-gated approval.
- **Signal:** Causal event envelope (`:id`, `:type`, `:source`, `:subject`, `:causation-id`, `:correlation-id`, `:at`, `:data`).
- **Directive:** Pure side-effect intents committed atomically in SQLite WAL (`desk_events`, `desk_directives`, `desk_receipts`) and drained on isolated `EffectWorker` lanes (`:control`, `:provider`, `:sensor`).

## Build & test

```sh
bazel build //projects/utkik:utkik_core
bazel test --config=fast //projects/utkik/...
```

## Usage (`bin/utkik`)

```sh
utkik serve [--port N] [--data DIR]    # HTTP + SSE daemon + web UI
utkik desk | inbox                     # terminal Desk / Tern 2-pane inbox
utkik ask "<prompt>"                   # Desk op or Mission
utkik status | list | show M1 | signals
utkik approve M1 | steer M1 "<msg>" | cancel M1
utkik mode off|observe|auto | freeze | unfreeze
utkik loop run|list|stats | policy | sync | ingest
```
