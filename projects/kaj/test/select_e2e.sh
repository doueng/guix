#!/usr/bin/env bash
# Pointer selection in Kaj on a headless segel (test/select_e2e.clj).
# SEGEL and KAJ_BIN pick the binaries (segel and kaj on PATH by default).
set -uo pipefail
here=$(cd "$(dirname "$(readlink -f "$0")")" && pwd)
scratch=$(mktemp -d -t kaj-select-e2e.XXXXXX)
trap 'rm -rf "$scratch"' EXIT
out=$(cd "$scratch" && XDG_RUNTIME_DIR="$scratch" KAJ_BIN="${KAJ_BIN:-kaj}" \
  timeout 400 "${SEGEL:-segel}" --headless-eval "(load-file \"$here/select_e2e.clj\")" 2>&1 | tail -30)
echo "$out"
echo "$out" | grep -q '^SELECT-E2E OK'
