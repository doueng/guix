# Optimiser and export

## Sub-features
- `fsrs-rs` WASM parameter fitting (`js/optimise.mjs`, `src/socratic/optimiser.clj`) gated on `min-reviews` (returns HTTP 409 when fewer than 2 reviews exist).
- Manual card creation and editing (`:new-card` action in `app/socratic/app/core.cljs`).

## How to get to it (user POV)
- Create/edit a custom flashcard from the deck view; trigger FSRS parameter optimization once enough reviews exist.

## Driving it with WebKit / snabb
Run `bazel test --config=fast //projects/socratic/...` (`server_test` checks the 409 `< 2 reviews` guard and optimiser endpoints) and `bazel test //projects/socratic:e2e_test`.

## Gotchas
- Test both the `< 2 reviews` error path (HTTP 409) and a valid optimization run; a broken WASM asset only surfaces when the optimiser is actually invoked.
