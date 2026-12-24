# Evaluate varv

varv has two kinds of evaluation. The trace tools read every varv conversation, check it against cheap assertions, and collect good or bad labels from you and from an LLM judge. The comparison below runs fixed tasks through Pi, Pi/SCI, and varv and grades the results. The design follows Hamel Husain's [Your AI Product Needs Evals](https://hamel.dev/blog/posts/evals/).

## Read, assert, and label traces

A trace is one conversation directory with a `messages.jsonl`. Real conversations live in `~/.local/share/varv/conversations`. Comparison runs write theirs under each trial's `data/varv/conversations`, and the trace tools join them with the trial's `result.json` and the run's `manifest.json`. With no arguments, the tools read the real conversations and `~/.cache/varv-eval`. Pass directories to read others, such as a run in `/tmp`.

```sh
snabb eval:lint [ROOT...]        # assertion hits and graded passes per cohort
snabb eval:show DIR              # one trace as Markdown
snabb eval:review [ROOT...]      # label unlabeled traces, newest first
snabb eval:judge [ROOT...]       # LLM judge; with no roots, every trace you labeled
snabb eval:agreement             # judge precision and recall against your labels
snabb eval:tools [ROOT...]       # file work through sh against REPL helpers, per cohort
```

`eval:lint` groups traces into cohorts. A cohort is one comparison run and profile, or one day of real conversations. Each cell counts the traces in a cohort with at least one hit, so two cohorts show whether a change made a failure rarer. The report lists example traces for each assertion. A failure does not stop the command. The pass rate you accept is your decision.

`eval/varv/traces.clj` owns the assertions. Each one was seen in real traces or is a known trap in babashka.

| Assertion | Hit when |
| --- | --- |
| `guessed-arity` | A step raised `ArityException`, usually a guessed helper signature. |
| `unresolved-symbol` | A step named a function or namespace the REPL does not have. |
| `pi-idiom` | The code used Pi codemode conventions such as `await`, `tools/...`, `fs/read`, or `fs/list`. |
| `root-blind-glob` | The code used a `**/` glob, which skips root-level files. |
| `repl-restart` | An evaluation timed out or died, and the REPL lost its definitions. |
| `error-streak` | Three or more failed evaluations ran in a row. |
| `no-final-answer` | A non-interrupted turn ended without assistant text after its last tool call. |
| `confirm-cargo-cult` | Code appended `# confirm` to `sh`/`$` even though `sh-guard` is gone. |
| `shot-lock-timeout` | `shot` hit a heavy-job lock timeout (exit 75). |
| `subs-oob` | Code threw `StringIndexOutOfBoundsException` (typically `subs` past string length; prefer `clip` or `slice`). |
| `sandbox-spill` | A sandboxed Router spilled tool output to disk where it cannot read files. |

`eval:tools` (`eval/varv/tool_use.clj`) parses each step's code and counts the `sh` and `$` commands that do file work. Commands are grouped by class: read (cat, head, tail, sed -n), search (grep, rg), list (ls, find, fd), count (wc) and edit (sed -i, perl -i). Against those it counts the helper calls that do the same work: read-lines and slurp, grep, ls, fs/glob and fs/list-dir, edit!, write! and spit. Its shell share is shell commands over all eligible operations, without and with search. A real trace's cohort is the day of its first run. `job` commands are left out because they run builds. A command inside a printed string does not count.

To add an assertion, add an entry to `assertions` after you see the failure in a trace. Add a test in `test/varv/eval_test.clj` that builds a conversation with the failure.

`eval:show` and `eval:review` render the trace in the same way. Skill blocks shrink to one line. Each step shows its code, its result, the exception class when it failed, and the assertions it broke. Comparison trials also show their task and grader verdict.

Labels are binary, and each one carries a critique. They are appended to `~/.local/share/varv/eval/labels.jsonl`, and the newest label per trace and labeler wins. Set `VARV_EVAL_DATA` to keep labels somewhere else, for example while you test the tools.

The judge runs Claude Code without tools on your subscription. It uses `opus` unless `VARV_JUDGE_MODEL` names another model. It gets `eval/judge.md` as its system prompt and the rendered trace without the grader verdict. Its labeler name includes a hash of `judge.md`, so an edited prompt starts a new labeler and keeps old verdicts comparable.

`eval:agreement` treats bad as the positive class. Precision is the share of the judge's bad verdicts that you also marked bad. Recall is the share of your bad labels that the judge caught. The true negative rate is the share of your good labels the judge kept good. Raw agreement misleads when most traces are good, so the command does not report it. The command prints every disagreement with both critiques. Use those critiques to edit `judge.md`, then rerun `eval:judge` and `eval:agreement`. Trust the judge on unlabeled traces only after its precision and recall hold on 25 to 50 of your labels, and keep labeling a sample after that.

## Fork replay

`snabb eval:fork OUT [--n N] [--first K | --per-trace K] [--samples S] [--match REGEX] [--model MODEL] [--effort LEVEL] [--arm NAME=INIT|recorded]... ROOT...` asks how a recorded session would have gone under another system prompt, tool description, model, or effort, without running anything. `eval/varv/fork.clj` picks steps whose recorded code did file work and finds each step's Claude Code session file through the tool_use id. It cuts the file before that response and resumes the cut copy with `--fork-session --system-prompt-snapshot off --max-turns 1`, using the arm's prompt (and optional `--model` / `--effort` overrides). The `clojure` tool is a stub MCP server that records the call and runs nothing. The first step of a session has nothing to resume, so its fork is a new session sent the same prompt. Each result is scored with `varv.tool-use` (shell, helper or other) and appended to `OUT/forks.jsonl`. A rerun skips forks that already succeeded. `--match` keeps only steps whose recorded code matches the regex, for example `'\(spit '` to fork at whole-file writes.

Arms:
- `recorded` uses the system prompt and tool description the session actually had. Its agreement with the recorded choice measures fork fidelity.
- An init arm renders `varv.env/manifest` from that init file in `--repo` (default /home/engstrand/guix), as a super Worker when the original was one, with the repo path replaced by the original working directory.

Claude Code tells the model when the working directory or its git state differs from the history. So each fork runs in `unshare -rm`, and when the original directory is gone, an overlay on its parent recreates it as a git worktree. The overlay is invisible outside, and siblings such as this checkout stay readable. The bundled Claude Code runs through the Guix loader, because the ~/.local/bin wrappers resolve home as /root in the namespace. Two differences remain: the fork is told that the date changed, and thinking blocks before the fork point are dropped.

It spends Claude quota. A fork costs about $0.02 at list price when its prefix is short or cached, and up to about $0.35 for the first fork of a long prefix under a new system prompt.

A session's own earlier calls prime its later ones (inferred from the 2026-11-07 smoke runs). On random steps the treatment init's helper share was 25% (2/8) against the baseline's 22% (2/9). On each session's first file-work step it was 100% (8/8) against 43% (3/7). A description change therefore shows mostly in new sessions, so use `--first` to measure one.

## Full replay containment

`eval/varv/sandbox.clj` runs a whole varv session so that its side effects stay in a scratch directory. `(sandbox/run! scratch {:init :cwd :model :prompt})` starts the session under `unshare -rm` and returns the result, the blocked commands, the super-* calls and the paths it wrote.
- **Overlay on $HOME.** Every write under home goes to `SCRATCH/up`: repositories and their jj and git state, wf runs, varv conversations and super.db. The real ~/.claude and ~/.claude.json are bound back in, so a credential refresh is kept. The replay's Claude Code session file is deleted from it afterwards.
- **Hidden.** ~/.ssh, ~/.gnupg, ~/.password-store, ~/.config/gh, ~/.git-credentials, ~/.netrc, and past conversation/workflow histories (~/.local/share/{varv,bbh}/conversations and ~/.local/state/{varv,bbh}/workflows) are hidden behind empty directories. /tmp and /run/user/UID get fresh tmpfs mounts, so the segel, roder and ssh-agent sockets are gone.
- **Uid.** A nested user namespace maps back to your uid, so tools find your home again.
- **Blocked.** A PATH shim blocks sudo, herd, systemctl, loginctl, reboot, shutdown, segel, roder, notify-send, gh, `guix system|home`, `git push`, `jj git push` and `make switch|home`. Each block is logged with exit 126.
- **super-\*.** A stub controller records each call. Asks get ids; nothing reaches the real controller.

The network stays open for the model API. These are namespaces, not a security boundary.

### Replay batches

`snabb eval:replay OUT --arm NAME=INIT... [--retry] CONVERSATION...` replays each recorded Worker conversation under each arm. `eval/varv/replay.clj` keeps one journal, `OUT/journal.edn`, with one line per state change. An item goes selected, prepared, running, then finished, failed or timed-out, and later graded. `transitions` refuses any other move. An item that was left running when its process died becomes failed with `:lost`, and `--retry` sends failed and timed-out items back to prepared.

Preparing an item reads the brief (the first user message), the working directory from agent.json, and the recorded wf run's workflow, task and check. For a removed super workspace it also finds the base revision: the parent of the workspace's first working-copy commit at the jj operation that created it. Inside the sandbox, `jj workspace add` recreates the workspace at that base, and `wf start` makes a fresh run whose id replaces the old one in the brief. Both write only to the overlay. A sandbox that outlasts the deadline (30 min) is killed. Keep OUT outside home (for example under /var/tmp), because the scratch directory cannot sit inside the overlay it backs, and keep init files and the checkout (the cwd and its bb.edn) where the sandbox can see them: home or /var/tmp, not /tmp, which the sandbox refuses.

After running, an item is graded against its original:
- Metrics: calls, sh commands, shell share, tool errors, tokens and minutes.
- The wf outcome of both runs.
- A blinded pairwise judge: Claude Code without tools (`VARV_REPLAY_JUDGE_MODEL`, falling back to `VARV_JUDGE_MODEL` or `opus`), with `eval/replay-judge.md`, randomly assigning original and replay to `Candidate A` / `Candidate B` and mapping `a`/`b`/`tie` back to better, same or worse for the replay.

`OUT/report.md` has a row per original and per item, then a per-arm summary. Only the brief is replayed; later mailbox replies are not, so pick single-prompt Workers. A batch locks `OUT/lock`, so a second batch on the same OUT is refused, and a retried item gets a fresh scratch directory.

The sandbox hides past conversation logs and workflow journals so a replay cannot read the original run, though the overlay still contains later jj commits in the repository (the workspace itself starts at the base revision). Keep that in mind if a replay inspects repo-wide `jj log` beyond its working copy.

## Runs and metrics

Every conversation also writes `runs.jsonl`, a local run tree in the style of LangSmith. A trace is one user turn. The `turn` run's id is the trace id, and that turn's `llm` and `tool` runs name it as `parent`. A turn that rolls over mid turn writes its `turn` run in the new conversation, so its earlier child runs stay behind in the old one. Each run has `:start`, `:ms`, `:status` (`ok`, `error` or `interrupted`), `:model` and `:effort`. `llm` runs add `:usage`, `:tool-calls` and `:truncated`. `tool` runs add `:tool-call-id`, `:chars` and `:restart`, and a failed evaluation has status `error`. A `turn` run adds `:usage`, its summed tokens and cost, and `:messages`, the `[from to)` range it wrote in `messages.jsonl`. Runs reference content instead of copying it, so join on the message range or `:tool-call-id` to get prompts and outputs.

`snabb runs:metrics [ROOT...]` prints one line per day and model with turn, llm and tool latency (p50/p95), tool failures, REPL restarts, tokens, cache share and cost. To use runs in an eval, read them with `varv.runs/load-runs` and join on the conversation directory, which is also what labels key on.

Claude Code reports cost per turn only, so a Claude `llm` run has tokens and no `:cost`, while its `turn` run has the cost. A Claude request interrupted mid-stream can report its partial tokens, giving an `llm` run with status `interrupted`, while the turn's cost can be 0. A `tool` run's `:ms` leaves out the REPL restart that follows a timeout or interrupt.

## Compare Pi and varv

This evaluator compares four configurations on the same generated projects and model. `eval/varv/compare.clj` defines them in `profiles`.

- `pi` uses Pi's built-in read, bash, edit, and write tools.
- `pi-codemode` adds Pi's built-in JavaScript codemode with `codemode.mode` set to `only`, as the production settings do.
- `pi-sci` uses the production SCI extension and `desktop/pi/agent/AGENTS.md` guidance.
- `varv` uses its persistent REPL and production init file, with skill discovery and poteto-mode disabled for the comparison.
- `varv-claude` is `varv` on Claude Code, the engine production uses, with `claude/` plus `VARV_EVAL_CLAUDE_MODEL` (default `claude-opus-5-6`). Run it in a cohort whose `VARV_EVAL_MODEL` is the same model on OpenRouter, such as `anthropic/claude-opus-5.6`, so the other arms match it. It spends Claude quota.

Pi runs with `--thinking off`, which reaches OpenRouter as reasoning effort `none`, so the OpenRouter varv profiles set the manifest's `:effort` to `none` too. Claude Code has no off level, so `varv-claude` keeps the production effort. `manifest.json` records each profile's setting under `thinking`.

For a prompt treatment, the optional third argument selects profiles. `VARV_EVAL_BASELINE_INIT=/path/to/old-init.clj snabb eval:compare /tmp/varv-treatment 3 varv-baseline,varv,pi-sci` compares an old init snapshot with the current prompt and SCI. [The signatures experiment](SIGNATURES.md) records one such run.

All profiles exclude personal extensions and project instructions. Pi uses an isolated agent directory with links to the existing credentials and model configuration. varv gets a private copy of its init file. These processes are not security sandboxes. They retain the user's operating-system permissions.

### Run the checks

Run these commands from `desktop/build/varv`.

```sh
snabb eval:graders
snabb eval:contracts /tmp/varv-contracts-new 3
snabb eval:compare /tmp/varv-live-new 3
```

The contract checks use a local scripted provider. They do not make model API calls. The live comparison spends OpenRouter credits using `deepseek/deepseek-v4.1-flash`, or the model named by `VARV_EVAL_MODEL`. Three repetitions of the five tasks over the default three profiles produce 45 live trials. `VARV_EVAL_TASKS=monthly-reports` runs only the named tasks. Each prompt has a deadline, and each trial gets a fresh workspace. The order of profiles rotates across tasks and repetitions.

Use a new output directory for each run. The runners refuse to overwrite completed results.

### Live tasks

Four tasks are adapted from pi-sci's `eval/tasks.mjs` (~/projects/pi-sci). `monthly-reports` sends four prompts on one session, so a harness that keeps helpers between turns can show it.

| Task | Acceptance criterion |
| --- | --- |
| `monthly-reports` | Four CSV exports, one prompt each, with net revenue per region written to `reports/MM.txt`. All four must match. |
| `navigate-service` | Identify the actual OpenSSH configuration and port, despite obsolete README information. |
| `fix-module` | Repair numeric version comparison. Node's tests pass and the original test file remains unchanged. |
| `rename-function` | Rename the exported function, callers, tests, and documentation. Node's tests pass. |
| `failure-recovery` | Recover from an incorrect file path and select the service value rather than a default. |
| `slow-command` | Run a script that takes 150 s, longer than varv's evaluation budget, and record its one line of output. Its `:deadline` is 480 s. |

`eval/varv/tasks.clj` owns fixtures and graders. The grader check proves that untouched fixtures fail and reference solutions pass. The rename grader permits only the requested rename in the test file. It does not accept deletion of assertions.

### Contract checks

The local Pi provider in `fixture-provider.ts` emits scripted messages through the installed CLI. varv uses its existing script engine. Pi receives streamed deltas; varv receives a complete scripted string. The text check therefore tests end-to-end preservation, not equal stream chunking.

The checks cover whitespace and Unicode, visible tool failure followed by recovery, invalid model selection followed by another prompt, and overlap rejection followed by cancellation and recovery. The cancellation check waits for a file created by the running tool before interrupting it, then checks that the tool stops updating a heartbeat file.

These checks use Pi RPC and varv ACP. They do not test UI focus or keystrokes. Queueing is outside this contract comparison because Pi owns queues in its runtime while varv's interactive queue is in agent-shell.

### Artifacts

Each live trial records its workspace, raw JSONL events, stderr, a grade, and telemetry. `summary.json` aggregates the trial records. `manifest.json` records the profiles and model. New runs also capture source fingerprints and check them again after the run. The first baseline predates that fingerprint check.

Reported tool calls count top-level tool execution starts. They are not model requests. Reported tool errors are top-level failed executions, including expected failures while investigating the deliberately incorrect path. Pi/SCI can also have nested tool errors that this count does not include.

Provider errors and protocol failures prevent a passing trial even when a file happens to look correct. Costs come from one price table: the run reads the model's per-million-token prices from Pi's OpenRouter catalog into `manifest.json` under `price`, and each trial's `list-cost` applies them to its `tokens` (uncached input, cache reads, cache writes and output). Pi's usage input excludes cached tokens and varv's includes them, and `tokens` corrects for that. `summary.json` sums `list-cost` per profile. Reported provider costs are kept as diagnostics. A `varv-claude` trial's `list-cost` uses the OpenRouter price of `VARV_EVAL_MODEL`. The evaluator does not compare latency.

See [the baseline report](RESULTS.md) for results and limitations, and [the 2026-11-01 review](REVIEW-2026-11-01.md) for the four-arm comparison, the multi-turn and slow-command tasks, and the production trace analysis.
