#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -z "${SNABB_HERMETIC:-}" ]; then echo 'run it as: test/hermetic/run.sh test/runtimes.sh'; exit 2; fi

echo '== differential harness'
VARV_CACHE="${VARV_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/varv}"
oracle_real=$(snabb -e '(require (quote [snabb.bench :as b])) (print (b/verify-oracle! (b/oracle-bin)))')
oracle_real=$(realpath "$oracle_real" 2>/dev/null || echo "$oracle_real")
oracle_key=$({
  printf 'v2\n%s\n' "$oracle_real"
  for f in corpus/core.edn corpus/mined.edn corpus/generated.edn corpus/model.edn corpus/effects.edn \
           corpus/golden.edn corpus/divergences.edn corpus/gates.edn \
           src/snabb/compat.clj src/snabb/diff.clj src/snabb/local.clj src/snabb/bench.clj bench/runtimes.edn \
           test/hermetic/run.sh test/hermetic/internet.mjs test/hermetic/certs/*; do
    if [ -f "$f" ]; then printf '%s ' "$f"; sha256sum < "$f"; fi
  done
  local_root="${SNABB_LOCAL:-${XDG_CONFIG_HOME:-$HOME/.config}/snabb}"
  if [ -f "$local_root/config.edn" ]; then
    printf '%s ' "$local_root/config.edn"; sha256sum < "$local_root/config.edn"
  fi
  local_dir="$local_root/corpus"
  if [ -d "$local_dir" ]; then
    local_files=()
    for lf in "$local_dir"/*.edn; do
      [ -f "$lf" ] || continue
      [ "$(basename "$lf")" = "golden.edn" ] && continue
      local_files+=("$lf")
      printf '%s ' "$lf"; sha256sum < "$lf"
    done
    if [ "${#local_files[@]}" -gt 0 ]; then
      grep -hoE ':cp[[:space:]]+"[^"]+"' "${local_files[@]}" 2>/dev/null |
        sed -n 's/^:cp[[:space:]]*"\([^"]*\)"$/\1/p' | tr ':' '\n' | LC_ALL=C sort -u |
        while IFS= read -r cpdir; do
          [ -d "$cpdir" ] || continue
          find "$cpdir" -type f \( -name '*.clj' -o -name '*.cljc' -o -name '*.edn' \) 2>/dev/null |
            LC_ALL=C sort | while IFS= read -r sf; do
              printf '%s ' "$sf"; sha256sum < "$sf"
            done
        done
    fi
  fi
} | sha256sum | cut -d' ' -f1)

oracle_cache="$VARV_CACHE/cas/snabb-oracle-$oracle_key"
if [ "${FRESH:-0}" != 1 ] && [ -f "$oracle_cache/ok" ]; then
  cat "$oracle_cache/summary.txt"
  echo "(oracle cached: snabb-oracle-${oracle_key:0:12})"
  if [ -f "$oracle_cache/local-golden.edn" ]; then
    mkdir -p /tmp/snabb-local
    cp -f "$oracle_cache/local-golden.edn" /tmp/snabb-local/golden.edn
  fi
  if [ -f "$oracle_cache/diff-bb.edn" ]; then
    mkdir -p results
    cp -f "$oracle_cache/diff-bb.edn" results/diff-bb.edn
  fi
else
  tmp_oracle=$(mktemp -d)
  snabb diff bb | tee "$tmp_oracle/summary.txt"
  if [ -f /tmp/snabb-local/golden.edn ]; then cp -f /tmp/snabb-local/golden.edn "$tmp_oracle/local-golden.edn"; fi
  if [ -f results/diff-bb.edn ]; then cp -f results/diff-bb.edn "$tmp_oracle/diff-bb.edn"; fi
  touch "$tmp_oracle/ok"
  mkdir -p "$VARV_CACHE/cas"
  tmp_stage=$(mktemp -d "$VARV_CACHE/cas/.snabb-oracle-$oracle_key.tmp.XXXXXX")
  cp -a "$tmp_oracle/." "$tmp_stage/"
  rm -rf "$tmp_oracle"
  if [ "${FRESH:-0}" = 1 ] && [ -e "$oracle_cache" ]; then
    old_stage="$VARV_CACHE/cas/.snabb-oracle-$oracle_key.old.$$.$RANDOM"
    mv "$oracle_cache" "$old_stage" 2>/dev/null || true
    rm -rf "$old_stage" 2>/dev/null || true
  fi
  mv -T "$tmp_stage" "$oracle_cache" 2>/dev/null || rm -rf "$tmp_stage"
fi

mkdir -p /tmp/ns-images
export FBB_NS_IMAGE_DIR=/tmp/ns-images FBB_NS_IMAGE_SYNC=1
snabb diff snabb | tee /tmp/diff.txt
echo "ns images: $(find "$FBB_NS_IMAGE_DIR" -name 'ns-*.img' | wc -l) built"

if [ "${SNABB_FAST:-0}" = 1 ]; then
  exit 0
fi
for rt in snabb-2g snabb-512m; do
  snabb diff "$rt" > "/tmp/diff-$rt.txt"
  snabb capped "$rt"
done
test/runtime/memcap.sh
FBB_GC_BUDGET_KB=4096 build/snabb test/runtime/leaks.clj
build/snabb test/runtime/uring.clj
FBB_NO_URING=1 build/snabb test/runtime/uring.clj
build/snabb test/runtime/pty.clj >/dev/null
FBB_NO_URING=1 build/snabb test/runtime/pty.clj >/dev/null
build/snabb test/runtime/tasks_order.clj build/snabb
build/snabb test/runtime/array_map_order.clj
build/snabb test/runtime/http_pool.clj build/snabb
build/snabb test/runtime/http_gzip.clj
build/snabb test/runtime/mkdirs_race.clj build/snabb
build/snabb test/runtime/file_uri.clj
build/snabb test/runtime/http_timeout.clj
if [ "${FAST:-}" != 1 ]; then
  FBB_GC_BUDGET_KB=256 snabb diff snabb > /tmp/diff-gc.txt
  if ! diff <(grep -E '^(diff|failing)' /tmp/diff.txt) <(grep -E '^(diff|failing)' /tmp/diff-gc.txt); then
    echo 'diff snabb: results differ when the collector runs often'; exit 1
  fi
  echo 'gc stress: same results with FBB_GC_BUDGET_KB=256, namespace images mapped'
  FBB_ARENA=1 snabb diff snabb > /tmp/diff-arena.txt
  if ! diff <(grep -E '^(diff|failing)' /tmp/diff.txt) <(grep -E '^(diff|failing)' /tmp/diff-arena.txt); then
    echo 'diff snabb: results differ in arena mode'; exit 1
  fi
  echo 'arena: same results with FBB_ARENA=1'
fi
build/snabb test/runtime/flat.clj
FBB_GC_BUDGET_KB=256 build/snabb test/runtime/flat.clj
build/snabb test/runtime/flat_unmap_props.clj build/snabb
build/snabb test/runtime/facts_gc.clj build/snabb "$PWD/build/facts-daemon"
build/snabb test/runtime/vm_jit_gc_props.clj build/snabb
FBB_GC_VERIFY=1 FBB_GC_BUDGET_KB=64 build/snabb test/runtime/vm_jit_gc_props.clj build/snabb
FBB_GC_STRESS=1 build/snabb test/runtime/gc_stress.clj
FBB_GC_VERIFY=1 FBB_GC_STRESS=1 build/snabb test/runtime/gc_stress.clj
if [ "${FAST:-}" != 1 ]; then
  build/snabb test/runtime/gc_roots_props.clj build/snabb-gc-stress "$PWD/build/facts-daemon"
fi
status=0; snabb test/rex_cli.clj build/snabb || status=$?
if [ $status = 2 ]; then echo 'skip rex_cli: no rexdrive (REXDRIVE)'; elif [ $status != 0 ]; then exit $status; fi
if snabb diff mutant > /tmp/mutant.txt; then
  echo 'diff mutant: the harness passed a broken runtime'; exit 1
fi
grep -E '^diff mutant' /tmp/mutant.txt | sed 's/^/caught: /'
