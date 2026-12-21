#!/usr/bin/env bash
# malm's checks. Each step is a gate the prototype is held to:
#   1. snabb only: no Python, no bb (snabb-only, from ~/guix's desktop/bin)
#   2. the reader: print/read round trip, honest spans, no crash on any text
#   3. error messages: codes, positions and macro provenance
#   4. the examples: interpreter and ReleaseSafe binary give each Expect line
#   5. the differential property: 12 batches of up to 40 random programs;
#      every accepted one compiles, and its ReleaseSafe and ReleaseFast
#      binaries agree with the reference interpreter (malm.interp)
#   6. Lisp files stay parinfer-stable
# Timings are not gated (a loaded machine fails them, T436). By hand, on a
# quiet machine: snabb bench   (results/bench.edn).
# Soak: MALM_PROPS=full PROPS_SCALE=20 ./check.sh. Replay: MALM_PROP_SEED=n.
# Zig 0.17.1: MALM_ZIG=path, else zig on PATH, else snabb's zig.scm
# (SNABB_DIR, default ../snabb, else ~/projects/snabb) through guix shell.
set -euo pipefail
cd "$(dirname "$0")"

echo '== snabb only'
if command -v snabb-only >/dev/null; then snabb-only; else echo 'SKIPPED: no snabb-only on PATH'; fi

if [ -z "${MALM_ZIG:-}" ]; then
  if command -v zig >/dev/null; then MALM_ZIG=$(command -v zig)
  elif command -v guix >/dev/null; then
    SNABB_SCM="${SNABB_DIR:-../snabb}/zig.scm"
    [ -f "$SNABB_SCM" ] || SNABB_SCM="../../../snabb/zig.scm"
    [ -f "$SNABB_SCM" ] || SNABB_SCM="$HOME/projects/snabb/zig.scm"
    MALM_ZIG=$(readlink -f "$(guix shell -e "(load \"$SNABB_SCM\")" -- sh -c 'command -v zig')")
  else echo 'no Zig: set MALM_ZIG'; exit 1; fi
fi
export MALM_ZIG
echo "== zig: $MALM_ZIG ($("$MALM_ZIG" version))"

if [ -z "${MALM_Z3:-}" ]; then
  if command -v z3 >/dev/null; then MALM_Z3=$(command -v z3)
  elif command -v guix >/dev/null; then
    MALM_Z3=$(readlink -f "$(guix shell z3 -- sh -c 'command -v z3')")
  fi
fi
if [ -n "${MALM_Z3:-}" ]; then
  export MALM_Z3
  echo "== z3: $MALM_Z3 ($("$MALM_Z3" --version))"
fi

echo '== tests (test/run.clj)'
snabb test

echo '== parinfer'
PARINFER=${PARINFER_BB:-$HOME/guix/desktop/build/checks/parinfer.bb}
if [ -f "$PARINFER" ]; then snabb "$PARINFER" --root .; else echo "SKIPPED: no $PARINFER"; fi

echo 'check.sh: all gates hold'
