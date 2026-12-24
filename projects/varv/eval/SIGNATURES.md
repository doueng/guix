# Helper signatures experiment

## Verdict

Keep the expanded API reference in `desktop/configs/varv/init.clj`. In the final paired run, varv completed every task with fewer outer evaluations and fewer failed executions than the unchanged varv prompt. This supports improving the model-facing interface before changing the execution engine.

The experiment does not establish a general advantage over Pi/SCI. It tests one model on four small tasks.

## Change

The model-facing prompt now describes the exact argument order and return values for `sh`, `p/shell`, `fs/list-dir`, `fs/glob`, `slurp`, `spit`, `read-lines`, and `edit!`. It includes JSON parsing and explains that intermediate values must be printed or returned together.

The helper implementations and tool loop are unchanged. `test/varv/env_test.clj` executes the documented examples against the actual REPL, including nonzero process exits and both root-level and nested files.

## Method

The same four tasks and graders from the baseline were retained. Each task ran three times under each profile, with rotated order and fresh workspaces. Pi 1.3.0 and OpenRouter's `deepseek/deepseek-v4.1-flash` were used throughout.

The profiles were the old varv init snapshot, the updated varv init, and production Pi/SCI. Skill discovery and poteto-mode were disabled as in the original comparison. The baseline snapshot was saved before modifying production configuration.

## First iteration

| Profile | Passed trials | Outer evaluations | Failed outer executions |
| --- | --- | --- | --- |
| Old varv prompt | 12 of 12 | 70 | 17 |
| Signature reference | 11 of 12 | 48 | 3 |
| Pi/SCI | 12 of 12 | 58 | 8 |

The signature reference removed the observed argument-guessing failures, but one rename trial still missed the README. The trace showed that the agent enumerated files with `fs/glob` and the pattern `**/*`, then used the same incomplete enumeration for its final check.

Babashka's `**/*` pattern omits root-level files. The model therefore never saw the README. The reference example had reinforced that mistake.

## Second iteration

The reference now uses `(fs/glob "." "**" {:hidden true})`, filtered with `fs/regular-file?`. It explicitly warns that `**/*` omits root-level files and that glob results include directories. A regression test verifies the difference with root-level and nested fixtures.

The entire interleaved cohort was rerun.

| Profile | Passed trials | Outer evaluations | Failed outer executions |
| --- | --- | --- | --- |
| Old varv prompt | 12 of 12 | 70 | 16 |
| Final signature reference | 12 of 12 | 48 | 3 |
| Pi/SCI | 12 of 12 | 65 | 6 |

All three failed varv evaluations in the final run occurred while following the deliberately incorrect path in the failure-recovery task. Some contained cascading errors after the initial missing file. No helper arity failures appeared in the final varv cohort.

Both iterations recorded unchanged fingerprints for the files in their manifests. Self-review subsequently corrected the fingerprint glob to include root-level SCI source files, which those manifests had omitted. The difference between the SCI totals across the two cohorts also demonstrates model variability. No speed or cost conclusion follows from these call counts.

## Reproduce

From `desktop/build/varv`, supply an old init snapshot and a new output directory.

```sh
VARV_EVAL_BASELINE_INIT=/home/engstrand/.cache/varv-eval/signatures/baseline-init.clj \
  snabb eval:compare /tmp/varv-signatures-new 3 varv-baseline,varv,pi-sci
```

The optional third argument selects comma-separated profiles. `varv-baseline` requires `VARV_EVAL_BASELINE_INIT`. The runner copies the snapshot into each baseline trial and applies the same eval-only skill suppression to both varv arms.

## Evidence

- `~/.cache/varv-eval/signatures/baseline-init.clj` is the old production configuration.
- `~/.cache/varv-eval/signatures/run/` contains the first iteration.
- `~/.cache/varv-eval/signatures/glob-run/` contains the final iteration.
- Each run keeps its manifest, raw event logs, graded workspaces, summary, and source-stability record.

The final automated checks passed 20 harness tests with 48 assertions, four Emacs integration tests, and the cold Doom startup test. The pre-existing Emacs system-sleep warning remains.

## Attention

This experiment was self-reviewed. The prompt is longer, and its cost impact was not normalized. The small sample does not cover durable helper creation, compaction, or long coding sessions. Runtime definitions in an existing conversation are not automatically replaced when its init file changes. New or restarted REPLs load the updated reference.
