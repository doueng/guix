#!/usr/bin/env bash
# spejare's checks. Each step is a gate:
#   1. malm check: the policy core type-checks
#   2. malm verify: Z3 proves every function's :ensures (all PROVED)
#   3. zig/spejare_gate_malm.zig and zig/malm_rt.zig are what malm emits now
#   4. zig build (build/spejare-gate)
#   5. snabb test/run.clj: property tests of the gate, the broker in a
#      simulated desktop, and biogate and model APIs that misbehave
#   6. snabb test/e2e.clj: bin/spejare against a throwaway headless segel;
#      `./check.sh core` leaves it out, for a machine without a desktop
#   7. Lisp files stay parinfer-stable
# Zig 0.17.1: MALM_ZIG=path, else zig on PATH, else the Guix store's 0.17.1,
# else snabb's zig.scm (SNABB_DIR, default ../snabb) through guix shell.
# Z3: MALM_Z3=path, else z3 on PATH, else guix shell z3.
# malm: MALM=path, else malm on PATH, else ../malm/bin/malm.
set -euo pipefail
cd "$(dirname "$0")"

MALM=${MALM:-$(command -v malm || true)}
[ -z "$MALM" ] && [ -x ../malm/bin/malm ] && MALM=$(readlink -f ../malm/bin/malm)
[ -z "$MALM" ] && [ -x "$HOME/projects/malm/bin/malm" ] && MALM=$HOME/projects/malm/bin/malm
[ -n "$MALM" ] || { echo 'no malm: set MALM'; exit 1; }
echo "== malm: $MALM"

ZIG_STORE=/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig
if [ -z "${MALM_ZIG:-}" ]; then
  if command -v zig >/dev/null; then MALM_ZIG=$(command -v zig)
  elif [ -x "$ZIG_STORE" ]; then MALM_ZIG=$ZIG_STORE
  elif command -v guix >/dev/null; then
    SNABB_SCM="${SNABB_DIR:-../snabb}/zig.scm"
    [ -f "$SNABB_SCM" ] || SNABB_SCM="$HOME/projects/snabb/zig.scm"
    MALM_ZIG=$(readlink -f "$(guix shell -e "(load \"$SNABB_SCM\")" -- sh -c 'command -v zig')")
  else echo 'no Zig: set MALM_ZIG'; exit 1; fi
fi
export MALM_ZIG
ZIG_VERSION=$("$MALM_ZIG" version)
echo "== zig: $MALM_ZIG ($ZIG_VERSION)"
case "$ZIG_VERSION" in 0.17.1*) ;; *) echo "FAIL: need Zig 0.17.1"; exit 1 ;; esac
# malm emit --fmt runs zig fmt from PATH
export PATH="$(dirname "$MALM_ZIG"):$PATH"

if [ -z "${MALM_Z3:-}" ]; then
  if command -v z3 >/dev/null; then MALM_Z3=$(command -v z3)
  elif command -v guix >/dev/null; then
    MALM_Z3=$(readlink -f "$(guix shell z3 -- sh -c 'command -v z3')")
  else echo 'no Z3: set MALM_Z3'; exit 1; fi
fi
export MALM_Z3
echo "== z3: $MALM_Z3 ($("$MALM_Z3" --version))"

SRC=malm/spejare_gate.malm

echo '== 1. malm check'
"$MALM" check "$SRC"

echo '== 2. malm verify (Z3)'
verdicts=$("$MALM" verify "$SRC")
echo "$verdicts"
[ -n "$verdicts" ] || { echo 'FAIL: malm verify proved nothing'; exit 1; }
if echo "$verdicts" | grep -qv '^PROVED '; then echo 'FAIL: not every function is PROVED'; exit 1; fi

echo '== 3. generated Zig matches its source'
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
"$MALM" emit-rt -o "$tmp/malm_rt.zig"
"$MALM" emit-module "$SRC" --rt malm_rt.zig -o "$tmp/spejare_gate_malm.zig" --fmt
for f in malm_rt.zig spejare_gate_malm.zig; do
  if ! cmp -s "$tmp/$f" "zig/$f"; then
    echo "FAIL: zig/$f is stale; regenerate it:"
    echo "  $MALM emit-rt -o zig/malm_rt.zig"
    echo "  $MALM emit-module $SRC --rt malm_rt.zig -o zig/spejare_gate_malm.zig --fmt"
    exit 1
  fi
done
echo 'zig/malm_rt.zig and zig/spejare_gate_malm.zig are current'

echo '== 4. zig build'
export ZIG_GLOBAL_CACHE_DIR=${ZIG_GLOBAL_CACHE_DIR:-$HOME/.cache/zig}
"$MALM_ZIG" build

echo '== 5. snabb test/run.clj'
snabb test/run.clj

echo '== 6. snabb test/e2e.clj'
if [ "${1:-}" = core ]; then echo 'SKIPPED: core only'; else snabb test/e2e.clj; fi

echo '== 7. parinfer'
PARINFER=${PARINFER_BB:-$HOME/guix/desktop/build/checks/parinfer.bb}
skipped=
[ "${1:-}" = core ] && skipped=' 6'
if [ -f "$PARINFER" ]; then snabb "$PARINFER" --root .; else echo "SKIPPED: no $PARINFER"; skipped="$skipped 7"; fi

if [ -n "$skipped" ]; then echo "check.sh: the gates that ran hold; not run:$skipped"; else echo 'check.sh: all gates hold'; fi
