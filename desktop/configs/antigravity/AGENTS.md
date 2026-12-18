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
