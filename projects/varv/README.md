# varv

Babashka/`snabb` coding-agent harness (`clojure` tool over nREPL), `varv super` Claude Worker host and isolated `jj` workspace/merge-train controller, `wf` workflow engine, and Scittle/Replicant web UI (`varv.web`). Design: [docs/super-agent.md](docs/super-agent.md).

## CLI (`bin/varv`, `bin/wf`)

```sh
varv [--model PROVIDER/MODEL] [--resume ID|last] [--id ID]
varv acp [--id ID]                                         # ACP server (used by varv super host)
varv super serve | host | list [--all] | thread '{:id "T1"}' | wait '{...}' | help [CMD] | notify-test
varv inbox | web | goal | ready | queue | say | image PROMPT...
```

Interactive slash commands: `/help`, `/model`, `/port`, `/restart`, `/resume [ID|last]`, `/usage`. `utkik` (`projects/utkik`) is the primary Super-Agent Desk and inbox (`utkik inbox` in Tern; `#utkik` tab in `varv.web`), with `varv` as the Claude Worker host (`varv super serve` + `varv super host`).

## Models & config

- **Providers (`src/varv/models.clj`, default `VARV_MODEL` = `claude/claude-opus-5-6`):** `claude/...` (Claude Code over loopback MCP), `agy/...`, `openrouter/...`, `codex/...` (ChatGPT Responses API, also powers `varv image` / `image!`), and `script/PATH` (test replay).
- **Env & policy:** `config/init.clj` (stowed to `~/.config/varv/init.clj`) defines `varv.env/manifest`, `/skill:NAME` expansion, and REPL helpers (`src/varv/tools.clj`). `desktop/configs/varv/policy.edn` (`~/.config/varv/policy.edn`) sets models, projects, and worker limits.
- **Services & state:** Home services `varv-super` and `varv-host` (and system services `root-helper`, `varv-web-serve`) live in `modules/engstrand/features/varv.scm`. State resolves via `varv.sysenv/app-dir` (`~/.local/share/bbh/` while `bbh/` exists, else `~/.local/share/varv/`): `conversations/<id>/` (`messages.jsonl`, `runs.jsonl`, `prompts.jsonl`, `outputs/`, `continued-in`) and `super/super.db` (SQLite FFI from `desktop/lib/sqlite.clj`, override `VARV_SQLITE_LIB`).

## Runtime & web

- **Lifetimes:** Transcripts are append-only (`DISABLE_AUTO_COMPACT=1`); sessions roll over to a fresh conversation linked by `continued-in` at `:rollover-at-tokens` (default `140000`, `:cold-wake-minutes 55`, `:cold-wake-tokens 60000` in `src/varv/repl.clj`).
- **Heavy slots (`src/varv/heavy.clj`):** Serializes heavy builds/tests across Workers (`heavy.lock`, optional second slot `heavy-2.lock` when `MemAvailable >= VARV_HEAVY_SECOND_MIN_MB`, default `3072`; `VARV_HEAVY_TIMEOUT_S` default `7200`, `86400` in detached `job`), tries `guix-builder` first for `bazel test`/`monorepo-check`, and uses `root-helper` for cgroup memory caps.
- **Web UI (`src/varv/web/`):** Served by `varv super serve` (or standalone `varv web`) on `127.0.0.1:8766` and published over `tailscale serve` (requires `Tailscale-User-Login`). Runs ClojureScript in-browser via Scittle + Replicant (no build step; `highlights.js` checked in) with Inbox, `#utkik`, `#jj`, Term, Heavy, and Docs views.
- **Hot reload:** `varv super serve` and `varv super host` fingerprint `src/`/`bb.edn` and exit cleanly when idle so Shepherd respawns them on new code.

## Layout

`src/varv/{main,session,claude,acp,repl,tools,llm,models,delimiters,runs,inbox,web,web_assets,jj,usage,heavy,image}.clj` · `src/varv/super/` · `src/varv/web/` · `config/init.clj` · `skills/` · `principles/` · `eval/`.

## Checks

```sh
bazel test --config=fast //projects/varv/...   # fast unit/spec suite
snabb test                                     # parallel suite (VARV_TEST_JOBS)
snabb test:props                               # property tests (VARV_PROP_SEED=N)
snabb test:perf                                # ^:perf timing budgets (quiet machine)
snabb verify:quint                             # Quint specs (uses vendor/quint)
snabb perf [URL]                               # cold/warm phone load budget
snabb test/scratch-stack.bb up | env | down    # isolated live stack under $VARV_STACK
snabb runs:html [N] [OUT] | runs:metrics | stats
```

See [eval/README.md](eval/README.md) for trace linting, labeling, fork/full replay, and Pi comparisons ([eval/RESULTS.md](eval/RESULTS.md)).
