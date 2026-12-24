---
name: jj-tidy
description: "Tidy jj repos (~/guix, ~/projects/*): drop empty changes, land finished work on main or master, forget unused workspaces, and act on what jj-tidy flags. Use when asked to clean up a repo's trunk or history, or to work through jj-tidy's report."
---

# jj-tidy

1. Inspect plan: `jj-tidy [DIR|--all] --edn`. Run `jj-tidy --apply --yes DIR` only when asked for a tidy-up after showing the plan. Repos without a git remote return `:skipped :no-remote`; use `--force` only when the user names that repo.
2. Resolve flags per repo:
   - **off-trunk**: inspect `jj log -r 'trunk()..CHANGE'` and `jj diff -r CHANGE`. If finished (described, not a live Worker's), run `jj-tidy land CHANGE` (rebases, runs check, moves trunk, or reverts). If unsure, leave and explain.
   - **undescribed**: `jj describe -r CHANGE -m '...'` from its diff; never abandon non-empty work.
   - **conflict / divergent**: fix via `jj new CHANGE` + `jj squash`, or `jj abandon COMMIT_ID` only if the duplicate is identical/older.
   - **leftover-dir**: the plan deletes a forgotten workspace's folder itself when jj stores every file in it (never-tracked ignored output aside); a flagged one says what is unsaved or recent. Show the user that file and ask.
   - **workspace / unpushed / deleted-bookmark / merged-bookmark / large-file / tracked-output**: ask user first. Never push or delete folders without approval.
3. Re-run `jj-tidy DIR` until only user-decision items remain; report status per repo.

## Never
- Touch changes or workspaces in `:owned` (belongs to another agent/Worker).
- Run `jj op restore` (clobbers other agents); undo a single step with `jj op revert OP` from `jj-tidy log`.
