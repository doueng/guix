#!/usr/bin/env bash
set -euo pipefail
tern=$(realpath "${1:-rel/tern}")
d=$(mktemp -d /tmp/tern-ctrlj-e2e.XXXXXX)
mkdir -p "$d/home" "$d/cfg" "$d/run"
cat > "$d/run.sh" <<EOF
cd "$d"
exec env HOME="$d/home" XDG_CONFIG_HOME="$d/cfg" XDG_RUNTIME_DIR="$d/run" TERN_LEADER=/dev/null TERM=xterm-256color "$tern" a.txt
EOF
chmod +x "$d/run.sh"
pids=()
cleanup() { for p in "${pids[@]}"; do kill "$p" 2>/dev/null || true; done; rm -rf "$d"; }
trap cleanup EXIT

fails=0
ran=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1"; printf '  want %q\n  got  %q\n' "$2" "$3"; fails=$((fails + 1)); fi; }
files() { cat "$d/a.txt" "$d/b.txt"; echo .; }
fresh() { printf 'a1\na2\n' > "$d/a.txt"; printf 'b1\nb2\n' > "$d/b.txt"; }

moves() {
  local name=$1
  text $':split\r'; text $':e b.txt\r'
  ctrl j; text $'ix\e:w\r'
  check "$name: Ctrl+j in normal moves down (x into a.txt)" $'xa1\na2\nb1\nb2\n.' "$(files)"
  ctrl k; text $'iy\e:w\r'
  check "$name: Ctrl+k in normal moves up (y into b.txt)" $'xa1\na2\nyb1\nb2\n.' "$(files)"
  text i; ctrl j; text $'\e'; text $'iz\e:w\r'
  check "$name: Ctrl+j in insert moves down, typing no newline" $'zxa1\na2\nyb1\nb2\n.' "$(files)"
  text i; ctrl k; text $'\e'; text $'iw\e:w\r'
  check "$name: Ctrl+k in insert moves up" $'zxa1\na2\nwyb1\nb2\n.' "$(files)"
  text $'iq\r\e:w\r'
  check "$name: Enter still breaks the line" $'zxa1\na2\nq\nwyb1\nb2\n.' "$(files)"
  ran=$((ran + 1))
}

if [ -n "${WAYLAND_DISPLAY:-}" ] && command -v foot >/dev/null && command -v wtype >/dev/null; then
  text() { local s=${1//$'\e'/$'\x1b'}; wtype -s 300 -d 30 "$s"; sleep 0.4; }
  ctrl() { wtype -s 300 -M ctrl -k "$1" -m ctrl; sleep 0.4; }
  fresh
  foot --config=/dev/null -- "$d/run.sh" >"$d/foot.log" 2>&1 &
  pids+=($!)
  sleep 3
  moves foot
  kill "${pids[-1]}" 2>/dev/null || true
else
  echo 'skip foot: needs WAYLAND_DISPLAY (a headless compositor), foot and wtype'
fi

[ $ran -gt 0 ] || { echo 'ctrlj e2e: nothing ran'; exit 2; }
[ $fails -eq 0 ] || exit 1
echo "ctrlj e2e: all checks pass ($ran terminals)"
