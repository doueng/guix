# varv Super CLI & Troubleshooting Reference

## Direct EDN commands (`varv super <cmd> '<edn>'`)

Pass `--id <cmd-id>` for idempotent retries when scripting.

### Threads & Workers

```bash
# Help: result shapes by example; `help COMMAND` for a command's arguments and result
varv super help wait

# Short list (id/status/title, ≤10 per section); --limit N or --all for every thread with summary
varv super list --limit 30

# Active threads (add :all true for archived)
varv super threads '{:limit 10}'

# Full thread details (asks, replies, workers, followups, final)
varv super thread '{:id "T542"}'

# Single entity lookups
varv super worker '{:id "W767"}'
varv super ask '{:id "a99"}'
varv super reply '{:id "r12"}'

# Create thread and start Worker with explicit check/repro/model
varv super thread! '{:title "Fix foo crash"}'
varv super start-worker! '{:thread "T542" :workflow :bug-fix :project "varv"
  :repro "snabb test --only foo" :brief "..."}'
varv super start-worker! '{:thread "T542" :workflow :quick :repo "/home/engstrand/projects/<name>"
  :check "make test" :model "claude/claude-sonnet-5-5" :brief "..."}'

# Replace a specific ended Worker (refused if thread moved on)
varv super start-worker! '{:thread "T542" :replaces "W767" :brief "..."}'

# Steer, note, milestone, cancel, archive
varv super steer! '{:thread "T542" :text "Keep API backwards-compatible"}'
varv super note! '{:thread "T542" :text "Waiting on upstream pin"}'
varv super cancel! '{:thread "T542" :reason "Replaced by T543"}'
varv super archive! '{:thread "T542"}'
```

### Replies & approvals (when batching in one call)

Use `varv inbox` for normal single answers/approvals. Use direct EDN when combining picks, free-text answers, dismissals, and a note in one atomic reply (`:asks-version` comes from `varv super thread`):

```bash
varv super reply! '{:thread "T542" :asks-version 100442
  :picks {"a99" "opt-a"} :answers {"a100" "Use 5s timeout"} :note "Proceed"}'

varv super approve! '{:thread "T542" :ask "a101"
  :revision "<commit-id>" :evidence-sha "<sha-from-ask>"}'
```

### Follow-ups & vents

```bash
# List open follow-ups (optional :thread "T542", or :state :all|:accepted|:deferred|:dismissed)
varv super followups '{:state :open}'

# Accept related follow-ups into one Worker (:low/:medium with check -> :quick; :high -> :change)
varv super accept-followups! '{:ids ["f12" "f13"] :brief "Optional extra context"}'

# Defer until date or after another thread finishes
varv super triage-followups! '{:ids ["f12"] :to :deferred :until "2026-12-20"}'
varv super triage-followups! '{:ids ["f12"] :to :deferred :after "T542"}'

# Dismiss with reason
varv super triage-followups! '{:ids ["f12"] :to :dismissed :reason "Out of scope"}'

# Harness vents reported by Workers
varv super vents '{:status "open"}'
varv super close-vent! '{:id "v12" :status "addressed" :by "commit abc123"}'
```

## Inspection paths

| Artifact | Path / Command |
| --- | --- |
| Policy (projects, cap, models) | `~/.config/varv/policy.edn` |
| Worker workspace (or repo) | `varv inbox dir T542` (`~/.local/share/varv/super/workspaces/<T>-<gen>`) |
| Workflow evidence & journal | `~/.local/state/varv/workflows/<wf-run>/evidence/` and `journal.edn` |
| Worker transcript | `~/.local/share/varv/conversations/super-<W>/messages.jsonl` |
| Tool output overflows | `~/.local/share/varv/conversations/super-<W>/outputs/` |
| Controller log | `~/.local/state/varv-super.log` |
| Heavy-job lock queue | `varv queue` |

## Troubleshooting

- **`varv super is not running`:** Check `herd status varv-super` (user Shepherd service). Do not start a second controller manually on the live directory.
- **Worker stuck `:queued`:** Check `varv super list` for active Worker count against `:workers` cap in `policy.edn`, or lock contention on the thread.
- **Worker looks idle while `:working`:** Run `varv queue` (may be waiting on `heavy.lock` for another Worker's test/build) and check the tail of `messages.jsonl` or `varv super list` for a usage-limit pause.
- **`:stale` error on `reply!` / `approve!` / `inbox send`:** The Worker opened or updated an ask since you last read the thread. Re-run `varv super thread '{:id "T..."}'` (and `varv inbox clear T...` if a stale draft exists), then re-evaluate before replying.
- **Landing refused (`:unclear-tip` or `:conflicts`):** The Worker stays running and either resolves conflicts itself or opens an ask naming the heads. Answer the ask with the target commit ID so it can call `(super-done! {:onto "<commit>"})`.
- **Testing changes to varv itself:** Never run experiments against the live controller; use `snabb test/scratch-stack.bb up` in `~/guix/projects/varv` for a throwaway controller and host.
