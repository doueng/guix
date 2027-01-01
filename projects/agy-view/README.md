# agy-view

ACP-based mobile-first web view (PWA) for the `agy` harness running on this laptop.

## What it does

- Connects directly to `agy acp --process-per-session` over stdio JSON-RPC 2.0.
- Lists all local `agy` sessions (`session/list`), loads transcripts (`session/load`), starts new sessions (`session/new`), and forks sessions (`session/fork`).
- Streams live `session/update` notifications (thoughts, tool calls, plans, assistant messages) over Server-Sent Events (`/api/events`) with heartbeat keepalive and iOS Safari reconnect/resync.
- Surfaces interactive `session/request_permission` prompts from `agy` as tap-to-approve/reject cards on your phone.
- Supports switching ACP `configOptions` (model, thinking level, mode), image attachments, and turn cancellation (`session/cancel`).
- Enforces `Tailscale-User-Login` owner verification and same-origin JSON checks on mutating endpoints.

## Local dev

```sh
cd projects/agy-view
AGY_VIEW_ALLOW_LOCALHOST=1 snabb serve
# Open http://127.0.0.1:8768
```

## Tests

```sh
cd projects/agy-view
snabb test
```

## Guix deployment

Wired via `modules/engstrand/packages/agy-view.scm` and `modules/engstrand/features/agy-view.scm` (auto-discovered):

- Home Shepherd service `agy-view` on `127.0.0.1:8768`
- System Shepherd one-shot `agy-view-serve` publishing `https://asahi-guix.tailbf68ad.ts.net:8447/` (tailnet only)
- Listed on the tailnet index (`modules/engstrand/features/tailnet-index.scm`)
