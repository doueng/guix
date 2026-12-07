# Antigravity global rules

## Jujutsu (`jj`) workspaces and changes

In any repository using `jj` (`.jj` present at the repository root):

- **Never edit the `default` `jj` workspace directly** and never rewrite, describe, squash, or abandon `default@`.
- Before editing files, check which `jj` workspace you are in (`jj workspace list` / current root). If you are in the `default` workspace, create a dedicated workspace inside the repository under `.jj-workspaces/` (globally ignored via `~/.config/git/ignore`, so `default@` will not snapshot it):
  ```sh
  jj workspace add --name agy-<short-slug> -r @ .jj-workspaces/agy-<short-slug>
  ```
  Do all file reads/edits of your working changes and all commands inside that workspace directory.
- **Use separate `jj` changes for your work:**
  - Describe the workspace's working-copy change (`jj describe -m "..."`) with a clear summary.
  - Start a new change (`jj new -m "..."`) before beginning each distinct logical unit of work, or `jj split` if edits mix unrelated concerns.
  - Do not leave undescribed non-empty changes behind when finishing.
- When you finish, report the `jj` workspace name, workspace path, and change ID(s) so the user can review, rebase, or squash them (and clean up with `jj workspace forget <name>` and removing the workspace directory).
