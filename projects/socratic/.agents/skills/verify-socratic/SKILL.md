---
name: verify-socratic
description: "Verify Socratic phone PWA and snabb/SQLite server changes against a throwaway data dir and WebKitWebDriver using behavior-level feature maps. Use before declaring any Socratic change done."
---

# Verify Socratic

Behavior-level verification for `projects/socratic`. Open only the feature file(s) in [references/features/README.md](references/features/README.md) matching your change; walk the README top to bottom for a broad sweep.

## Doctor (isolated launch)

Never touch `~/.local/share/socratic` or the live Shepherd service on port 8796. Always run against a temp `SOCRATIC_DATA` dir, random `SOCRATIC_PORT`, and `test/fake_claude.clj` (or rebuild `release/` after editing `app/` or `js/`):

```bash
bazel test --config=fast //projects/socratic/...
bazel test //projects/socratic:js_fsrs_test
```

For full phone-viewport WebKit E2E (390×844):
```bash
bazel test //projects/socratic:e2e_test
```

## Workflow

1. Match the change to one or more files in [references/features/README.md](references/features/README.md).
2. Run Doctor (and `cd projects/socratic && snabb build` whenever `app/` or `js/` changed).
3. Drive every reachable route/action plus offline/sync/error paths listed in the feature file.
4. Capture concrete evidence (HTTP JSON, IndexedDB/SQLite state, or WebKit E2E output).
5. Clean up temp dirs and throwaway servers; update the feature file in the same change if behavior shifted.
