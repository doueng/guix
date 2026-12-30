---
name: verify-tern
description: "Verify Tern modal editor changes against an isolated headless Tern or throwaway kaj daemon using behavior-level feature maps. Use before declaring any Tern change done or for broad regression sweeps."
---

# Verify Tern

Behavior-level verification for `projects/tern`. Open only the feature file(s) in [references/features/README.md](references/features/README.md) that match the change under test; walk the README top to bottom for a broad sweep.

## Doctor (isolated launch)

Always build the current `tern` binary and run inside a throwaway `XDG_RUNTIME_DIR` / `HOME` (never touch the user's live `kaj` panes or `~/.config/tern/init.clj`):

```bash
bazel build //projects/tern:tern
bazel test --config=fast //projects/tern/...
```

For interactive TUI checks, launch `./bazel-bin/projects/tern/tern` inside an isolated throwaway `kaj` daemon (`projects/kaj/drive/kajdrive.clj`) or run `bazel test //projects/tern:tern_e2e_suite_test`.

## Workflow

1. Match the change to one or more files in [references/features/README.md](references/features/README.md).
2. Run Doctor (`bazel build //projects/tern:tern`) so you verify the freshly built binary.
3. Drive every reachable keybinding/control entry point plus cancel/error/reload paths in the feature file.
4. Capture evidence (`kaj ctl read`, control socket EDN response, or `tern_e2e_suite_test` output).
5. Clean up temp dirs and throwaway daemons, and update the feature file in the same change if behavior shifted.
