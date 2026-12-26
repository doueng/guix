# Agent notes

M1 MacBook Air (Asahi) Guix config, internal Btrfs root (segel compositor, roder input).

- Use `jj`, not `git`. See `make help`.
- Never commit firmware, credentials, password hashes, or backups (keep private files in `local/`).
- Never touch the user's live Chrome or segel in tests/cleanup (use your own `--user-data-dir`, `test-display` or `desktop/lib/nested_segel.clj`, kill only started pid/pgid, never `segel ctl` on the user's socket).
- Manual `jj bookmark set master -r <c>`: also advance `default@` via `(varv.super.workspace/advance! {:repo "/home/engstrand/guix" :tip "<c>" :move :always})`.
