---
name: no-prose
description: "Audit unstructured agent-facing prose (AGENTS.md, skills, docs), replace enforceable rules with code/lints/tests, and prune surviving text via blinded ablation using varv eval:replay or skill-diet. Use when auditing or pruning agent prose."
disable-model-invocation: true
---

# No prose

Audit unstructured agent-facing text in scope, replace mechanically enforceable rules with executable code, types, lints, or tests, and keep only prose that proves its value under blinded ablation.

Scope defaults to the repository root or the paths the caller names.

## 1. Inventory and classify

List every agent-facing file in scope (`AGENTS.md`, `.agents/skills/**`, `desktop/pi/agent/skills/**`, `desktop/configs/antigravity/**`, workflow briefs). Record each file's byte size and total bytes before and after edits.

Classify every individual claim (not whole files) into:
- **Restates code/checks:** already enforced by types, `varv.prereview`, `varv.comments`, `test_hygiene.bb`, `skill-refs.bb`, or `monorepo-check`.
- **Mechanically enforceable:** can become a type, lint, hook (`block-sleep-hook`), or test.
- **Irreducible judgment call:** cannot be checked mechanically.

## 2. Enforce first, then delete dead prose

1. Delete claims that restate code, types, or existing checks.
2. Convert mechanically enforceable claims into real code/lints/hooks/tests whose error message names the replacement. Verify each new check fails on a real violation, then delete the replaced prose completely (never keep prose beside the check).
3. Keep operational, runtime, or security guardrails until real enforcing code exists and passes verification.
4. Shrink always-on root files (`AGENTS.md`) to concise survivors; keep task-specific guidance in on-demand skills.

If zero prose survives Step 2, stop here concisely.

## 3. Blinded ablation on surviving prose

Run surviving text through `varv eval:replay` (or `skill-diet` for single skills):

1. Pick 1–2 real tasks plus a negative-control task (to detect over-triggering or bloat).
2. Pre-register the prune rule before running (e.g., drop the larger text unless it wins on median with zero probe regressions and zero blinding leaks).
3. Compare 3 isolated arms on clean commits differing only in the text under test: **Full** (current), **Domain-only**, and **Minimal root** (zero extra skills/docs).
4. Audit raw transcripts for actual file opens vs passive prompt presence and check `blinding-leaks` (no `eval`/`judge`/`rubric`/`candidate`/`benchmark`/`experiment`/`arena` in prompts or paths).
5. Use order-swapped A/B pairwise judging (`varv.grade/judge`, counting order flips as ties) and report **intention-to-treat** totals before per-protocol slices.

## 4. Prune by the rule

Report the scorecard (medians, order flips, verbosity check, byte delta, unopened files), delete every doc or skill that fails the pre-registered rule, and convert recurring failures into tests or lints instead of new prose.
