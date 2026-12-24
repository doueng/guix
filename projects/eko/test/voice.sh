#!/usr/bin/env bash
# tools/voice against the real model: the packers' properties, a 12-layer
# model packed from eko's own weights and run on the CPU and the Neural
# Engine, a capture directory taken through voice.bb, and the notebook.
# Usage: EKO_MODEL=... test/voice.sh build/bin/eko. Writes about 800 MB to
# $TMPDIR. Needs guix (for the gguf Python library), bb and jq.
set -euo pipefail
eko=$(realpath "$1")
here=$(cd "$(dirname "$0")" && pwd)
tools=$here/../tools/voice
model=$(realpath "$EKO_MODEL")
for need in guix bb jq; do command -v $need >/dev/null || { echo "SKIPPED tools/voice: no $need"; exit 0; }; done
tmp=$(mktemp -d "${TMPDIR:-/tmp}/eko-voice.XXXXXX")
ane_pid=
trap '[ -z "$ane_pid" ] || kill $ane_pid 2>/dev/null; rm -rf "$tmp"' EXIT
fail() { echo "FAIL: $*"; exit 1; }
py() { guix shell -e "(load \"$tools/python-gguf.scm\")" python python-numpy -- env PYTHONDONTWRITEBYTECODE=1 python3 "$@"; }

# 1. Random small GGUFs, and the notebook: valid, and every cell compiles.
py "$tools/test_patch.py" props
jq -e '.nbformat == 4 and (.cells | length > 0) and all(.cells[]; .cell_type == "markdown" or .outputs == [])' \
  "$tools/eko-distill-pruned.ipynb" >/dev/null || fail 'the notebook is not a clean nbformat 4 file'
jq -c '.cells[] | select(.cell_type == "code") | .source | add' "$tools/eko-distill-pruned.ipynb" |
  py -c 'import json, sys; [compile(json.loads(l), "cell", "exec") for l in sys.stdin]' || fail 'a notebook cell does not compile'
echo 'ok: the notebook is valid and its cells compile'

# 2. Twelve of the real model's layers, packed: byte for byte those layers,
#    and eko runs them. The text is poor, as nothing trained them together.
py "$tools/test_patch.py" student "$model" "$tmp/student.gguf" 12
py "$tools/gguf_prune_pack.py" "$model" "$tmp/student.gguf" "$tmp/pruned.gguf" 12
rm "$tmp/student.gguf"
py "$tools/test_patch.py" same-layers "$model" "$tmp/pruned.gguf"
[ "$(stat -c %s "$tmp/pruned.gguf")" -lt $(($(stat -Lc %s "$model") * 6 / 10)) ] || fail 'the pruned file is not smaller'
runs() { # WHERE: transcribes both samples with the pruned model
  EKO_MODEL=$tmp/pruned.gguf "$eko" transcribe "$here"/samples/*.wav >"$tmp/$1.txt" 2>"$tmp/$1.err" || { cat "$tmp/$1.err"; fail "12 layers crashed ($1)"; }
  [ "$(grep -c ", $1)" "$tmp/$1.err")" = "$(ls "$here"/samples/*.wav | wc -l)" ] || { cat "$tmp/$1.err"; fail "12 layers did not run on the $1"; }
  echo "ok: 12 layers run on the $1"
}
EKO_ANE=0 runs cpu
ane_d=${ANE_D:-$(command -v ane-d || true)}
if [ -n "$ane_d" ] && [ -e /dev/accel/accel0 ]; then
  export ANE_D_SOCKET=$tmp/ane-d.sock
  ANE_ALLOW_DIR=$tmp "$ane_d" serve --socket "$ANE_D_SOCKET" --idle-s 60 --cache-dir "$tmp/cache" 2>"$tmp/ane.log" &
  ane_pid=$!
  for _ in $(seq 50); do [ -S "$ANE_D_SOCKET" ] && break; sleep 0.1; done
  runs ane || { cat "$tmp/ane.log"; exit 1; }
  kill $ane_pid; wait $ane_pid 2>/dev/null || true
  ane_pid=
else
  echo 'SKIPPED 12 layers on the Neural Engine: no ane-d (PATH or $ANE_D) or no /dev/accel/accel0'
fi

# 3. Clips from a capture directory, imported, corrected, scored side by
#    side and packed. EKO_ANE=0 because the daemon above is gone.
export EKO=$eko EKO_ANE=0 EKO_SOCKET=$tmp/eko.sock EKO_RECORDER=$here/fake-recorder EKO_TYPER=$here/fake-typer
export EKO_TYPED=$tmp/typed XDG_STATE_HOME=$tmp/state WAYLAND_DISPLAY= EKO_CAPTURE_DIR=$tmp/capture
for name in jfk fleurs-en; do
  EKO_FAKE_AUDIO=$here/samples/$name.wav "$eko" dictation start; sleep 0.3
  "$eko" dictation stop
  for _ in $(seq 100); do [ ! -S "$EKO_SOCKET" ] && break; sleep 0.05; done
  for _ in $(seq 100); do grep -qs "$(basename "$model")" "$EKO_CAPTURE_DIR/manifest.jsonl" && break; sleep 0.05; done
done
unset EKO_CAPTURE_DIR
for _ in $(seq 100); do [ "$(wc -l < "$tmp/capture/manifest.jsonl")" = 2 ] && break; sleep 0.05; done
printf '\nwhat I really said\n' | bb "$tools/voice.bb" import "$tmp/voice" "$tmp/capture" | tail -1
[ "$(jq -r .text "$tmp/voice/manifest.jsonl")" = "$(cat "$here/golden/jfk.txt")
what I really said" ] || fail "imported: $(cat "$tmp/voice/manifest.jsonl")"
bb "$tools/voice.bb" import "$tmp/voice" "$tmp/capture" </dev/null | grep -q '2 of 2 dictations' || fail 'a second import was not a no-op'
[ "$(wc -l < "$tmp/voice/manifest.jsonl")" = 2 ] || fail 'a second import took a clip again'
bb "$tools/voice.bb" score "$tmp/voice" "$model" "$tmp/pruned.gguf" | tee "$tmp/score"
grep -qE "^ +0\.0% +1 +[0-9]+ms  $(basename "$model")" "$tmp/score" || fail 'the model does not score 0% on its own confirmed transcript'
grep -q 'pruned.gguf$' "$tmp/score" || fail 'the second model has no score'
bb "$tools/voice.bb" pack "$tmp/voice" >/dev/null
mkdir "$tmp/unpacked"; tar xzf "$tmp/voice/voice.tar.gz" -C "$tmp/unpacked"
jq -r .audio_filepath "$tmp/unpacked/manifest.jsonl" | while read -r w; do [ -s "$tmp/unpacked/$w" ] || fail "the pack lacks $w"; done
for f in train.py gguf_patch.py gguf_prune_pack.py nemo-constraints.txt; do cmp "$tools/$f" "$tmp/unpacked/$f"; done
# Two models of one name keep a result file each.
mkdir "$tmp/other"
ln -s "$model" "$tmp/other/pruned.gguf"
bb "$tools/voice.bb" score "$tmp/voice" "$tmp/pruned.gguf" "$tmp/other/pruned.gguf" >"$tmp/score"
[ "$(cat "$tmp"/voice/score-*pruned.gguf.edn | grep -o ':model "[^"]*"' | sort -u | wc -l)" = 2 ] || fail 'one model overwrote the score of another of the same name'
echo 'ok: captured clips imported, scored on two models and packed for the notebook'
