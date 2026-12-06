---
name: obs
description: "Answer what happened on this laptop from its metrics, logs and spans with the obs CLI: which processes used memory or CPU today and when they peaked, available memory, swap, battery, power and temperature over time, every log (Home Shepherd services, segel, Rex, Chrome, varv jobs, system logs) read in place, varv super's event log, and how long Router turns, sandbox calls, Workers, make switch and refresh, and brygga keys took. Use when the person asks what used memory, why something was slow, what a service logged, whether the machine was hot or swapping, or how long a step took, and before guessing at a cause you can measure."
---

# Observability with obs

`obs` (desktop/bin/obs, on PATH as ~/.local/bin/obs) prints EDN; add `--json`
for JSON. Times in the output are UTC instants. Ages are `30s`, `10m`, `2h`,
`1d`, `1w` or `today`. Its header lists every verb and flag.

## Memory and CPU

The obs-collector service samples once a minute into
~/.local/state/obs/obs.db: the host (available memory, swap, CPU %, load,
battery, system and heatpipe power, hottest sensor, memory pressure) and each
process that holds 20 MB or more or used 100 ms of CPU, at most 40, under a
label such as `varv acp W330`, `varv sandbox`, `chrome renderer`, `emacs
varv-super`, with its command line once (scrubbed of secrets, 120 characters).

```bash
obs now                                  # live, needs no collector
obs mem --since today --by group         # varv, chrome, claude-code, emacs...
obs mem --since today --top 10           # per label: peak, mean, now, swap, when it peaked
obs mem --label 'varv sandbox' --since 1d --bucket 1h   # one label over time
obs cpu --since 1h --by group            # CPU seconds and share of one core
obs host --since 1d --bucket 1h          # memory, swap, CPU, temperature, power, battery
obs pressure --since 6h --bucket 10m     # swap in/out, major faults, reclaim stalls, refaults, zram's RAM, PSI, kills
obs cmdline --label nvim                 # which nvim, pytest or java that was (--pid P)
```

Pressure is the change per minute of /proc/vmstat counters: `allocstall`
(a process had to reclaim memory itself, so it stalled), `scan-direct`,
`refault` (thrashing), `majflt`, swap traffic, and `psi-*` stall seconds once
the kernel has PSI (CONFIG_PSI, T322).

Memory is PSS (shared pages split fairly, so labels add up); root's processes
show RSS, since only root may read their smaps. A label sums its processes in
each sample. Small processes are not stored, so a group of many small ones
reads low; `obs now` shows everything above the bar at this moment. Process
rows keep 14 days, host rows 90.

## Logs

```bash
obs logs                                         # every source: files, sizes, readable
obs logs --source varv-super --since 30m
obs logs --source wireplumber --since 1h --grep 'error|fail' -n 50
obs events --since 2h --kind 'worker|ask' --thread T243   # varv super's event log
obs kills --since 1w                             # earlyoom's kills by day and label (--list: each, with memory then)
obs crashes --since 1w                           # Home services that crashed or were disabled, per day
obs alert --list                                 # the notifications obs sent: kills, crash loops, builder
```

Sources: `shepherd` and one per Home service log (~/.local/state/shepherd/*.log,
~/.local/state/*.log), `segel` (its stderr, times of day only, so `--since`
only checks the file changed) and `segel-session` (each start, end, signal and
saved core), `rex`, `chrome` (no dates), `varv-jobs`,
`earlyoom-kills`, `system-public` (the offload, DNS and earlyoom lines of the
root-only logs, copied by the root helper), and `system:messages`,
`system:guix-daemon` and the other /var/log files, which are root only: obs
says so, and you ask the person.
Untimed lines take the time before.

## Why was it slow: spans

```bash
obs trace --summary --since 1d             # per name: count, p50, p90, max, errors
obs trace --name varv.turn --since 2h       # Router and Worker turns
obs trace --slow 10000 --since 1h          # anything over 10 s
obs trace --id TRACE                       # one turn's tree: its llm and tool spans
```

| name | from | what |
|---|---|---|
| `varv.turn`, `varv.llm`, `varv.tool` | each conversation's runs.jsonl | a turn, its model calls and its sandbox calls; `:attrs :conversation` is `router` or `super-W330` |
| `varv.worker` | super.db events | a Worker from prepared to finished, `running` until then |
| `make-switch`, `make-home`, `make-system` | desktop/build/switch/switch.bb | `error` with `:failed-step` and `:exit`; `incomplete` with no `ms` and its `:last-step` when the run died (`unfinished` before T322: ignore its ms) |
| `heavy.wait`, `heavy.hold` | the heavy-job slot (varv.heavy) | a wait (`ok` or `timeout`, `:holder`) and a hold (`:who`, `:cmd`, `:exit`, `:capped` under the memory cap) |
| `stale.refresh-fix` | desktop/bin/stale | each fix refresh ran, with its component |
| `brygga.key-to-frame` | brygga-panes | per minute of typing: count, p50, p90, max ms from a key to the frame showing its answer |
| `brygga.key-to-output` | the old bb client, until 27 Nov | the same to the pane's next output, without the paint |

To time your own code, append a span: in bb, `(obs.span/with-span "name"
{:k v} body)` with desktop/lib on the classpath; in Make or a shell,
`obs run NAME -- CMD` or `obs begin NAME` ... `obs end NAME --status ok`.
Other languages append one JSON line to ~/.local/state/obs/spans.jsonl:
`{"traceId","spanId","parentSpanId","name","start" (ISO),"ms","status","attributes"}`.

## Collector health

`obs status` gives the last sample's age, the mean sample cost and the store's
size; `make status` shows an `obs collector` row, down after three missed
minutes, which `make refresh` restarts. Tests use `OBS_DIR` for a scratch store.
docs/observability.html explains the design and its measured cost.
