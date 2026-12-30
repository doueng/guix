# Asks and replies

## Sub-features
- Open asks (`:question`, `:action`, `:review`) with stable option IDs, `:recommended`, `:details`, `:evidence`, `:revision`, `:evidence-sha`.
- Batched reply drafting, pick/answer/approve/dismiss via `/api/super/threads/<ID>/<verb>` and `varv inbox`.

## How to get to it (user POV)
- Select a thread under Stopped/Waiting on you, pick options or type a note, and click Send (or run `varv inbox pick` + `varv inbox send`).

## Driving it with varv E2E / Chrome
Run `cd projects/varv && snabb test:needs-you-e2e` and `bazel test --config=fast //projects/varv:inbox_test //projects/varv:web_test`.

## Gotchas
- Stale `:asks-version` or `:revision` must reject rather than silently approving a changed review artifact.
- Never auto-approve `:action` or `:review` asks in tests against real state; always use a throwaway `super/start!` controller.
