# Second brain

SQLite + FTS5 bookmark and save library (`data/brain.db`, gitignored `data/`) with markdown mirror (`data/brain/`), OpenRouter summarize/radar, and local HTTP UI + JSON API.

## Commands (`snabb <task>`)

| Command | Role |
| --- | --- |
| `import-chrome [FILE]` / `import-html FILE [SRC]` | Chrome (Flatpak default) / Safari or browser HTML |
| `import-x {likes\|export\|api\|linear} FILE` | X archive (`like.js`/zip), `tools/x-export.js`, X API v2, Linear text |
| `import-github FILE` | `gh api --paginate -H Accept:application/vnd.github.star+json user/starred` |
| `enrich [--limit N]` | Fetch page text once; retry transient errors (6/12/24/48 h) |
| `summarize [--limit 20]` / `import-summaries FILE` | OpenRouter summary + tags (`OPENROUTER_API_KEY` or `~/.env/open_router`) |
| `radar [--days 14] [--limit 60] [--repo DIR]` | Project ideas from recent saves + `AGENTS.md`, `projects/*/README.md`, `~/.config/second-brain/focus.md` |
| `import-proposals FILE` / `proposal-status FILE` | Sync proposals and decisions |
| `export` / `nightly` / `serve [--port 8790]` / `test` | Write markdown tree (`BRAIN.md`, `ideas/`, `maps/`, `log/`), run nightly pipeline, serve UI (`127.0.0.1`), run tests |

Imports are idempotent and archive raw inputs under `data/raw/`.

## Companion scripts (`desktop/bin/`)

- `brain {search|recent|show|topics|ideas|promote ID|sync-md [DIR]} [--json]` — query from the laptop, open a `varv` thread for an idea, or mirror markdown to `~/second-brain`.
- `second-brain-push {github|x-api [--full]|summarize|radar}` — laptop sync/LLM push jobs (`summarize` defaults to `--limit 30`).
- `second-brain-x-auth` — one-time X OAuth 2.0 setup (`~/.env/x_api`, state in `~/.local/state/second-brain-x`).

## HTTP API & config

Endpoints (loopback / `.ts.net` only; `GET` unless noted): `POST /save`, `/api/search`, `/api/recent`, `/api/item/<id>`, `/api/topics`, `/api/ideas`, `/api/pending-summaries`, `/api/radar-input`. Fetched content is untrusted data (fenced in prompts; fetcher blocks loopback/private/tailnet IPs).

| Env | Meaning | Default |
| --- | --- | --- |
| `BRAIN_DB` | SQLite DB path | `data/brain.db` |
| `BRAIN_OWNER` | Required Tailscale login header | unset |
| `BRAIN_MODEL` | OpenRouter summary model | `anthropic/claude-haiku-4.5` |
| `BRAIN_RADAR_MODEL` | OpenRouter radar model | `BRAIN_MODEL` / `anthropic/claude-sonnet-4.5` |

## Test

```sh
bazel test --config=fast //projects/second-brain/...   # or: snabb test
```
