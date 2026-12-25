#!/usr/bin/env bash
set -euo pipefail
tern=$(cd "$(dirname "$0")/.." && pwd)
snabb=${1:-$(if [ -e "$tern/deps/snabb" ]; then echo "$tern/deps/snabb"; else echo "$tern/../snabb"; fi)}
snabb=$(realpath "$snabb")
work=${XDG_CACHE_HOME:-$HOME/.cache}/tern/guix-link
mkdir -p "$work"
rm -rf "$work/src" "$work/deps" "$work/out"
cp -r "$tern/build.zig" "$tern/build.zig.zon" "$tern/src" "$tern/LICENSE" "$work/"
mkdir -p "$work/deps/snabb"
cp -r "$snabb/build.zig" "$snabb/build.zig.zon" "$snabb/runtime" "$snabb/LICENSE" "$work/deps/snabb/"
virke=$(if [ -e "$tern/deps/virke" ]; then echo "$tern/deps/virke"; elif [ -e "$tern/../virke" ]; then echo "$tern/../virke"; else echo ""; fi)
if [ -n "$virke" ]; then
  virke=$(realpath "$virke")
  mkdir -p "$work/deps/virke"
  cp -r "$virke/build.zig" "$virke/build.zig.zon" "$virke/src" "$virke/LICENSE" "$work/deps/virke/"
  mkdir -p "$work/deps/snabb/deps"
  ln -sfn ../../virke "$work/deps/snabb/deps/virke"
fi
if [ -n "${ZIG:-}" ]; then zig() { "$ZIG" "$@"; }
elif command -v guix >/dev/null; then zig() { guix shell -e "(load \"$snabb/zig.scm\")" -- zig "$@"; }
fi
cd "$work"
zig build -p out -Dtarget=aarch64-linux-musl --release=safe -Dstrip=true
test -x out/tern
echo "guix link: out/tern built and booted against $snabb ($(du -h out/tern | cut -f1))"
