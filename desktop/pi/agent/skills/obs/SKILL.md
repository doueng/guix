---
name: obs
description: >-
  Debug this Asahi M1 Guix laptop before guessing at a cause. Use to inspect
  live/historical metrics, logs, OOM kills, crashes, and spans (`obs`), run
  cross-system Datalog or time-travel queries (`facts`, `factd`, `snabb.facts`),
  diagnose failed `make switch`/`make home`/`make system` Guix builds or
  Shepherd services (`herd`, `/var/log/guix/drvs`), or inspect live desktop
  state (`segel`, `kaj`, `roder`, `make status`, `make doctor`).
---

# Laptop Debugging (`obs`, `facts`, Guix & Shepherd)

Measure first; never guess at a cause or touch the user's live Chrome/segel windows in tests.

## 1. Cross-system facts & time travel (`facts` / `factd` / `snabb.facts`)
Single-writer mmap EAVT store (`~/.local/state/virke-facts`, rings in `$XDG_RUNTIME_DIR/virke-facts/rings/*.ring`, daemon `factd`).
```bash
facts status                                        # store + factd stats (manifest-gen, datoms, rejected-privacy)
factd ping && herd status factd                     # daemon health (rollback: herd stop factd)
facts range 15m                                     # recent datoms across all producers
facts entity segel/frame main                       # all datoms for deterministic (ns, key) entity
facts as-of desktop/session main :segel/checkpoint  # latest (or pass epoch-ns) value
facts watch :segel/frame-miss? :obs/psi-full-ms     # zero-polling live stream
facts q '{:find [?draw ?psi] :since "2h" :where [[?f :segel/frame-draw-us ?draw ?t] [(> ?draw 16600)] [?h :obs/psi-some-ms ?psi ?th] [(near? ?t ?th 2000)] [(> ?psi 20)]]}'
```
Producers: `obs-sampler` (`:obs/*`, `:proc/*`), `segel` (`:segel/*`), `roder` (`:roder/*`, 10 s aggregates only), `eko` (`:eko/*`, metadata only), `skal` (`:skal/*`), `tern` (`:tern/*`), `varv` (`:varv/*`). Privacy redaction: `facts forget --entity <id>` or `--key <ns> <key>`. Time Machine: `facts checkpoint`, `facts-restore --dry-run`, `segel ctl '[:scrub]'`.

## 2. Metrics, logs, kills & spans (`obs`)
`obs` (`~/.local/bin/obs`) outputs EDN (`--json` for JSON), UTC timestamps. Ages: `30s`, `10m`, `2h`, `1d`, `1w`, `today`.
```bash
obs now                                             # live snapshot
obs top --once --plain --width 120 --height 40      # host, sched, ANE and processes as text (without --once: interactive)
obs mem --since today --by group                    # group totals (PSS; RSS for root)
obs mem --since today --top 10                      # per-label peak/mean/now/swap
obs cpu --since 1h --by group
obs host --since 1d --bucket 1h                     # mem, swap, CPU, temp, power, battery
obs pressure --since 6h --bucket 10m                # vmstat deltas (allocstall/refault/swap/PSI)
obs cmdline --label nvim                            # or --pid P
obs logs --source varv-super --since 30m            # obs logs lists all sources
obs events --since 2h --kind 'worker|ask' --thread T542
obs kills --since 1w                                # earlyoom kills (--list for details)
obs crashes --since 1w                              # Home service crashes/disables
obs triage                                          # anomalies (--state: filed); obs alert --list
obs trace --summary --since 1d                      # or --name varv.turn / --slow 10000 / --id TRACE
```
Collector (`obs.db`) stores top 40 procs ≥20 MB or ≥100 ms CPU (14 d procs, 90 d host). `system:*` under `/var/log` are root-only.

## 3. Guix switch/build & Shepherd diagnostics
```bash
cd ~/guix && make status                            # stale processes, pending generations, drift
cd ~/guix && make doctor                            # disk, cores, failing services, Worker workspaces, alerts
herd status                                         # Home Shepherd services (factd, obs-collector, varv-*, ...)
sudo herd status                                    # passwordless sudo; check "Replacement pending" on roder/etc.
guix home list-generations | tail -n 10             # confirm whether Home actually switched
guix system list-generations | tail -n 10           # confirm whether System actually switched
find /var/log/guix/drvs -type f -mmin -40 -printf "%T@ %Tc %p\n" | sort -n | tail -n 20
zcat /var/log/guix/drvs/<xx>/<hash>-<pkg>.drv.gz | tail -n 50
guix build -L ~/guix/modules -e '(@ (engstrand packages <pkg>) <pkg>)'  # repro single pkg (or <PKG>_DIR=/<checkout>)
sudo /run/current-system/profile/bin/guix offload status
```
Check `ls -lt ~/.local/state/guix-checkouts` to verify pinned checkout store links updated.

## 4. Live desktop & scheduler inspection (read-only)
```bash
segel ctl '[:hyprctl "clients"]'                    # segel's hyprctl-JSON shim (no Hyprland); or activewindow; never send destructive ctl to user's socket
kaj ctl status                                      # live Kaj tabs/panes
roder state                                         # active app/layer, grab state, p50/p99 key latency
j313-schedctl status                                # sched_ext 4E+4P state/regime/stats (rollback: sudo herd stop j313-schedd)
```

## Look up the rest
- Datalog correlation recipes, full `virke.facts` attribute catalog, Time Machine & Guix/offload troubleshooting → [references/recipes.md](references/recipes.md)
