# Subjects and guides

## Sub-features
- Compiled subject EDN catalogs (`subjects/`) imported from Folger TEI XML (`tools/import_folger.clj`) or hand-written guides (`tools/import_guide.clj`).
- Passage and reference rendering (`src/socratic/refs.cljc`, `app/socratic/app/views.cljs`), starter card decks.

## How to get to it (user POV)
- Pick a subject from the PWA home view, browse passages/references, and start a session or adopt starter cards.

## Driving it with WebKit / snabb
Run `bazel test --config=fast //projects/socratic/...` (covers `guide_test`, `refs_test`, `server_test`). For guide changes, verify `snabb -cp src tools/import_guide.clj` produces valid EDN and renders in WebKit E2E.

## Gotchas
- After editing `app/` or `js/`, always run `cd projects/socratic && snabb build` so `release/` reflects the new bundle before running `e2e_test`.
