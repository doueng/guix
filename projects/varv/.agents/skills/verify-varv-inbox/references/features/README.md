# varv Inbox feature map

Sweep order for broad regressions (or open only the file matching your change):

1. [thread-list-and-keys](thread-list-and-keys.md): Inbox groupings, `j`/`k`/`?`/`Esc` keyboard navigation, hash routing.
2. [asks-and-replies](asks-and-replies.md): question/action/review asks, batched replies, approve/dismiss, stale revision guards.
3. [streaming-and-transcript](streaming-and-transcript.md): SSE events (`ping`, `synced`, `inbox`, `patch`, `thread`, `transcript`), offline/online reconnect.
4. [docs-and-widgets](docs-and-widgets.md): `/api/docs`, dual-way `window.varv` sandboxed iframe bridge (`state`, `send`, `download`).
5. [multi-surface-journeys](multi-surface-journeys.md): multi-thread isolation, phone viewport + offline reconnect + keyboard/composer coexistence.

## Entry contract

Every feature file uses the same four H2 headings:
1. `Sub-features`
2. `How to get to it (user POV)`
3. `Driving it with varv E2E / Chrome`
4. `Gotchas`
