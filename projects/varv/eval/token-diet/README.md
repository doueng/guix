# Token diet

Scripts behind [docs/archive/varv-token-diet.html](../../../../docs/archive/varv-token-diet.html).

- `scan.bb SINCE OUT.edn` — reads Claude Code transcripts under `~/.claude/projects` modified since `SINCE` and writes per-session deduplicated usage + context items.
- `analyze.bb OUT.edn [READ-WEIGHT]` — prints list-price-weighted usage by role/token kind, Worker context sizes, and rollover simulation (default cache-read weight `0.05`).
- `sample-usage.bb OUT [INTERVAL-S] [HOURS]` — logs 5-hour and 7-day `/api/oauth/usage` utilization.
- `run-eval.bb OUT [CONVERSATION...]` — replays Workers (default `W182`, `W194`, `W544` from `~/.local/share/bbh/conversations/`) via `eval:replay` comparing current init vs `:rollover-at-tokens 150000`.
