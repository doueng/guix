#!/usr/bin/env bash
# eko against Rust Hex on the same audio (a manual target, like
# ./check.sh --perf: it plays speech into a virtual microphone for minutes).
#
# A PipeWire loopback becomes the default source for the run (restored on
# exit); each sample is played into it in real time while a dictation runs
# in Hex (`hex dictation start/stop --print`) or eko. The time from the end
# of the speech (pw-play returns) to the printed text is the latency.
# Usage: bench/vs-hex.sh OUT.tsv [ROUNDS] [EKO]   (Hex must be running)
set -euo pipefail
out=$1; rounds=${2:-2}; eko=$(realpath "${3:-build/bin/eko}")
samples=${EKO_SAMPLES:-$HOME/.cache/checkouts/github.com/anomalyco/transcribe.cpp/samples}
names=${EKO_BENCH_SAMPLES:-jfk fleurs-en dots product-names}
hex status >/dev/null || { echo 'Hex is not running (hex start)'; exit 1; }

old_default=$(wpctl inspect @DEFAULT_AUDIO_SOURCE@ | sed -n 's/^id \([0-9]*\),.*/\1/p')
pw-loopback -m '[ MONO ]' \
  --capture-props='media.class=Audio/Sink node.name=eko_bench_sink audio.position=[ MONO ]' \
  --playback-props='media.class=Audio/Source node.name=eko_bench_mic audio.position=[ MONO ]' &
loop=$!
restore() { wpctl set-default "$old_default" || true; kill $loop 2>/dev/null || true; }
trap restore EXIT
mic=''
for _ in $(seq 50); do
  mic=$(pw-cli ls Node | awk '/^\tid /{id=$2} /node.name = "eko_bench_mic"/{print id}' | tr -d ,)
  [ -n "$mic" ] && break; sleep 0.1
done
[ -n "$mic" ] || { echo 'no loopback source'; exit 1; }
wpctl set-default "$mic"

ms() { echo $(( $(date +%s%N) / 1000000 )); }
run() { # app sample
  local app=$1 name=$2 t0 t1 text code
  if [ "$app" = hex ]; then hex dictation start >/dev/null; else XDG_STATE_HOME=/tmp/eko-bench "$eko" dictation start; fi
  sleep 0.6
  pw-play --target eko_bench_sink "$samples/$name.wav"
  t0=$(ms)
  set +e
  if [ "$app" = hex ]; then text=$(hex dictation stop --print); else text=$("$eko" dictation stop --print); fi
  code=$?; set -e
  t1=$(ms)
  printf '%s\t%s\t%s\t%s\t%s\n' "$app" "$name" $((t1 - t0)) "$code" "$(tr '\n\t' '  ' <<<"$text")" | tee -a "$out"
  sleep 1
}
printf 'app\tsample\tend_of_speech_to_text_ms\texit\ttext\n' > "$out"
# A warm-up of each (Hex's model may sit in swap; eko's pages may be cold).
for app in hex eko; do run $app jfk > /dev/null; done
sed -i '2,$d' "$out"
for r in $(seq "$rounds"); do
  for name in $names; do for app in hex eko; do run $app "$name"; done; done
done
