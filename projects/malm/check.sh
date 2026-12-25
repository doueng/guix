#!/usr/bin/env bash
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
