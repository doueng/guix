---
name: ruminate
description: "Mine past Claude Code and Antigravity transcripts for recurring corrections, friction, and uncaptured patterns outside varv vents, then apply meditate's structural-encoding and pruning filter. Use for periodic transcript and memory audits."
disable-model-invocation: true
---

# Ruminate and meditate

`varv.super.skill-review` mines `varv` vents. This skill closes the other half of the loop: mining interactive **Claude Code** and **Antigravity (`agy`)** transcripts for repeated corrections, quirks, and workflow friction that never became a vent, then routing each finding to the strongest mechanism.

## 1. Extract recent transcripts

Run the extractor into a scratch directory (never commit extracted transcripts):

```bash
snabb desktop/pi/agent/skills/ruminate/scripts/extract-transcripts.bb \
  --days 14 --batches 4 --out /tmp/ruminate-OUT
```

It reads Claude Code JSONL files (`~/.claude/projects/`) and Antigravity compact transcripts (`~/.gemini/antigravity-cli/brain/*/`) and writes per-batch summaries of user messages, corrections, and errors without dumping raw tool payloads.

## 2. Mine in parallel (read-only)

For each batch file in `/tmp/ruminate-OUT/batches/`, read (or fan out up to 3–4 fast read-only subagents) looking for:
- **User corrections:** times the user redirected the approach, style, or tool choice.
- **Repeated friction:** commands, paths, or gotchas discovered more than once.
- **Unfired or bloated skills:** skills that should have triggered or clauses ignored.
- **Stale memory/prose:** notes in `~/.claude/projects/` memory or `AGENTS.md` that contradict current code or are already enforced structurally.

Cross-check across batches. Signals seen in 2+ sessions are high confidence; one-offs are dropped unless high-impact.

## 3. Meditate: route by mechanism strength

Before writing any memory note, check the strongest mechanism that fits:

1. **Structural check/hook/tool** (lint in `varv.prereview`, `PreToolUse` hook, small helper in `desktop/bin/`) — implement or file as a follow-up and skip prose.
2. **Existing skill edit** — tighten the relevant `SKILL.md` directly.
3. **Durable memory note** — only if it passes the durability test ("would this still help a different task in six months?"). Keep notes under 50 lines, one topic per file. If maintaining a folder of markdown notes, keep its `index.md` deterministic (bare wikilinks, zero LLM prose) with:
   ```bash
   snabb desktop/pi/agent/skills/ruminate/scripts/auto-index-memory.bb <DIR>
   ```
4. **Prune** — delete stale, redundant, or low-signal notes and dead prose.

## 4. Present before editing

Report **Structural proposals**, **Skill edits**, **Memory additions/prunes**, and **Dismissed signals** (with reason). Wait for user approval before editing files, then clean up `/tmp/ruminate-OUT`.
