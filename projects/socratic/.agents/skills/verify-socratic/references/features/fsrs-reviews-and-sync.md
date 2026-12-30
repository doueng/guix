# FSRS reviews and sync

## Sub-features
- Offline FSRS-7/6 scheduling (`js/fsrs.mjs`, `app/socratic/app/fsrs.cljs`) and client IndexedDB persistence (`store.cljs`).
- Incremental bi-directional sync (`src/socratic/sync.cljc`) against SQLite (`src/socratic/db.clj`).

## How to get to it (user POV)
- Rate due flashcards (Again / Hard / Good / Easy) offline or online, see interval previews, and reload without losing review history.

## Driving it with WebKit / snabb
Run `bazel test //projects/socratic:js_fsrs_test` (node FSRS vector checks) and `bazel test --config=fast //projects/socratic/...` (`deck_property_test`, `sync_property_test`).

## Gotchas
- Verify sync idempotency when the same review log is pushed twice and check reload round-trip in `e2e_test` so IndexedDB and SQLite agree.
