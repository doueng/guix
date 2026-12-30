---
name: verify-varv-inbox
description: "Verify varv Inbox web, phone, and TUI surfaces against a throwaway super-agent controller and headless Chrome using behavior-level feature maps. Use before declaring any varv UI/web/inbox change done."
---

# Verify varv Inbox

Behavior-level verification for `projects/varv` web, phone, and Inbox surfaces (`src/varv/web.clj`, `src/varv/web/app.cljs`, `src/varv/inbox.clj`). Open only the feature file(s) in [references/features/README.md](references/features/README.md) matching your change; walk the README top to bottom for a broad sweep.

## Doctor (isolated launch)

Never point tests at `~/.local/share/bbh`, `~/.local/state/bbh`, or the user's live Chrome profile. Always start a throwaway controller and http-kit server on a random port (see `projects/varv/test/varv/inbox_keys_e2e.clj`) and use a fresh Chrome `--user-data-dir`:

```bash
bazel test --config=fast //projects/varv:web_test //projects/varv:inbox_test //projects/varv:kaj_web_test
```

For full headless Chrome E2E on laptop & phone viewports:
```bash
cd projects/varv && snabb test:inbox-keys-e2e && snabb test:laptop-e2e && snabb test:phone-look-e2e
```

## Workflow

1. Match the change to one or more files in [references/features/README.md](references/features/README.md).
2. Run Doctor so you verify a fresh throwaway controller and current `web/` assets.
3. Drive every reachable entry point plus cancel/offline/reconnect paths listed in the feature file.
4. Capture evidence (DOM assertions, HTTP/SSE payloads, or screenshots via `VARV_E2E_SHOTS`).
5. Clean up temp dirs and throwaway Chrome processes, and update the feature file in the same change if behavior shifted.
