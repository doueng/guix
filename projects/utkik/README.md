# utkik — One Super-Agent Desk

`utkik` is a Z3-verified Super-Agent Desk and multi-provider control plane built in **Malm + Zig + Snabb + Scittle/Replicant + SQLite WAL**.

It replaces the multi-namespace decision inbox + ticket pipeline with 4 primitives:
1. **Desk**: One persistent conversational Super-Agent. Meta-ops (`status`, `sync fleet`, `restart all stuck`, `mode observe`, `show M1`) resolve immediately with zero Missions spawned.
2. **Mission (`M1`, `M2`, …)**: One user intent = one row forever. Multi-stage work (`design then build ...`) nests Architect -> 1-move Approval Gate -> Implementer as sequential Runs (`R1`, `R2`) under the same Mission.
3. **Signal**: Jido-inspired CloudEvents causal envelope (`:id`, `:type`, `:source`, `:subject`, `:causation-id`, `:correlation-id`, `:at`, `:data`).
4. **Directive**: Pure side-effect intents committed atomically in SQLite WAL (`desk_events`, `desk_directives`, `desk_receipts`) and drained on isolated T3 Code-style `EffectWorker` lanes (`:control`, `:provider`, `:sensor`).

## Build & Verify

```sh
bazel test --config=fast //projects/utkik/...
```

## Usage

```sh
utkik serve [--port N] [--data DIR]    # HTTP + SSE daemon + desktop Web UI
utkik desk [--data DIR]                # Interactive Terminal Desk
utkik ask "status"                     # Instant Desk ops
utkik ask "design then build <task>"   # 1 Mission: Architect -> Gate -> Implementer
utkik approve M1                       # One-move Z3-gated approval
utkik signals                          # Causal Signal trace
```
