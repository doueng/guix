#!/usr/bin/env bash
# Runs one gate of test/gates.sh under Bazel (segel_e2e_* in BUILD.bazel):
#   gate.sh <gate name> <segel> <test client>...
# From the environment: GATE_PATH (the tools' directories), MALM, SEGEL_FONT*.
set -euo pipefail

root=$PWD
gate=$1
# A Unix socket's path fits 107 bytes, which TEST_TMPDIR alone can use up.
W=$(mktemp -d /tmp/segel-gate-XXXXXX)
trap 'rm -rf "$W"' EXIT

# The gates run from projects/segel and write to build/, and runfiles are read-only.
mkdir -p "$W/segel/build" "$W/bin"
cp -rL projects/segel/{src,specs,test} "$W/segel"
chmod -R u+w "$W/segel"
ln -s "$root/$2" "$W/segel/build/segel"
for client in "${@:3}"; do ln -s "$root/$client" "$W/segel/build/$(basename "$client")"; done

for d in home rt config state cache; do mkdir -m 700 "$W/$d"; done
export HOME=$W/home XDG_RUNTIME_DIR=$W/rt XDG_CONFIG_HOME=$W/config XDG_STATE_HOME=$W/state XDG_CACHE_HOME=$W/cache
export RODER_SOCKET=$W/roder.sock ZIG_GLOBAL_CACHE_DIR=$W/cache/zig SEGEL_PERF=
export PATH=$GATE_PATH:$PATH
# wtype decodes what it types by the locale, and Bazel sets none.
export LC_ALL=C.UTF-8
unset WAYLAND_DISPLAY SEGEL_SOCKET HYPRLAND_INSTANCE_SIGNATURE SWAYSOCK

# What fails leaves its logs and screenshots with the test's outputs.
OUT=${TEST_UNDECLARED_OUTPUTS_DIR:-$W/out}
export HEADLESS_OUT="$OUT/headless" TABMOTION_OUT="$OUT/tabmotion"
malm_cmd=$root/$MALM

run_in_env() { "$@"; }
cd "$W/segel"
. test/gates.sh

for spec in "${SEGEL_GATES[@]}"; do
  if [ "${spec%%::*}" = "$gate" ]; then
    (set -e; "${spec#*::}") 2>&1 | tee "$W/log"
    # Everything a gate needs is declared here, so a skip would hide a missing tool.
    if grep '^SKIPPED' "$W/log"; then echo "FAIL: gate $gate skipped a part"; exit 1; fi
    exit
  fi
done
echo "FAIL: test/gates.sh has no gate $gate"
exit 1
