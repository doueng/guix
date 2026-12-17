---
name: varv
description: >-
  Drive the varv super-agent harness from agy to dispatch and manage Claude
  Workers. Use when creating varv tasks/threads, delegating implementation,
  bug fixes, or investigations to Claude through varv, monitoring or steering
  Workers, answering asks, or triaging follow-ups.
---

# Driving varv from agy

`varv super` talks to the local super-agent controller (`~/.local/share/varv/super/`) using owner credentials automatically. Each task is a thread (`T<n>`) with a Claude Worker (`W<n>`, default `claude/claude-opus-5-5`) in its own `jj` workspace under a `wf` workflow. Finishing `:done` auto-rebases commits onto trunk, moves the trunk bookmark and `default@`, and retires the workspace.

## Dispatch a task

Check projects/load first, then prefer direct `thread!` + `start-worker!` over `say!` whenever agy owns the spec (returns exact IDs and controls workflow, repo, check, and model).

```bash
varv super projects   # {:ok {"name" {:repo :check :about} ...}}
varv super list       # active threads, asks, worker load, usage-limit pauses

# Bind and reuse T<n> even if start-worker! fails (avoid orphan threads; returns {:ok "T542"})
varv super thread! '{:title "Short imperative title"}'
varv super start-worker! '{:thread "T542" :workflow :change :project "guix" :brief "..."}'
```

| Workflow | Use for | Required keys | Gates |
| --- | --- | --- | --- |
| `:change` | Features, refactors | `:check` (from `:project` or explicit) | `:check`, `verify.html`, `wf review` |
| `:bug-fix` | Concrete failures | `:repro` (fails now, passes after fix); optional `:check` | Failing `:repro`, `mechanism.md`, passing `:repro` |
| `:investigation` | Read-only research/review | None | `answer.html` (no edits) |
| `:quick` | Small scoped fixes/follow-ups | `:check` | `:check` only |

- **Repo:** Pass `:project "<name>"` (inherits `:repo` and `:check`; pass `:check` only to override), or `:repo "/abs/path"` + `:check "<cmd>"` (nonexistent `:repo` runs `jj git init`). Never default to `guix` when unclear—ask the user.
- **Model:** Omit `:model` for `claude/claude-opus-5-5`. Use `"claude/claude-sonnet-5-5"` for small/fast work or `"claude/claude-fable-5-2"` only when requested (must be in `~/.config/varv/policy.edn`'s `:worker-models`).
- **Parallelism & Router:** Independent tasks queue past policy's `:workers` cap automatically; avoid overlapping edits on the same files. Use `varv super say! '{:origin :tern :text "..."}'` only when the user wants varv's Router to triage.

## Briefs & jj coordination

Workers start fresh; the controller already injects workspace path, `wf` run, phase brief, and `super-*` verbs. Include only: goal & problem, concrete requirements/non-goals, absolute paths from `/` (no `~` or backticks), verification surface, and optional images (`[Image from the popup: /abs/path.png. See it with (look ...)]` on its own line, PNG/JPEG ≤ 3.75 MB).

Workers branch from `default@-` and land onto trunk (`main`/`master`), never into agy's `.jj-workspaces/agy-*`. Do not concurrently edit the same files in agy and a Worker; let the Worker land, then inspect or rebase.

## Monitor & steer

- **Fire-and-forget:** Report `T<n>`, `W<n>`, workflow, and repo, then stop.
- **Drive to completion:** Never poll with shell `sleep` loops. Use `schedule` (one-shot, `DurationSeconds: 60`–`120`) and end your turn to wait reactively.
- **Inspect:** Prefer `varv super thread '{:id "T542"}'` (compact) over `varv super list` (full history); also `varv super events '{:thread "T542" :after <seq>}'` and `varv queue` (heavy-job lock contention).
- **Open asks (`:state :open`):** Answer `:question` only when unambiguous from the user's request/codebase; otherwise surface options, `:recommended`, `:details`, and `:evidence` to the user. Never rubber-stamp `:action` or `:review` asks without explicit user authorization—inspect the diff/evidence first. Prefer `varv inbox` (handles `:asks-version`, `:revision`, `:evidence-sha`):
  ```bash
  varv inbox pick T542 1 a99 && varv inbox send T542
  varv inbox answer T542 a99 "Reason..." && varv inbox send T542
  varv inbox approve T542 a99   # or: varv inbox dismiss T542
  ```
- **Steer / pause / cancel / retry:** `varv super steer! '{:thread "T542" :text "..."}'` (also resumes session-ended Workers). Do not cancel usage-limit pauses (`paused until ...`)—controller auto-resumes (`varv inbox resume T542` only if asked). Cancel with `varv super cancel! '{:thread "T542" :reason "..."}'`; retry an ended Worker by calling `start-worker!` on the same `:thread` (inherits workflow/repo/check). Leave finished threads unarchived unless asked.
- **Review & Finish:** When `:execution` is `:done`, always review the landed diff (`jj -R <repo> show <id> --git`, plus cross-repo contracts if parallel Workers touched interacting repos) before reporting done or pinning/building. If anything looks wrong, risky, or misaligned, provide concrete feedback—steer the thread (`varv super steer!`) or dispatch a follow-up fix—and call out caveats explicitly. Then summarize `:final`, cite evidence (`verify.html`/`answer.html`), and list open `:followups` (`varv super accept-followups! '{:ids [...]}'` if asked).

## Reference

Raw EDN `reply!`/`approve!` schemas, follow-up/vent triage, transcript/evidence/log paths, and troubleshooting → [references/commands.md](references/commands.md).
