#!/usr/bin/env bash
# Everything: Lisp layout, Clojure unit and property tests, FSRS against the
# reference vectors and the optimiser, the release build, and the WebKit
# end-to-end walk on a hidden test display.
set -euo pipefail
cd "$(dirname "$0")"

step() { printf '\n== %s\n' "$*"; }

step parinfer
bb /home/engstrand/guix/desktop/build/checks/parinfer.bb --root .

step 'bb test (unit and property tests, server with a fake Claude)'
bb test

[ -d node_modules/ts-fsrs ] || npm install --no-audit --no-fund --omit=optional

step 'FSRS: reference vectors and the optimiser'
node --test test/js/*.test.mjs

step 'release build'
bb build

step 'e2e in WebKit on a test display'
bb e2e

printf '\nall checks passed\n'
