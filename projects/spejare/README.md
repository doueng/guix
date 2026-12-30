# spejare

Desktop co-pilot for `segel` that annotates the screen, runs approved pointer/keyboard actions, plans multi-step goals, and exposes a stdio MCP server, gated by a Z3-verified Malm/Zig policy (`malm/spejare_gate.malm` -> `spejare-gate`) and `biogate`.

## CLI (`bin/spejare`)

```sh
bin/spejare annotate "circle the budget window" [--image shot.png] [--dry-run]
bin/spejare clear
bin/spejare control "click budget; type 42; press enter"
bin/spejare do [--approval smart|per-step|dry-run] [--privacy hybrid|local-only] [--speed default|fastest] [--max-steps N] "GOAL"
bin/spejare guide "GOAL"
bin/spejare steer "TEXT" | pause | resume | abort | status
bin/spejare voice [--asr eko|moonshine] [--mode annotate|...] [--toggle] [--snapshot]
```

Prints one EDN map to stdout and a summary to stderr (exits: `0` ok, `1` error, `2` usage, `3` refused, `4` nothing found/said). Socket: `--segel-socket` / `SEGEL_SOCKET` / live session under `$XDG_RUNTIME_DIR` / `/tmp/segel.sock`. Running `do`/`guide` listens on `--session-socket` / `SPEJARE_SESSION_SOCKET` / `$XDG_RUNTIME_DIR/spejare-session.sock`.

## Safety & policy

- **Brokered & Z3-gated:** Every front end (`control`, `do`, `guide`, `voice`, MCP) lowers to steps checked by `spejare-gate` and sent through `src/spejare/broker.clj` over `segel`'s agent seat (not `roder`).
- **Approval & preemption:** Live control sessions (120 s max) require `biogate` (`cua_live_control`), plus per-action approval for submits/deletes/payments/credentials (`risk.clj` + OCR screen check). Any human key/click/touch immediately reclaims the seat; stale window frame hashes abort/replan. (`--allow-test-cap` works only against an explicit non-session `--segel-socket`.)
- **App & privacy boundaries (`apps.clj`):** Private windows (password managers, polkit, pinentry, biogate, greeter) are stripped from titles and block pixel tiers. Terminals and private/system windows are off-limits to `do`/MCP; code editors require per-step approval.

## Perception tiers & MCP

| Tier | Trigger | Input |
| --- | --- | --- |
| `local` | coordinates, cursor ("this"), unambiguous window name, fallback | window names |
| `jev` | `TYPESAFE_API_KEY` / `~/.env/jev` (no `--image`; order-checked twice) | window names |
| `ocr` | `tesseract` on `PATH` or `SPEJARE_OCR_BIN` | cropped PPM (local) |
| `local-vlm` | `SPEJARE_LOCAL_VLM_URL` (loopback only; `SPEJARE_LOCAL_VLM_MODEL`, default `gemma-4-E2B-it`; also used as second-opinion risk check) | cropped PNG (local) |
| `d1` | `OPENROUTER_API_KEY` / `~/.env/open_router` (`SPEJARE_D1_MODEL` -> `SPEJARE_D1_ESCALATE_MODEL`, default `liquid/d1.3` -> `liquid/d1.3-ultra`) | cropped PNG |

- **MCP (`bin/spejare-mcp`):** stdio JSON-RPC 2.0 tools `look`, `annotate`, `clear`, `click`, `type`, `press`, `screenshot` (requires `SPEJARE_MCP_ALLOW_SCREENSHOT=1`).
- **Config/env:** `~/.config/spejare/prefs.edn` (`:approval`, `:privacy`, `:speed`, `:max-steps`, `:planner-model`, `:planner-endpoint`, `:custom-instructions`, `:speak?`), `SPEJARE_*` overrides (`SPEJARE_GATE_BIN`, `SPEJARE_MOONSHINE_BIN`, `SPEJARE_SPEAK=0`), `VIRKE_FACTS_DISABLE=1`.

## Build & test

```sh
bazel build //projects/spejare:spejare_gate
bazel test --config=fast //projects/spejare/...   # Malm proofs + simulated-desktop property tests
bazel test //projects/spejare:e2e_test            # manual: bin/spejare on throwaway segel (needs sway, foot)
zig build && snabb test/run.clj                   # direct build + property tests (SPEJARE_PROP_SEED=N)
```
