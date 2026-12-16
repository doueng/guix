---
name: obs
description: "Query laptop metrics, logs and spans with obs: memory, CPU, swap, battery, temp, service/segel/Rex/Chrome/varv logs and durations. Use before guessing at a measurable cause."
---

# Observability with obs

`obs` (`~/.local/bin/obs`) outputs EDN (`--json` for JSON), UTC timestamps. Ages: `30s`, `10m`, `2h`, `1d`, `1w`, `today`.

## Metrics (1-min samples in `~/.local/state/obs/obs.db`; 14d procs, 90d host)
```bash
obs now                                              # live snapshot
obs mem --since today --by group                     # group totals (PSS; RSS for root procs)
obs mem --since today --top 10                       # per-label peak/mean/now/swap
obs mem --label 'varv sandbox' --since 1d --bucket 1h
obs cpu --since 1h --by group
obs host --since 1d --bucket 1h                      # mem, swap, CPU, temp, power, battery
obs pressure --since 6h --bucket 10m                 # vmstat deltas (allocstall/refault/swap/PSI)
obs cmdline --label nvim                             # or --pid P
```
Collector stores top 40 procs ≥20 MB or ≥100 ms CPU (small procs omitted).

## Logs & alerts
```bash
obs logs                                             # list sources
obs logs --source varv-super --since 30m
obs logs --source wireplumber --since 1h --grep 'error|fail' -n 50
obs events --since 2h --kind 'worker|ask' --thread T243
obs kills --since 1w                                 # earlyoom kills (--list for details)
obs crashes --since 1w                               # Home service crashes/disables
obs alert --list                                     # notifications sent
obs triage                                           # anomalies (--state: filed)
```
Sources: `shepherd`, Home service logs, `segel` (time-of-day only), `segel-session`, `rex`, `chrome` (no dates), `varv-jobs`, `earlyoom-kills`, `system-public` (offload/DNS/earlyoom copied from root logs). `system:*` under `/var/log` are root-only (ask user).

## Spans
```bash
obs trace --summary --since 1d
obs trace --name varv.turn --since 2h
obs trace --slow 10000 --since 1h
obs trace --id TRACE
```
Span names: `varv.{turn,llm,tool,worker}`, `make-{switch,home,system}`, `heavy.{wait,hold}`, `stale.refresh-fix`, `brygga.key-to-frame`.
Emit spans via `(obs.span/with-span "name" {:k v} body)`, `obs run NAME -- CMD`, `obs begin`/`end`, or JSONL to `~/.local/state/obs/spans.jsonl` (`traceId`, `spanId`, `parentSpanId`, `name`, `start`, `ms`, `status`, `attributes`).

## Health & tests
`obs status` checks collector age/size; `make refresh` restarts a down collector. Tests use `OBS_DIR` for a scratch store.
