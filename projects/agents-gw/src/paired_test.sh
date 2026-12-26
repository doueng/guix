#!/bin/sh
# What Shepherd is told in each state of the key files: 78 until a phone and a laptop key are
# there, 1 when they are damaged, 0 when serve can start.
gw=$1
AGENTS_GW_CONFIG=$(mktemp -d)
XDG_RUNTIME_DIR=$AGENTS_GW_CONFIG
export AGENTS_GW_CONFIG XDG_RUNTIME_DIR
trap 'rm -rf "$AGENTS_GW_CONFIG"' EXIT
failed=0

expect() {
    "$gw" "$2"
    code=$?
    [ "$code" = "$1" ] || { echo "FAIL $3: $2 exited $code, not $1"; failed=1; }
}

expect 78 paired 'nothing there'
expect 78 serve 'nothing there'
"$gw" pair iphone "$(printf '%064d' 1)"
expect 78 paired 'no laptop key'
expect 78 serve 'no laptop key'
"$gw" keygen
expect 0 paired 'paired'
rm "$AGENTS_GW_CONFIG/phones"
expect 78 paired 'no phone'
echo nonsense > "$AGENTS_GW_CONFIG/phones"
expect 1 paired 'damaged phones'
expect 1 serve 'damaged phones'
exit $failed
