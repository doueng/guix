---
name: verify-segel
description: "Verify segel Wayland compositor changes against a nested headless segel instance using behavior-level feature maps. Never touches the user's live segel socket or Chrome."
---

# Verify segel

Behavior-level verification for `projects/segel`. Open only the feature file(s) in [references/features/README.md](references/features/README.md) matching your change; walk the README top to bottom for a broad sweep.

## Doctor (isolated nested launch)

**Never** run `segel ctl` against the user's live `$SEGEL_SOCKET` or touch live Chrome. Always build `segel` and run inside `desktop/lib/nested_segel.clj` or `test-display`:

```bash
bazel build //projects/segel:segel
bazel test --config=fast //projects/segel/...
```

For live compositor checks, start a nested headless `segel` with its own `SEGEL_LISTEN_SOCKET` and `XDG_CONFIG_HOME` via `nested-segel/start!` (which sets `SEGEL_SOCKET` and `WAYLAND_DISPLAY` for child clients only), confirm `(segel.main/perf)` responds via `nested-segel/ctl`, and call `nested-segel/stop!` in `finally`.

## Workflow

1. Match the change to one or more files in [references/features/README.md](references/features/README.md).
2. Run Doctor (`bazel build //projects/segel:segel`) so you test the new binary.
3. Drive every reachable entry point via `nested-segel/ctl` or the matching E2E script.
4. Capture concrete evidence (`segel ctl` EDN state, `frame-state`, `window-damage`, or test output).
5. Stop the nested `segel` and remove temp dirs; update the feature file in the same change if behavior shifted.
