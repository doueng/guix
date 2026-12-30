# Multi-surface journeys

End-to-end phone-viewport journeys (390×844) in `bazel test //projects/socratic:e2e_test`.

## Subject → Tutor turn → Save card → Offline FSRS review → Sync reload
1. Start Socratic against a temp `SOCRATIC_DATA` dir with `fake_claude.clj` and open in WebKitWebDriver at 390×844.
2. Select a subject (`subjects-and-guides.md`), start a tutor session, submit a turn, and accept a suggested card (`tutor-session.md`).
3. Switch to the review deck, rate the card (`fsrs-reviews-and-sync.md`), reload the page, and confirm the review log and next due interval persisted in both IndexedDB and SQLite.
4. Confirm triggering optimization below `min-reviews` returns 409 cleanly (`optimiser-and-export.md`).
