# Agent notes

M1 MacBook Air (Asahi) Guix config, internal Btrfs root.

- Desktop: segel compositor, roder input; sway is login fallback and `test-display`.
- Never commit firmware, credentials, password hashes, or backups (put private files in `local/`).
- Use `jj`, not `git`. See `make help`.
- Landing on `master` by hand (`jj bookmark set master -r <c>`): also run `(varv.super.workspace/advance! {:repo "/home/engstrand/guix" :tip "<c>" :move :always})` in the varv REPL and report any `{:kept ...}` result (`super-done!` and `checkouts bump --land` do this already).
- Pre-land gates on the laptop are fast Tier 1 only (`make check`, `make lint`, `make test`). Avoid slow `make verify` / `--config=verify` / E2E sweeps on the laptop just to land; Tier 2 runs remotely on `guix-builder` (`make ci`).
- Testing: prefer DST (`virke.sim` / `sim_dst_test`), PBT+reach (`desktop/build/pbt`), Malm/Z3 verified cores, fuzzing, and thin live E2E over hand-written example/mock unit tests (allowed only for pure parse/boundary cases, static invariants, real-boundary integration, or regression reproducers).
- Pi (`desktop/pi/agent/`): keep MCP `exposure: "codemode"` and deliberate `hidden` tools (avoid `direct`/`deferred`).
- Test desktop behavior yourself first: headless `test-display` (`docs/test-display.html`), or `roder` for real input only. Passwordless sudo rules are in `modules/engstrand/features/agent-control.scm`; `make switch` and `make system` need the user.
- Never touch the user's Chrome or segel in tests/cleanup: use your own `--user-data-dir`, your own session (`test-display` or `desktop/lib/nested_segel.clj`), kill only started pid/pgid, and never send `segel ctl` to the user's socket.
