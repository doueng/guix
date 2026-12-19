---
name: test-eval
description: "Evaluate how the post-unit-test verification policy is performing across ~/guix and ~/projects against the 2026-12-19 baseline. Use when asked to evaluate testing, check whether pruning unit tests worked, or run the monthly testing retrospective."
disable-model-invocation: true
---

# Test Policy Eval

Measure whether replacing hand-written/mocked unit tests with Malm/Z3, `virke.sim` DST, PBT+reach, differential oracles, fuzzing, and thin E2E reduced churn and caught more real bugs without increasing live escapes.

## 1. Run the collector

```sh
snabb ~/guix/desktop/pi/agent/skills/test-eval/scripts/eval.bb report
```

Pass `--since YYYY-MM-DD` to override the window (defaults to baseline date `2026-12-19`), `--repos guix,varv,...` to narrow scope, or `--edn` for raw structured data. The baseline snapshot lives in [references/baseline-2026-12-19.edn](references/baseline-2026-12-19.edn).

## 2. Inspect ambiguous evidence

Automated classification of `jj log` fix commits is a starting filter, not truth:

1. For every `:unclear` or `:live-ops` fix commit listed by `eval.bb`, run `jj -R <repo> show --stat <change-id>` to confirm **what caught the bug** (live usage, `obs`, PBT/DST, Bombadil, netem, Malm/Z3, differential oracle, or unit test) and **whether a pruned unit test would realistically have caught it**.
2. For every file under `:suspect-unit` in `:new-test-files`, read it and check whether it fits one of the 4 allowed small-test categories (shrunk repro corpse, physical/ABI/safety contract, diagnostic/external-parser data table, or in-process PBT/DST/diff) or represents **policy creep**.
3. Check `obs crashes --since 30d` and `varv` thread history for live incidents that never produced a commit yet.

## 3. Score against the decision rubric

| Dimension | Healthy | Watch / Fix | Rollback Signal |
|---|---|---|---|
| **Live escapes** | Flat or down vs prior month; none in pruned modules | Escape in a seam missing DST/fuzz/E2E → add the independent oracle | Repeated regressions in pruned pure logic that no other layer catches |
| **Adversarial catch share** | PBT/DST/Bombadil/fuzz/Malm/diff catch bugs proactively | 0 adversarial catches over 30d → audit generators, reach claims, and fuzzing | — |
| **Test churn** | Test-touch % and top-file churn down vs baseline | Single file >20% of repo commits → migrate to DST/PBT | — |
| **Policy compliance** | 0 untagged `with-redefs`/`Thread/sleep`, 0 unlinked `.qnt`, 0 `:suspect-unit` creep | Creep in a repo without a mechanical ratchet → add ratchet to its `check.sh` | — |
| **Stack strength** | `std.debug.assert`, `std.testing.fuzz`, `reached!`, `.malm` flat or rising | `std.testing.fuzz` still 0 across Zig parsers | — |

## 4. Report

Output: (1) headline verdict (`KEEP & TIGHTEN` / `ADJUST` / `ROLLBACK PARTIAL`), (2) metric delta table vs `2026-12-19`, (3) verified bug-discovery attribution table, (4) policy-creep violations with file paths, and (5) ranked concrete next actions (never default to adding mocked unit tests — prefer closing the missing independent oracle or adding a mechanical lint ratchet).
