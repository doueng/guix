# Tutor session

## Sub-features
- Create session, send turns (`POST /api/sessions/<ID>/turn`), stream/append messages, and adopt or dismiss tutor-generated flashcards.
- `claude -p --tools "" --strict-mcp-config --setting-sources ""` invocation (`src/socratic/claude.clj`).

## How to get to it (user POV)
- Open a subject, type a response in the tutor chat, receive a Socratic follow-up question plus optional card suggestions, and save or discard cards.

## Driving it with WebKit / snabb
Run `bazel test --config=fast //projects/socratic/...` (`tutor_test`, `server_test`) and `bazel test //projects/socratic:e2e_test` (uses `test/fake_claude.clj` so no live Claude quota is spent).

## Gotchas
- Replicant leaves a controlled input alone when its rendered value did not change (`app/socratic/app/core.cljs`); verify the input clears on submit.
- Always assert `--tools ""` stays present in `src/socratic/claude.clj` so the tutor never gets filesystem/shell tools.
