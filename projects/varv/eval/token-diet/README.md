# Token diet (T416)

Scripts behind /home/engstrand/guix/docs/archive/varv-token-diet.html.

- `scan.bb SINCE OUT.edn` reads every Claude Code transcript under ~/.claude/projects changed since SINCE. It writes one record per session: requests deduplicated by requestId with their usage, and each item added to the context (tool results by kind, the model's output, prompts, mail, images).
- `analyze.bb OUT.edn [READ-WEIGHT]` prints usage by role and by kind of token, Worker context sizes, and the rollover simulation. Usage is weighted at list price: cache read 0.05 for Opus 5.5 (pass 0.1 to check sensitivity), 1-hour cache write 2, output 5.
- `sample-usage.bb OUT [INTERVAL-S] [HOURS]` logs the subscription's 5-hour and 7-day utilization from /api/oauth/usage, for calibrating tokens against the window.
- `run-eval.bb OUT [CONVERSATION...]` replays Workers W182, W194 and W544 with eval:replay under today's init and a diet arm (`:rollover-at-tokens 150000`), with a pre-registered rule. It has not been run. It spends about 60% of one 5-hour window.
