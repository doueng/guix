#!/usr/bin/env bash
# eko's checks, functional only (timings are not gated here: a machine
# loaded by other work fails them, T436):
#   1. zig build test: unit tests (GGUF, mel, kernels, pool, processes),
#      and virke-guard (no reach into another project)
#   2. the transcripts: eko transcribe of test/samples matches test/golden
#   3. test/dictation.sh: start, stop, --print, toggle, silence, quick
#      taps and a dying microphone, with a fake recorder and typer
#   4. test/hud.sh: the recording pill over a headless segel (SKIPPED
#      without segel on PATH)
#   5. test/voice.sh: tools/voice, and a 12-layer model packed from the
#      real one run on the CPU and the Neural Engine
#   2b. the same with the encoder on the Neural Engine through ane-d
#      (SKIPPED without ane-d or the ANE)
# Steps 2 and 3 need the Parakeet model ($EKO_MODEL, else
# ~/.local/share/eko); without it they are SKIPPED, loudly.
#
# ./check.sh --perf, by hand on a quiet machine: transcription times
# against bench/budgets (best of 5 per sample).
set -euo pipefail
cd "$(dirname "$0")"
if command -v guix >/dev/null; then zig() { guix shell -e '(load "zig.scm")' -- zig "$@"; }; fi

model=${EKO_MODEL:-$HOME/.local/share/eko/parakeet-unified-en-0.6b-Q8_0.gguf}

echo '== zig build --release=fast'
zig build --release=fast --prefix build

if [ "${1:-}" = --perf ]; then
  [ -f "$model" ] || { echo "no model at $model"; exit 1; }
  status=0
  while read -r name budget_ms; do
    [ -z "$name" ] || [ "${name#\#}" != "$name" ] && continue
    best=$(for _ in 1 2 3 4 5; do build/bin/eko transcribe "test/samples/$name.wav" 2>&1 >/dev/null | sed -n 's/.*total \([0-9]*\)ms/\1/p'; done | sort -n | head -1)
    if [ "$best" -le "$budget_ms" ]; then echo "ok: $name ${best}ms (budget ${budget_ms}ms)"
    else echo "OVER: $name ${best}ms (budget ${budget_ms}ms)"; status=1; fi
  done < bench/budgets
  exit $status
fi
if [ -n "${1:-}" ]; then echo 'usage: ./check.sh [--perf]'; exit 2; fi

echo '== zig build test'
zig build test

if [ ! -f "$model" ]; then
  echo "SKIPPED transcripts and dictation: no model at $model"
  echo 'check.sh: unit tests hold; the model-backed steps did not run'
  exit 0
fi

echo '== transcripts match test/golden (CPU)'
for wav in test/samples/*.wav; do
  name=$(basename "$wav" .wav)
  got=$(EKO_ANE=0 EKO_MODEL=$model build/bin/eko transcribe "$wav" 2>/dev/null)
  want=$(cat "test/golden/$name.txt")
  if [ "$got" != "$want" ]; then printf 'FAIL %s\n  got:  %s\n  want: %s\n' "$name" "$got" "$want"; exit 1; fi
  echo "ok: $name"
done

# The same through ane-d (the encoder's linears on the Neural Engine), when
# an ane-d binary is on PATH or at $ANE_D and the M1's ANE is there.
ane_d=${ANE_D:-$(command -v ane-d || true)}
if [ -n "$ane_d" ] && [ -e /dev/accel/accel0 ]; then
  # ane-d by default pins the whole model when memory is free and streams it
  # when not; with no room for a resident model it always streams.
  for mode in default stream; do
    echo "== transcripts match test/golden (Neural Engine, ane-d, $mode)"
    adir=$(mktemp -d)
    export ANE_D_SOCKET=$adir/ane-d.sock
    residency=()
    if [ $mode = stream ]; then residency=(--resident-cap-mb 0); fi
    ANE_ALLOW_DIR=$(dirname "$(realpath "$model")") \
      "$ane_d" serve --socket "$ANE_D_SOCKET" --idle-s 60 --cache-dir "$adir/cache" "${residency[@]}" 2>"$adir/log" &
    ane_pid=$!
    trap 'kill $ane_pid 2>/dev/null; rm -rf "$adir"' EXIT
    for _ in $(seq 50); do [ -S "$ANE_D_SOCKET" ] && break; sleep 0.1; done
    for wav in test/samples/*.wav; do
      name=$(basename "$wav" .wav)
      got=$(EKO_MODEL=$model build/bin/eko transcribe "$wav" 2>"$adir/err")
      want=$(cat "test/golden/$name.txt")
      grep -q ', ane)' "$adir/err" || { echo "FAIL $name: the encoder did not run on the ANE"; cat "$adir/err" "$adir/log"; exit 1; }
      if [ "$got" != "$want" ]; then printf 'FAIL %s (ANE)\n  got:  %s\n  want: %s\n' "$name" "$got" "$want"; exit 1; fi
      echo "ok: $name ($(sed -n 's/.*encode \([0-9]*ms\).*/\1/p' "$adir/err"))"
    done
    st=$("$ane_d" status --socket "$ANE_D_SOCKET")
    echo "$st"
    pinned_mb=$(printf '%s\n' "$st" | sed -n 's/^resident: [^,]*, [^,]*, \([0-9]*\) MiB.*/\1/p' | head -1)
    if [ $mode = stream ] && { [ -z "$pinned_mb" ] || [ "$pinned_mb" -gt 150 ]; }; then
      echo "FAIL: expected <= 150 MiB pinned for Parakeet slab streaming, got ${pinned_mb:-unknown} MiB"
      cat "$adir/log"
      exit 1
    fi
    # Global kill switch ANE_DISABLE=1 forces CPU even while ane-d is serving.
    ANE_DISABLE=1 EKO_MODEL=$model build/bin/eko transcribe test/samples/jfk.wav >/dev/null 2>"$adir/err_off"
    grep -q ', cpu)' "$adir/err_off" || { echo "FAIL: ANE_DISABLE=1 did not disable ANE"; cat "$adir/err_off"; exit 1; }
    kill $ane_pid; wait $ane_pid 2>/dev/null || true
    trap - EXIT
    rm -rf "$adir"
  done
  unset ANE_D_SOCKET
else
  echo 'SKIPPED Neural Engine transcripts: no ane-d (PATH or $ANE_D) or no /dev/accel/accel0'
fi

echo '== dictation end to end (test/dictation.sh)'
EKO_MODEL=$model test/dictation.sh build/bin/eko

echo '== the HUD over a headless segel (test/hud.sh)'
EKO_MODEL=$model test/hud.sh build/bin/eko

echo '== the voice training tools (test/voice.sh)'
EKO_MODEL=$model test/voice.sh build/bin/eko

echo 'check.sh: all gates hold'
