# Evaluate varv

Trace assertions, human/LLM labeling, fork/full sandbox replay, run metrics, and Pi vs `varv` comparisons. Run all `snabb` commands from `projects/varv/`.

## Trace linting, labeling & metrics

Default roots: real conversations (`~/.local/share/{bbh,varv}/conversations`) and `~/.cache/varv-eval`. Pass explicit paths to target other runs.

```sh
snabb eval:lint [ROOT...]          # assertion hits per cohort (eval/varv/traces.clj)
snabb eval:show DIR                # render one trace as Markdown
snabb eval:review [ROOT...]        # label unlabeled traces -> ~/.local/share/{bbh,varv}/eval/labels.jsonl ($VARV_EVAL_DATA)
snabb eval:judge [ROOT...]         # Claude judge using eval/judge.md ($VARV_JUDGE_MODEL, default opus)
snabb eval:agreement               # judge precision/recall/TNR vs human labels
snabb eval:tools [ROOT...]         # shell vs REPL helper share per cohort (eval/varv/tool_use.clj)
snabb eval:self [ROOT...]          # self-evaluation metrics (eval/varv/self_metrics.clj)
snabb runs:html [N] [OUT]          # HTML report of recent conversations
snabb runs:metrics [ROOT...]       # latency, tokens, cache share, cost per day/model
snabb stats                        # timeouts, restarts, workflow stats
```

## Fork & full replay

- **Fork replay (`eval/varv/fork.clj`):** Tests prompt/model/effort changes at recorded tool steps using Claude `--fork-session` + stub MCP server inside `unshare -rm` (writes `OUT/forks.jsonl`; use `--first` for unprimed steps):
  ```sh
  snabb eval:fork OUT [--n N] [--first K | --per-trace K] [--samples S] [--match RE] \
    [--model M] [--effort E] [--arm NAME=INIT|recorded]... ROOT...
  ```
- **Full replay (`eval/varv/replay.clj`, `sandbox.clj`):** Replays recorded Worker briefs end-to-end inside an `unshare -rm` overlay on `$HOME` (hides credentials and past conversations, blocks `sudo`/`herd`/`systemctl`/`segel`/`roder`/`gh`/`guix system|home`/`git push`/`jj ... push`/`make switch|home`, stubs `super-*`), then grades metrics, `wf` outcome, and blinded pairwise judge (`eval/replay-judge.md`, `$VARV_REPLAY_JUDGE_MODEL`):
  ```sh
  snabb eval:replay OUT --arm NAME=INIT... [--retry] CONVERSATION...
  ```
  Keep `OUT` outside `$HOME` (e.g. `/var/tmp/...`) and init files outside `/tmp`.

## Pi vs varv comparison

`eval/varv/compare.clj` compares profiles (`pi`, `pi-codemode`, `pi-sci`, `varv`, `varv-claude`, `varv-baseline`) across 6 tasks in `eval/varv/tasks.clj` (`monthly-reports`, `navigate-service`, `fix-module`, `rename-function`, `failure-recovery`, `slow-command`; default 3 profiles × 6 tasks × 3 reps = 54 trials).

```sh
snabb eval:graders                                             # verify fixtures fail & reference solutions pass
snabb eval:contracts /tmp/varv-contracts 3                     # scripted Pi RPC vs varv ACP contract suite (fixture-provider.ts)
snabb eval:compare /tmp/varv-live 3 [profile1,profile2,...]    # live runs ($VARV_EVAL_MODEL, $VARV_EVAL_TASKS, $VARV_EVAL_CLAUDE_MODEL, $VARV_EVAL_BASELINE_INIT)
```

Reports: [RESULTS.md](RESULTS.md), [REVIEW-2026-11-01.md](REVIEW-2026-11-01.md), [SIGNATURES.md](SIGNATURES.md).
