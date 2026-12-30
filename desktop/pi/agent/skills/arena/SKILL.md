---
name: arena
description: "Spawn N parallel candidates across model families in isolated jj workspaces, cross-judge against a hidden rubric, pick one base, and coherently graft the strongest parts of the losers. Use for high-leverage architectural or algorithmic forks."
disable-model-invocation: true
---

# Arena

Use when a single attempt at a non-trivial design or implementation would lock in the wrong shape.

## 1. Frame

Every candidate receives the exact same prompt and shared grounding.

1. Name the artifact each candidate must produce.
2. Write a 3–6 criterion gradeable rubric for the picker and judge. **Hold the rubric back from candidates.**
3. Choose 2–3 runners across model families when judgment matters (e.g., Claude Opus + Gemini Neon), or the same model N times when generation variance dominates.
4. Give each candidate its own isolated `jj` workspace (`.jj-workspaces/arena-<SLUG>-1`, `.jj-workspaces/arena-<SLUG>-2`, ...) or `/tmp/arena-<SLUG>/candidate-<N>/` for non-code artifacts. Never let candidates share a working tree or see each other.

## 2. Fan out

Launch all N candidates in parallel. Each produces the artifact plus a short rationale naming alternatives considered and rejected. If a candidate drops out, continue with N-1 and note it.

## 3. Cross-judge

After all candidates finish, spawn one read-only judge on a different model family from the parent. Give it only the rubric and sanitized candidate paths (`candidate-1`, `candidate-2`, ... — never model names). It scores each criterion and recommends a base.

## 4. Pick and graft

Read every candidate end to end and score criterion by criterion alongside the cross-judge. Agreement confirms the base; disagreement signals bias or an ambiguous rubric.

Pick the base a future maintainer can extend most cleanly without breaking invariants. Then walk each losing candidate once for 1–2 ideas worth porting and **graft them by hand** under one coherent mental model (never paste mechanically). If candidates converge on one shape, ship the consensus without grafting. If they wildly diverge, reframe Step 1 rather than averaging.

## 5. Verify and clean up

Verify the synthesized artifact on the real surface (tests, properties, live checks), report the base, cross-judge verdict, each graft with its source, rejections, and verification output, then clean up unused arena workspaces (`jj workspace forget` + delete dirs).
