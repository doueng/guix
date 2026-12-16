# Antigravity global rules

## Jujutsu (`jj`) workspaces & changes

In any repo with `.jj`:

- **Never edit `default`** or rewrite/describe/squash/abandon `default@`.
- Check `jj workspace list` first. If in `default`, create an isolated workspace under `.jj-workspaces/` (globally ignored via `~/.config/git/ignore`):
  ```sh
  jj workspace add --name agy-<short-slug> -r @ .jj-workspaces/agy-<short-slug>
  ```
  Run all reads, edits, and commands inside that workspace.
- **Separate `jj` changes:** `jj describe -m "..."` the working change; `jj new -m "..."` per logical unit (or `jj split`). Leave no undescribed non-empty changes.
- On completion, report workspace name, path, change ID(s), and cleanup (`jj workspace forget <name>` + delete directory).
