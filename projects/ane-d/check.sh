#!/usr/bin/env bash
# ane-d's checks:
#   1. zig build test: ioctl numbers against the driver's uapi, the
#      templates, weight packing byte-identical to mil-hwx-compiler's,
#      Q8_0 dequantisation; virke-guard
#   1b. Malm: each checked-in emitted module (build.zig malm_modules) equals
#      a fresh malm emit-module; malm verify proves every contract (Z3) and
#      malm quint checks GovernorMachine (Quint, Z3 inductive step, stateful PBT);
#      malm pbt runs random trials of each function with :reach cases and
#      fails unless every case is reached (Z3 finds inputs the trials miss)
#   2. ane-d probe: every template on the engine, in process, against an
#      f64 reference (SKIPPED without /dev/accel/accel0)
#   3. the daemon: serve on a temporary socket, probe through it (fd
#      passing, buffers mapped by the client), status, idle unload
#   4. Stage 0 adaptive residency: a P0 slab request is pinned fully resident
#      while memory is comfortable and its pass is within 10 ms of a resident
#      model (probe --adaptive); with --resident-cap-mb 0 it streams in two
#      group slabs (probe --slab)
set -euo pipefail
cd "$(dirname "$0")"
if command -v guix >/dev/null; then zig() { guix shell -e '(load "zig.scm")' -- zig "$@"; }; fi

echo '== zig build test'
zig build test
echo '== Malm modules match their sources, verify and quint'
malm=${MALM:-$(command -v malm || true)}
if [ -z "$malm" ] && [ -x "$HOME/projects/malm/bin/malm" ]; then malm=$HOME/projects/malm/bin/malm; fi
if [ -n "$malm" ]; then
  grep -q '\.malm", "src/' build.zig || { echo 'FAIL: no malm_modules entries in build.zig'; exit 1; }
  sed -n 's/^ *\.{ "\(src\/[^"]*\.malm\)", "\(src\/[^"]*\.zig\)" },$/\1 \2/p' build.zig |
    while read -r src gen; do
      fresh=$(mktemp)
      "$malm" emit-module "$src" -o "$fresh"
      if ! diff -u "$gen" "$fresh"; then
        rm -f "$fresh"
        echo "FAIL: $gen is stale; run zig build malm -Dmalm=$malm"
        exit 1
      fi
      rm -f "$fresh"
      echo "  ok   $gen matches $src"
      "$malm" verify "$src" --fail-on-unknown
      "$malm" quint "$src"
      # Functions taking a Policy or Gm are left to malm quint's stateful PBT:
      # pbt's generators cannot build their invariant-laden structs.
      awk '/^\(defn /{for (i = 2; i <= NF; i++) if ($i !~ /^\^/) { n = $i; break }} /:reach \[/{print n}' "$src" |
        while read -r fn; do
          res=$("$malm" pbt "$src" --only "$fn")
          echo "$res"
          if ! grep -q '^PASS .*reach \([0-9]*\)/\1[,)]' <<<"$res" || grep -qv '^PASS ' <<<"$res"; then
            echo "FAIL: malm pbt $fn did not pass or missed a :reach case"
            exit 1
          fi
        done
    done
else
  echo 'SKIPPED: no malm (set MALM, or install it at ~/projects/malm)'
fi
echo '== zig build --release=safe'
zig build --release=safe --prefix build

if [ ! -e /dev/accel/accel0 ]; then
  echo 'SKIPPED probe and daemon: no /dev/accel/accel0'
  exit 0
fi

echo '== ane-d probe (in process)'
build/bin/ane-d probe

echo '== ane-d serve, ANE1/ANE2/adaptive/slab/preempt probes, status, idle unload'
dir=$(mktemp -d)
# The daemons and the probes that write their models share this directory.
export ANE_ALLOW_DIR=$dir
pids=()
trap 'kill "${pids[@]}" 2>/dev/null; rm -rf "$dir"' EXIT
serve() { # serve NAME [ARGS...]: a daemon on $dir/NAME.sock, logging to $dir/NAME.log
  local name=$1; shift
  build/bin/ane-d serve --socket "$dir/$name.sock" --idle-s 2 --cache-dir "$dir/cache-$name" "$@" 2>"$dir/$name.log" &
  pids+=($!)
  for _ in $(seq 50); do [ -S "$dir/$name.sock" ] && break; sleep 0.1; done
}
serve adaptive
serve stream --resident-cap-mb 0
sock=$dir/adaptive.sock
build/bin/ane-d probe --socket "$sock" --v2
build/bin/ane-d probe --socket "$sock" --adaptive
build/bin/ane-d probe --socket "$dir/stream.sock" --slab
build/bin/ane-d probe --socket "$sock" --preempt
build/bin/ane-d probe --socket "$sock" --keep
build/bin/ane-d status --socket "$sock" | grep -q '^resident: 4 matrices' || { echo 'FAIL: model not resident after load'; build/bin/ane-d status --socket "$sock"; exit 1; }
sleep 3
build/bin/ane-d status --socket "$sock" | grep -q '^no model' || { echo 'FAIL: not unloaded when idle'; cat "$dir/adaptive.log"; exit 1; }
grep -q 'unloaded after 2 s idle' "$dir/adaptive.log" || { echo 'FAIL: no idle unload in the log'; cat "$dir/adaptive.log"; exit 1; }
echo 'check.sh: ok'
