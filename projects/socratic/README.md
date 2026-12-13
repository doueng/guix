# Socratic

A phone app that teaches by asking. A tutor session runs Jane Street's
socratic-tutor method over a text, cites the text by line, and turns what you
grasp or miss into flashcards; the cards come back on an FSRS schedule. The
subjects are Shakespeare's Julius Caesar and Your laptop, a guide to this
M1 MacBook Air and the software on it; Home switches between them.

The design: docs/design.html

- Tutor: Claude through Claude Code on your own subscription (`claude -p`,
  stream-json, no tools), one process per session, as bbh runs it.
- Scheduling: FSRS-7 by default, FSRS-6 as a setting, through ts-fsrs on the
  phone (offline) and fsrs-rs (WebAssembly, under node) to fit your own
  parameters once you have 400 reviews.
- Stack: ClojureScript and Replicant on the phone, bb and SQLite on the
  server, served on loopback and published on the tailnet by tailscale serve.

## Use

    snabb build       # release/: the phone app, the FSRS bundle, the optimiser (committed;
                      # Guix Home packages it, so rebuild and commit after changing app/ or js/)
    snabb serve       # http://127.0.0.1:8796, data in ./data
    ./check.sh        # every check, including the WebKit e2e

Environment: SOCRATIC_PORT, SOCRATIC_DATA, SOCRATIC_STATIC, SOCRATIC_SUBJECTS,
SOCRATIC_NODE, SOCRATIC_OPTIMISE, SOCRATIC_CLAUDE (the claude binary),
SOCRATIC_CLAUDE_MODEL (default sonnet), SOCRATIC_OWNER (a Tailscale login
allowed through tailscale serve), SOCRATIC_SQLITE_LIB.

## Served

Guix Home (modules/engstrand/packages/socratic.scm and features/socratic.scm in
~/guix) installs it as the `socratic` Shepherd service on 127.0.0.1:8796, data
in ~/.local/share/socratic, and `tailscale serve` publishes it on the tailnet
at https://asahi-guix.tailbf68ad.ts.net:8445/

## Layout

- src/socratic: the server. refs (references into a text), tutor (the
  prompt and the hidden app block), claude (Claude Code processes),
  sessions, sync (merging the phone's changes), deck (queue and progress
  numbers, shared with the phone), db, optimiser, server.
- app/socratic/app: the phone app.
- js/fsrs.mjs: the only door to FSRS; js/optimise.mjs: the parameter fit.
- subjects/: one EDN file per subject, of a kind (socratic.vocab): a play,
  in acts and scenes, or a guide, in chapters and sections. A reference is
  always part.unit.line. tools/import_folger.clj builds a play from a Folger
  TEIsimple file and a .meta.edn beside it:

      snabb tools/import_folger.clj julius-caesar_TEIsimple_FolgerShakespeare.xml \
        subjects/julius-caesar.edn subjects/julius-caesar.meta.edn

  A guide is written by hand as text (the format is in src/socratic/guide.clj:
  prose lines, ? questions, @figure diagrams, + starter cards that cite
  {#anchors}) and compiled; the tests fail when the EDN is stale or a file it
  names is gone:

      snabb -cp src tools/import_guide.clj subjects/laptop.guide \
        subjects/laptop.meta.edn subjects/laptop.edn

- test/: bb tests (unit, property tests with generators in test/socratic/gens,
  the server with test/fake_claude.clj), node tests against the FSRS
  reference vectors in test/vectors, and the WebKit e2e.

## Credits

See NOTICE.md.
