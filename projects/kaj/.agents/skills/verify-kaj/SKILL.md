---
name: verify-kaj
description: "Verify kaj terminal multiplexer changes against an isolated throwaway kaj daemon using behavior-level feature maps. Use before declaring any kaj change done or for broad regression sweeps."
---

# Verify kaj

Behavior-level verification for `projects/kaj`. Open only the feature file(s) in [references/features/README.md](references/features/README.md) that match the change under test; walk the README top to bottom for a broad sweep.

## Doctor (isolated launch)

Never touch the user's live `$XDG_RUNTIME_DIR/kaj/kaj.sock` or `pkill kaj`. Always build and run against a fresh throwaway daemon:

```bash
bazel build //projects/kaj:kaj
RT=$(mktemp -d)
XDG_RUNTIME_DIR="$RT" HOME="$RT/home" XDG_STATE_HOME="$RT/state" \
  WAYLAND_DISPLAY="" SGTG2_SOCKET="" SEGEL_SOCKET="" \
  ./bazel-bin/projects/kaj/kaj server &
KAJ_PID=$!
KAJ_SOCKET="$RT/kaj/kaj.sock" ./bazel-bin/projects/kaj/kaj ctl status
```

Confirm `status` returns valid JSON with your new binary's `exe` path and `pid == $KAJ_PID` before driving features.

## Workflow

1. Match the change to one or more files in [references/features/README.md](references/features/README.md).
2. Run Doctor so you are testing the freshly built binary, not a stale daemon.
3. Drive every reachable entry point plus error/cancel/reload paths listed in the feature file, using `kaj ctl wait` instead of shell `sleep`.
4. Capture concrete evidence (`kaj ctl status`, `kaj ctl read`, exit codes, or `phone.frame` output).
5. Clean up: `kill "$KAJ_PID" && wait "$KAJ_PID" 2>/dev/null; rm -rf "$RT"`.
6. Update the affected feature file in the same change whenever behavior or commands shift.
