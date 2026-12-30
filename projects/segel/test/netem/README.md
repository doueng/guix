# segel-netem

Hegel (`hegeltest`) property and regression tests for `segel` under network impairment (`unshare -rn`), verifying liveness, `< 1 s` clean-path `segel ctl` & frame callbacks, post-heal convergence, and bounded RSS/fds.

## Run

```sh
snabb run.bb self-test                                # every property (2 cases) + all repros
snabb run.bb --cases 40 -k ipc                        # targeted property run
snabb run.bb -k test_repro                            # saved regressions only (~20 s)
snabb run.bb repro repros/ipc-idle-lockout.json --times 5
```

Options: `--backend auto|shaper|kernel`, `--cases N`, `--out DIR` (default `$SEGEL_NETEM_OUT` / `/tmp/segel-netem-out`), `-k EXPR`. `SEGEL_BIN` overrides the default `<monorepo>/bazel-bin/projects/segel/segel_soft` (built on demand via `bazel build //projects/segel:segel_soft`). Also exercised by `//projects/segel:segel_hw_chrome_e2e_test`. First run creates a `uv` venv in `$XDG_CACHE_HOME/segel-netem`.

## Backends & files

- **Backends:** `shaper` (default userspace byte-stream shaper supporting `SCM_RIGHTS` fds for Wayland + IPC) and `kernel` (`tc qdisc netem` over TCP for IPC when `CONFIG_NET_SCH_NETEM` is available).
- **Files:** `run.bb`, `test_segel_netem.py`, `repros/*.json`, `segel_netem/{actions,relay,repro,segel,shaper,wire}.py`.
