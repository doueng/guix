#!/usr/bin/env bash
# Everything: Lisp layout, Clojure unit and property tests, FSRS against the
# reference vectors and the optimiser, the release build, and the WebKit
# end-to-end walk on a hidden test display.
set -euo pipefail
cd "$(dirname "$0")"
echo '== snabb only (snabb-only: no Python, no bb)'
# snabb-only comes from ~/guix (desktop/bin); elsewhere this step is skipped.
if command -v snabb-only >/dev/null; then snabb-only; else echo 'SKIPPED: no snabb-only on PATH'; fi


step() { printf '\n== %s\n' "$*"; }

step parinfer
snabb /home/engstrand/guix/desktop/build/checks/parinfer.bb --root .

step 'snabb test (unit and property tests, server with a fake Claude)'
snabb test

[ -d node_modules/ts-fsrs ] || npm install --no-audit --no-fund --omit=optional

step 'FSRS: reference vectors and the optimiser'
node --test test/js/*.test.mjs

step 'release build'
snabb build

step 'e2e in WebKit on a test display'
snabb e2e

printf '\nall checks passed\n'
