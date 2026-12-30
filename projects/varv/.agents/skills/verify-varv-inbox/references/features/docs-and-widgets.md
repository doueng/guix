# Docs and widgets

## Sub-features
- `/api/docs` listing permanent `docs/` and `/tmp/varv-*` / evidence HTML pages.
- Dual-way interactive docs (`doc-kind="widget"`) inside opaque-origin sandboxed iframes receiving `window.varv` (`ready`, `state.get/set/subscribe` via `/api/docs/state`, owner-gated `send` via `/api/docs/send`, `download`).

## How to get to it (user POV)
- Open a doc or interactive widget from Docs or a thread link, interact with controls, and confirm state persists across reloads and actions reach the transcript.

## Driving it with varv E2E / Chrome
Run `bazel test --config=fast //projects/varv:web_test` and verify `/api/docs`, `/api/docs/state`, and `/api/docs/send` against a throwaway server.

## Gotchas
- Widget iframes run with opaque origin; `postMessage` bridge validation must reject unauthenticated or oversized (>1 MiB) state writes.
- Verify phone (390px) and laptop (1280px) widths have no horizontal overflow and sidenotes collapse inline on narrow viewports.
