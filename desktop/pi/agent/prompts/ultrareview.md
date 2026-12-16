---
description: Deep multi-pass code review with finding, verification, and synthesis
---

Run an ultrareview for: $ARGUMENTS (if empty, auto-detect target).

## Setup
1. Read `AGENTS.md` and follow repo VCS/safety rules.
2. Reject target if it matches anything outside `[A-Za-z0-9._/:-]`.
3. Resolve diff:
   - PR number/URL: `gh pr diff <target>`
   - Ref/branch: diff against default branch (use `jj` in JJ repos)
   - Empty: check current branch for PR via `gh`, else local change diff
   - Empty diff → reply `No changes to review` and stop.
4. Write diff to `docs/engineering-discipline/reviews/.tmp/<date>-<topic>.diff` (`<date>` = `YYYY-MM-DD`; `<topic>` = `pr-<n>` or sanitized lowercase ref with `/` → `-`).
5. List touched files and run the 3-stage pipeline.

## Stage 1: Finding (10 passes = 5 roles × 2 seeds)
Parallelize via available read-only subagents/tooling or batch reads with `codemode` (`Promise.allSettled()`); if unavailable, run sequentially without skipping passes.

Roles:
- `reviewer-bug`: logic, boundaries, nulls, races, error handling
- `reviewer-security`: injection, auth, secrets, crypto, exposure
- `reviewer-performance`: complexity, sync I/O on hot paths, allocations, cache misses
- `reviewer-test-coverage`: missing/weak tests, uncovered edge cases
- `reviewer-consistency`: naming/convention drift, duplication

Seeds:
- Seed 1: fresh independent pass.
- Seed 2: edge cases and alternative paths seed 1 might miss.

Per pass: read the diff artifact and open touched files to verify. Emit only concrete findings (no style nits unless real maintenance impact): category, short label, `file:line`, severity (`Critical`/`High`/`Medium`/`Low`), confidence (`0.7–1.0`), description, one-line fix.

## Stage 2: Verification
Deduplicate findings on the same root cause; verify each against cited files; drop false positives, wrong locations, or weak evidence; scale severity to impact; raise confidence on multi-reviewer convergence; invent no new findings.

Group verified findings by severity (`Critical` → `Low`), then file:
`### [category] <short label>: <file>:<line>` with `Confidence`, `Description`, `Fix`, plus `## Verification Summary` (`Raw`, `After dedup`, `After verification`, `Dropped`). If `K=0`, emit only `## Verification Summary`.

## Stage 3: Synthesis
Write `docs/engineering-discipline/reviews/<date>-<topic>-review.md`:
- Header (`# Ultrareview Report — <target>`, Date, Pipeline)
- `## Summary` (totals by severity and category)
- `## Top Priority (5 highest)` (`[category] file:line` — severity/confidence — one-line description)
- `## Findings` by severity (`Confidence`, `Description`, `Trigger / Exploit / Impact`, `Fix`)
- `## Clean Areas` (dimensions with 0 verified findings)
- `## Verification Summary`

Reply in chat with a concise summary, top 5 findings (`file:line` + one-liner), and saved report path.

## Constraints
- Read-only except diff artifact and final report.
- No fabricated findings/paths/lines; drop or lower confidence when ambiguous. Factual, no filler.
