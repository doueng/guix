#!/usr/bin/env bash
# The HUD end to end over a headless segel (test/hud_e2e.clj): the pill is
# drawn while eko listens, shows the dots while it transcribes, and is
# gone after. Usage: test/hud.sh build/bin/eko. Needs segel on PATH
# (SEGEL_BIN overrides); without it, SKIPPED.
set -euo pipefail
eko=$(realpath "$1")
here=$(cd "$(dirname "$0")" && pwd)
segel=${SEGEL_BIN:-$(command -v segel || true)}
if [ -z "$segel" ]; then echo 'SKIPPED: no segel on PATH (set SEGEL_BIN)'; exit 0; fi
tmp=$(mktemp -d /tmp/eko-hud.XXXXXX)
trap 'pkill -f "$eko dictation" 2>/dev/null || true; rm -rf "$tmp"' EXIT
mkdir -p "$tmp/home"
HOME=$tmp/home WAYLAND_DISPLAY= SEGEL_SOCKET= HYPRLAND_INSTANCE_SIGNATURE= \
  RODER_SOCKET=$tmp/roder.sock EKO_HUD_OUT=$tmp EKO_BIN=$eko \
  EKO_SOCKET=$tmp/eko.sock EKO_RECORDER=$here/fake-recorder EKO_FAKE_AUDIO=$here/samples/jfk.wav \
  EKO_TOKENS=$here/tokens.edn XDG_STATE_HOME=$tmp/state EKO_MODEL=${EKO_MODEL:-} \
  "$segel" --headless-eval "(load-file \"$here/hud_e2e.clj\")" > "$tmp/segel.log" 2>&1 || true
if [ ! -f "$tmp/facts.edn" ]; then echo 'FAIL: the segel scenario did not run'; tail -20 "$tmp/segel.log"; exit 1; fi
facts=$(cat "$tmp/facts.edn")
n() { sed -n "s/.*:$1 \([0-9]*\).*/\1/p" <<<"$facts"; }
fail() { echo "FAIL: $*"; echo "$facts"; cat "$tmp/state/eko/eko.log" 2>/dev/null; exit 1; }
[ "$(n accent-before)" = 0 ] || fail 'accent pixels at the bottom centre before any dictation'
[ "$(n accent-listening)" -gt 20 ] || fail 'no pill with accent bars while listening'
echo "ok: the pill shows while listening ($(n accent-listening) accent pixels sampled)"
[ "$(n current-transcribing)" -gt 5 ] || fail 'no transcribing dots after the stop'
echo "ok: the transcribing dots show after the stop ($(n current-transcribing))"
[ "$(n accent-after)" = 0 ] && [ "$(n current-after)" = 0 ] || fail 'the pill outlived the session'
echo 'ok: the pill is gone with the session'
grep -q 'And so, my fellow Americans' <<<"$facts" || fail 'the dictation under segel did not print the transcript'
echo 'ok: the dictation under segel printed the transcript'
