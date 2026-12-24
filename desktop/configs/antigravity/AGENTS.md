# Antigravity global rules

## Jujutsu (`jj`) workspaces & changes

In any repo with `.jj`:

- **Never edit files in `default`** or describe/squash/abandon `default@`.
- Check `jj workspace list` first. If in `default`, create an isolated workspace under `.jj-workspaces/` (globally ignored via `~/.config/git/ignore`):
  ```sh
  jj workspace add --name agy-<short-slug> -r @ .jj-workspaces/agy-<short-slug>
  ```
  Run all reads, edits, and commands inside that workspace.
- **Separate `jj` changes:** `jj describe -m "..."` the working change; `jj new -m "..."` per logical unit (or `jj split`). Leave no undescribed non-empty changes.
- **When landing (on user request):** rebase the stack onto the trunk bookmark (`main`/`master`), re-verify checks, advance the bookmark to the landed tip, forget and delete the isolated workspace, and **advance `default@` onto the landed tip whenever `default@` is empty** (so the user's checkout immediately has the landed work without disturbing uncommitted edits):
  ```sh
  jj -R <repo> rebase -r 'default@ & empty() & children(::<tip>)' -d <tip>
  ```
  If `default@` is non-empty or off-line, leave it alone and report the command to take it.
- On completion without landing, report workspace name, path, change ID(s), and cleanup (`jj workspace forget <name>` + delete directory).

## Testing policy

- **No hand-written example or mock unit tests** outside four allowed categories:
  1. Pure parse / codec / boundary / overflow edge cases
  2. Static schema / config / grammar / contract invariants
  3. Thin real-boundary integration (temp dirs, temp `jj`/`git` repos, fake `/proc`, state handoffs)
  4. Minimized regression reproducers for real bugs (when not already subsumed by a property/DST/Malm check)
- **Preferred verification:** deterministic simulation testing (DST), property-based testing with reach assertions (PBT+reach), differential testing, Malm/Z3 verified cores, fuzzing, and thin live E2E against real processes.
- **No unlinked `.qnt` specs:** every `.qnt` model (outside `docs/` and `test/fixtures/`) must be wired into `checks.edn`, `bb.edn`, or a verification script.
- **No untagged `with-redefs` or `Thread/sleep` in tests:** avoid mocking internals or wall-clock sleeps; if a real boundary stub or live-daemon poll is unavoidable, document it with `; test-hygiene: ok, <reason>`.

## Token & model discipline

- **Subagent models and fan-out:** Never leave `Model: "inherit"` on read-only `research`, audit, or file-scanning subagents when running on Neon (High/Medium). Pass `Model: "flash"` (or `"Gemini Neon (Low)"` if reasoning is needed) and cap parallel fan-out at 3–4 subagents per task unless explicitly requested.
- **Stay under 200K context:** Gemini long-context pricing doubles above 200K tokens. Keep tool outputs concise (prefer targeted `grep` / line ranges over dumping whole files), and suggest `/compact` or a fresh conversation with a short handoff before crossing ~180K tokens.
- **Avoid cold-cache resumes on large threads:** After a break (>10 min) on a >150K conversation, recommend starting fresh with a concise summary or artifact link rather than re-ingesting the full uncached prefix.
