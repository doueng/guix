#!/usr/bin/env bash
set -uo pipefail
cd "$(dirname "$0")/../.."
snabb=${1:-build/snabb}
fails=0
tmp=$(mktemp -d /tmp/snabb-memcap.XXXXXX)
trap 'rm -rf "$tmp"' EXIT

run() {
  local name=$1 as_mb=$2 want_exit=$3 want=$4
  shift 4
  local out code
  out=$(prlimit --as=$((as_mb << 20)) "$snabb" "$@" 2>&1)
  code=$?
  if [ "$code" != "$want_exit" ] || ! grep -qF -- "$want" <<<"$out" || grep -qE 'panic|integer overflow|SystemResources' <<<"$out"; then
    echo "FAIL $name (as $as_mb MB): exit $code, wanted $want_exit and '$want'"
    sed 's/^/    /' <<<"$out" | tail -15
    fails=$((fails + 1))
  else
    echo "ok   $name (as $as_mb MB)"
  fi
}

for mb in 2048 512; do
  run hello "$mb" 0 ':hi' -e '(println :hi)'
  run workload "$mb" 0 ':ok' test/runtime/memcap_workload.clj
  FBB_GC_MARK_SLOTS=64 FBB_GC_BUDGET_KB=1024 run flat-small-mark-stack "$mb" 0 'round-trip' test/runtime/flat.clj
  FBB_GC_MARK_SLOTS=64 FBB_GC_BUDGET_KB=4096 run workload-small-mark-stack "$mb" 0 ':ok' test/runtime/memcap_workload.clj
done
run hello 128 1 'address-space limit (ulimit -v) is 128 MB' -e '(println :hi)'
run hello 256 1 'needs at least' -e '(println :hi)'

cg=$(sed -n 's/^0:://p' /proc/self/cgroup)
mkdir -p "$tmp/cg$cg"
echo max > "$tmp/cg/memory.max"
echo 536870912 > "$tmp/cg$cg/memory.max"
out=$(FBB_STATS=1 FBB_CGROUP_ROOT="$tmp/cg" "$snabb" -e '(println :hi)' 2>&1)
if grep -q 'snabb sizes: heap 384 MB' <<<"$out" && grep -q 'memory.max 512 MB' <<<"$out"; then
  echo 'ok   memory.max 512 MB: heap 384 MB'
else
  echo "FAIL memory.max 512 MB: $out"; fails=$((fails + 1))
fi
echo 134217728 > "$tmp/cg$cg/memory.max"
out=$(FBB_STATS=1 FBB_CGROUP_ROOT="$tmp/cg" "$snabb" test/runtime/memcap_workload.clj 2>&1)
if grep -q 'snabb sizes: heap 160 MB' <<<"$out" && grep -q ':ok' <<<"$out"; then
  echo 'ok   memory.max 128 MB: heap 160 MB (the floor), workload'
else
  echo "FAIL memory.max 128 MB: $out" | tail -15; fails=$((fails + 1))
fi

if [ "$fails" != 0 ]; then echo "memcap: $fails failed"; exit 1; fi
echo 'memcap: all hold'
