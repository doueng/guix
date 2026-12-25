#!/usr/bin/env bash
set -euo pipefail
tern=$(realpath "${1:-rel/tern}")
[ -n "${WAYLAND_DISPLAY:-}" ] || { echo 'clipboard_e2e: no WAYLAND_DISPLAY (run it on a headless compositor)'; exit 2; }
for c in foot wtype wl-copy wl-paste; do command -v $c >/dev/null || { echo "clipboard_e2e: no $c"; exit 2; }; done

d=$(mktemp -d /tmp/tern-clip-e2e.XXXXXX)
mkdir -p "$d/home" "$d/cfg"
cat > "$d/foot.ini" <<'EOF'
[key-bindings]
primary-paste=none
clipboard-copy=Control+Insert
clipboard-paste=Shift+Insert
EOF
cat > "$d/run.sh" <<EOF
cd "$d"
exec env HOME="$d/home" XDG_CONFIG_HOME="$d/cfg" TERN_LEADER=/dev/null "$tern" a.txt
EOF
chmod +x "$d/run.sh"

fails=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1"; printf '  want %q\n  got  %q\n' "$2" "$3"; fails=$((fails + 1)); fi; }
keys() { wtype -s 300 -d 30 "$1"; sleep 0.5; }
cmdv() { wtype -s 300 -d 30 "$1" -M shift -k Insert -m shift -s 300 -d 30 "${2:-}"; sleep 0.5; }
save() { keys $'\x1b:w\r'; cat "$d/a.txt"; echo .; }
copy() { printf '%s' "$1" | wl-copy >/dev/null 2>&1; }
reset() { printf 'one two\nthree\n' > "$d/a.txt"; keys $'\x1b:e!\rgg0'; }

printf 'one two\nthree\n' > "$d/a.txt"
foot --config="$d/foot.ini" -- "$d/run.sh" &
gpid=$!
trap 'kill $gpid 2>/dev/null; wl-copy --clear >/dev/null 2>&1; rm -rf "$d"' EXIT
sleep 3

reset
keys yy
check 'yy copies the line to the Wayland clipboard, newline and all' $'one two\n.' "$(wl-paste -n; echo .)"
cmdv j
a=$(save)
reset
keys yyjp
b=$(save)
check 'Cmd+V after yy puts what p puts' "$b" "$a"
check 'which is the line, below' $'one two\nthree\none two\n.' "$a"

reset
copy EXT
keys p
check 'p puts what another program copied' $'oEXTne two\nthree\n.' "$(save)"
reset
copy EXT
cmdv 0
check 'Cmd+V in normal mode puts the same' $'oEXTne two\nthree\n.' "$(save)"

reset
cmdv wi $'\x1b'
check 'Cmd+V in insert mode inserts at the cursor' $'one EXTtwo\nthree\n.' "$(save)"

reset
copy $'L1\nL2\n'
cmdv 0
check 'Cmd+V of copied lines puts them below' $'one two\nL1\nL2\nthree\n.' "$(save)"

if [ $fails -gt 0 ]; then
  command -v grim >/dev/null && grim /tmp/tern-clip-e2e-fail.png && echo 'screen: /tmp/tern-clip-e2e-fail.png'
  exit 1
fi
echo 'clipboard e2e: all checks pass'
