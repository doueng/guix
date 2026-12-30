# Socratic

Phone PWA (ClojureScript + Replicant) and `snabb`/SQLite server for Socratic tutoring (`claude -p`, no tools) and FSRS-7/6 flashcards (`ts-fsrs` offline + `fsrs-rs` WASM fitter). Design: `docs/design.html`.

## Build, run & test

```sh
snabb build                                         # builds committed release/ bundle (run after editing app/ or js/)
snabb serve                                         # http://127.0.0.1:8796 (data in ./data)
bazel test --config=fast //projects/socratic/...    # or: snabb test
bazel test //projects/socratic:e2e_test             # WebKit E2E (or: snabb e2e)
bazel test //projects/socratic:js_fsrs_test         # node FSRS vector checks
```

Guix Home (`modules/engstrand/packages/socratic.scm`, `features/socratic.scm`) runs the `socratic` Shepherd service on `127.0.0.1:8796` (`~/.local/share/socratic`) and publishes it on the tailnet at `https://asahi-guix.tailbf68ad.ts.net:8445/`.

## Env & subjects

- **Env:** `SOCRATIC_PORT`, `SOCRATIC_DATA`, `SOCRATIC_STATIC`, `SOCRATIC_SUBJECTS`, `SOCRATIC_NODE`, `SOCRATIC_OPTIMISE`, `SOCRATIC_CLAUDE`, `SOCRATIC_CLAUDE_MODEL` (default `sonnet`), `SOCRATIC_OWNER`, `SOCRATIC_SQLITE_LIB`.
- **Subjects (`subjects/`):** Compiled EDN from Folger TEI XML (`snabb tools/import_folger.clj XML OUT.edn META.edn`) or hand-written guides (`snabb -cp src tools/import_guide.clj IN.guide META.edn OUT.edn`).
- **Layout:** `src/socratic/` (server/tutor/sync/db), `app/socratic/app/` (PWA), `js/{fsrs,optimise}.mjs`, `test/`. Credits: `NOTICE.md`.
