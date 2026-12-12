#!/usr/bin/env bash
# End-to-end tests of `eko dictation`, as segel's hold-to-talk key and
# `varv say` drive it, with test/fake-recorder for the microphone and
# test/fake-typer for wtype. Usage: test/dictation.sh build/bin/eko
set -euo pipefail
eko=$(realpath "$1")
here=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d /tmp/eko-test.XXXXXX)
trap 'pkill -f "$eko dictation" 2>/dev/null || true; rm -rf "$tmp"' EXIT

export EKO_SOCKET=$tmp/eko.sock EKO_RECORDER=$here/fake-recorder EKO_TYPER=$here/fake-typer
export EKO_TYPED=$tmp/typed.txt XDG_STATE_HOME=$tmp/state EKO_FAKE_AUDIO=$here/samples/jfk.wav
# No HUD on the screen of whoever runs the tests: test/hud.sh covers it.
export WAYLAND_DISPLAY=
jfk=$(cat "$here/golden/jfk.txt")
fail() { echo "FAIL: $*"; [ -f "$tmp/state/eko/eko.log" ] && cat "$tmp/state/eko/eko.log"; exit 1; }
pass() { echo "ok: $*"; }
# The session is gone: its socket is unlinked and no process holds it.
gone() {
  for _ in $(seq 100); do
    if [ ! -S "$EKO_SOCKET" ] && ! pgrep -f "$eko dictation" >/dev/null; then return 0; fi
    sleep 0.05
  done
  fail "$1: a session outlived its dictation"
}
started() {
  for _ in $(seq 100); do [ -S "$EKO_SOCKET" ] && return 0; sleep 0.01; done
  fail 'start returned without a socket'
}

# 1. Hold, release, --print: the transcript on stdout, nothing typed.
"$eko" dictation start; started; sleep 0.3
out=$("$eko" dictation stop --print) || fail "stop --print exited $?"
[ "$out" = "$jfk" ] || fail "stop --print printed: $out"
[ ! -e "$EKO_TYPED" ] || fail '--print also typed'
gone print; pass 'start, stop --print prints the transcript'

# 2. Hold and release: the transcript typed into the focused window.
"$eko" dictation start; sleep 0.3
"$eko" dictation stop || fail "stop exited $?"
[ "$(cat "$EKO_TYPED")" = "$jfk" ] || fail "typed: $(cat "$EKO_TYPED")"
gone type; pass 'start, stop types the transcript'
rm -f "$EKO_TYPED"

# 3. A second start while recording changes nothing: one session, one text.
"$eko" dictation start; "$eko" dictation start; sleep 0.3
[ "$(pgrep -fc "$eko dictation start")" = 1 ] || fail 'two starts gave two sessions'
"$eko" dictation stop
[ "$(wc -l < "$EKO_TYPED")" = 1 ] || fail 'two starts typed twice'
gone double; pass 'a repeated start changes nothing'
rm -f "$EKO_TYPED"

# 4. Silence: stop --print exits 4 and prints nothing; stop types nothing.
head -c 44 "$here/samples/fleurs-en.wav" > "$tmp/zero.wav"; head -c 48000 /dev/zero >> "$tmp/zero.wav"
EKO_FAKE_AUDIO=$tmp/zero.wav "$eko" dictation start; sleep 0.2
set +e; out=$("$eko" dictation stop --print); code=$?; set -e
[ "$code" = 4 ] && [ -z "$out" ] || fail "silence: exit $code, printed '$out'"
EKO_FAKE_AUDIO=$tmp/zero.wav "$eko" dictation start; sleep 0.2
set +e; "$eko" dictation stop; code=$?; set -e
[ "$code" = 4 ] && [ ! -e "$EKO_TYPED" ] || fail "silence typed something (exit $code)"
gone silence; pass 'silence exits 4 and types nothing'

# 5. No session: stop is a no-op (exit 0), stop --print exits 4.
"$eko" dictation stop || fail "stop without a session exited $?"
set +e; "$eko" dictation stop --print >/dev/null; code=$?; set -e
[ "$code" = 4 ] || fail "stop --print without a session exited $code"
pass 'stop without a session changes nothing'

# 6. A quick tap: the release's stop runs before the press's start. The
#    stop waits for the session, which ends at once; none is left behind.
("$eko" dictation stop --print > "$tmp/tap.txt"; echo $? > "$tmp/tap.code") &
sleep 0.1; "$eko" dictation start; wait
grep -qE '^[04]$' "$tmp/tap.code" || fail "quick tap: stop exited $(cat "$tmp/tap.code")"
gone tap; pass 'a quick tap leaves no session'

# 7. toggle starts when idle and stops (and types) when recording.
"$eko" dictation toggle; started; sleep 0.3
"$eko" dictation toggle
[ "$(cat "$EKO_TYPED")" = "$jfk" ] || fail 'toggle did not type the transcript'
gone toggle; pass 'toggle starts, then stops and types'
rm -f "$EKO_TYPED"

# 8. The microphone ends on its own (pw-record killed): what it heard is
#    typed and the session ends.
EKO_FAKE_EXIT=1 "$eko" dictation start
gone 'recorder exit'
[ "$(cat "$EKO_TYPED")" = "$jfk" ] || fail 'a recorder that ended lost the text'
pass 'a recorder that ends early still yields its text'

# 9. Every dictation logged one line with its timings.
lines=$(grep -c 'stop to text' "$tmp/state/eko/eko.log")
[ "$lines" -ge 7 ] || fail "log has $lines dictation lines"
pass "the log has a timing line per dictation ($lines)"
