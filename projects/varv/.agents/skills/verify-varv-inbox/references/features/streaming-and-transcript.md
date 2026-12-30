# Streaming and transcript

## Sub-features
- Live SSE stream (`ping`, `synced`, `inbox`, `patch`, `thread`, `transcript`, `changed`) updating thread state and streaming assistant text.
- Offline/online detection (`offline`/`online`/`visibilitychange`/`pageshow`), reconnect kick, and `kaj` pane frame/history/input endpoints (`/api/kaj/pane/<ID>/frame`).

## How to get to it (user POV)
- Watch a Worker stream live in a thread; lock/unlock phone or drop network and confirm the view resyncs without duplicate messages.

## Driving it with varv E2E / Chrome
Run `cd projects/varv && snabb test:reconnect-e2e` and `bazel test --config=fast //projects/varv:kaj_web_test //projects/varv:agent_page_property_test`.

## Gotchas
- Check both `visibilitychange` resume and `offline` → `online` transitions; a stale EventSource that never reconnects looks fine until a second event arrives.
- Verify reload round-trip preserves scroll/route and does not drop messages emitted while disconnected.
