# Laptop Debugging Recipes & Reference

## Cross-system Datalog recipes (`facts q` / `skal.facts`)

### Correlate `segel` frame drops with PSI stalls, `varv` tools, and `eko` dictations
```clojure
(facts/q
  '{:find  [?t ?draw-us ?psi ?tool ?eko-ms]
    :since "2h"
    :where [[?f :segel/frame-draw-us ?draw-us ?t]
            [(> ?draw-us 16600)]
            [?h :obs/psi-some-ms ?psi ?th]
            [(near? ?t ?th 2000)]
            [(> ?psi 20)]
            [(optional [?v :varv/tool-name ?tool ?tv] [(near? ?t ?tv 2000)])]
            [(optional [?e :eko/span-ms ?eko-ms ?te]  [(near? ?t ?te 2000)])]]})
```
In `skal`, `(skal.facts/frame-drops "2h")` runs this query directly.

### Inspect recent `roder` latency spikes or `skal` slow commands
```bash
facts q '{:find [?t ?p99 ?layer] :since "1h" :where [[?r :roder/latency-p99-us ?p99 ?t] [(> ?p99 200)] [?r :roder/layer ?layer ?tl] [(near? ?t ?tl 1000)]]}'
facts q '{:find [?t ?ms ?exit ?cwd] :since "2h" :where [[?s :skal/cmd-ms ?ms ?t] [(> ?ms 5000)] [?s :skal/cmd-exit ?exit ?te] [(near? ?t ?te 500)] [?s :skal/cwd ?cwd ?tc] [(near? ?t ?tc 500)]]}'
```

### Totals per entity (`count`, `min`, `max`, `sum`)
Aggregates are grouped by the plain `?vars` beside them and named after both: `(sum ?ms)` is `:sum-ms`. Group by `?e` and look labels up apart: producers assert a label with every sample, so joining it multiplies each value.
```bash
facts q '{:find [?e (sum ?ms) (max ?ms)] :since "1h" :where [[?e :proc/cpu-ms ?ms]]}'
facts q '{:find [?e ?l (count ?t)] :since "1h" :where [[?e :proc/label ?l ?t]]}'
```

### Producer attribute catalog

| Producer | Ring | Entity `(ns, key)` | Key attributes |
| --- | --- | --- | --- |
| `obs-sampler` | `obs.ring` | `("obs/host" "local")`, `("proc/label" label)`, `("sched/j313" "local")` | `:obs/mem-avail-kb`, `:obs/psi-some-ms`, `:obs/psi-full-ms`, `:obs/zram-used-kb`, `:obs/power-mw`, `:obs/temp-max-c`, `:obs/cpu-pct`, `:obs/load1`, `:proc/label`, `:proc/pss-kb`, `:proc/cpu-ms`, `:sched/regime`, `:sched/allow-p-spill?`, `:sched/heatpipe-ewma-mw` |
| `segel` | `segel.ring` | `("segel/frame" "main")`, `("segel/state" "main")`, `("desktop/session" "main")` | `:segel/frame-draw-us`, `:segel/frame-miss?` (misses plus 1/s; live `segel ctl '(segel.main/perf)'` has `:lat-p99-us` damage-to-present and `:gpu-p99-us`), `:segel/active-ws`, `:segel/focus`, `:segel/ws-tree`, `:segel/checkpoint` |
| `roder` | `roder.ring` | `("roder/daemon" "local")` | `:roder/latency-p50-us`, `:roder/latency-p99-us`, `:roder/key-bucket`, `:roder/layer` (paused on password/pinentry/greeter focus) |
| `eko` | `eko.ring` | `("eko/dictation" "local")` | `:eko/span-ms`, `:eko/ane-active?`, `:eko/word-count` (0 audio/text) |
| `skal` | `skal.ring` | `("skal/pane" kaj-pane)` | `:skal/cwd`, `:skal/env-allowlist`, `:skal/guix-profile`, `:skal/cmd-exit`, `:skal/cmd-ms` |
| `tern` | `tern.ring` | `("tern/pane" kaj-pane)` | `:tern/session`, `:tern/active-file`, `:tern/cursor`, `:tern/cwd` |
| `varv` | `varv.ring` | `("varv/run" id)`, `("varv/thread" tid)`, `("varv/super" "main")` | `:varv/turn-ms`, `:varv/tool-name`, `:varv/tool-ms`, `:varv/llm-teq`, `:varv/worker-state`, `:varv/ask-open?`, `:varv/heavy-slot-holder`, `:varv/open-threads`, `:varv/focused-thread` |

## Desktop Time Machine & rollback switches
- Preview restore without touching live windows: `facts-restore --dry-run` (or `--as-of <epoch-ns>`).
- Live reversible layout scrub: `segel ctl '[:scrub]'` (picker), `segel ctl '[:scrub-to <epoch-ns>]'`, `segel ctl '[:scrub-undo]'`.
- Disable switches: `VIRKE_FACTS_DISABLE=1` disables ring emission per process; `VIRKE_FACTS_RESTORE=0` falls back to `restore.edn`; `herd stop factd` stops ingestion (`obs.db` stays unaffected).
- Scratch testing: isolate store & runtime dirs with `VIRKE_FACTS_DIR=/tmp/...` and `VIRKE_FACTS_RUNTIME_DIR=/tmp/...` (and `OBS_DIR=/tmp/...` for `obs`).

## Diagnosing failed `make switch` / `make home` / `make system`
1. Compare generation timestamps (`guix home list-generations`, `guix system list-generations`) against the commit time: if System switched but Home stayed on an older generation, a Home package failed.
2. List derivations touched in the last 40 minutes:
   ```bash
   find /var/log/guix/drvs -type f -mmin -40 -printf "%T@ %Tc %p\n" | sort -n | tail -n 25
   ```
   A truncated `.drv.gz` (`unexpected end of file`) means that derivation is still building right now.
3. Inspect a failed derivation with `zcat /var/log/guix/drvs/<xx>/<file>.drv.gz | tail -n 60`.
4. Repro against a local fix in an isolated workspace without mutating `default`:
   ```bash
   <PKG>_DIR=/<workspace> guix build -L ~/guix/modules -e '(@ (engstrand packages <pkg>) <pkg>)'
   ```
5. Check offload builder health when builds stall: `sudo /run/current-system/profile/bin/guix offload test /etc/guix/machines.scm` and `offload status`.

## Emitting custom `obs` spans
- Clojure: `(obs.span/with-span "name" {:k v} body)`
- CLI: `obs run NAME -- CMD`, `obs begin`/`end`, or append JSONL (`traceId`, `spanId`, `parentSpanId`, `name`, `start`, `ms`, `status`, `attributes`) to `~/.local/state/obs/spans.jsonl`.
- Common span names: `varv.{turn,llm,tool,worker}`, `make-{switch,home,system}`, `heavy.{wait,hold}`, `stale.refresh-fix`.
- Restart a down collector: `make refresh` (or `herd restart obs-collector`).
