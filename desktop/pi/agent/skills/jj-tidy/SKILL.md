---
name: jj-tidy
description: "Tidy jj repos (~/guix, ~/projects/*): drop empty changes, land finished work on main or master, forget unused workspaces, and act on what jj-tidy flags. Use when asked to clean up a repo's trunk or history, or to work through jj-tidy's report."
---

# jj-tidy

`jj-tidy` (desktop/bin/jj-tidy; its header lists every verb) prints a plan per
repo. The plan has mechanical actions and **needs a look** flags. The script
already does the safe parts. You decide the rest: which work is finished, how
a conflict resolves, and what an undescribed change is.

1. `jj-tidy [DIR|--all] --edn` reads the plan. Run `jj-tidy --apply --yes DIR`
   only when the person asked for a tidy-up, and show them the plan first.
   A repo with no git remote is skipped (`:skipped :no-remote`). Pass
   `--force` only when the person names that repo.
2. Work through the flags, one repo at a time:
   - **off-trunk**: read the stack (`jj log -r 'trunk()..CHANGE'`,
     `jj diff -r CHANGE`). If it is finished (described, matches its thread,
     not a live Worker's), run `jj-tidy land CHANGE`. That rebases it onto
     trunk, runs the repo's check, and moves trunk, or reverts everything.
     When you are unsure, leave it and say why.
   - **undescribed**: `jj describe -r CHANGE -m '...'` from its diff. Never
     abandon non-empty work. Keep it and describe it.
   - **conflict / divergent**: resolve it in that change (`jj new CHANGE`,
     fix, `jj squash`), or keep the right side of a divergent pair with
     `jj abandon COMMIT_ID` only when the other is identical or older.
   - **workspace**, **leftover-dir**, **unpushed**, **deleted-bookmark**,
     **merged-bookmark**, **large-file**, **tracked-output**: ask the person.
     Never push to a remote and never delete a folder without a yes.
3. Rerun `jj-tidy DIR` until the plan is empty or only lists what the person
   must decide. Report each repo with its status line.

## Never

- Touch a change in the plan's `:owned`, or its workspace: it belongs to a
  varv Worker or another agent. The plan leaves them out, and so must your
  manual commands.
- Run `jj op restore`, which undoes other agents' work. Undo one step with
  the `jj op revert OP` that `jj-tidy log` prints.
