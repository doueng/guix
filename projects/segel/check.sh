#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

export ZIG_GLOBAL_CACHE_DIR="${ZIG_GLOBAL_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/zig}"
VARV_CACHE="${VARV_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/varv}"

FAST_MODE=0
FRESH="${FRESH:-0}"
SUBCMD=""
export SEGEL_PERF=
for arg in "$@"; do
  case "$arg" in
    --fast) FAST_MODE=1 ;;
    --fresh) FRESH=1 ;;
    perf) export SEGEL_PERF=1 ;;
    build|guix) SUBCMD="$arg" ;;
    *) echo 'usage: ./check.sh [--fast] [--fresh] [perf|build|guix]'; exit 2 ;;
  esac
done

echo '== snabb only (snabb-only: no Python, no bb)'
if command -v snabb-only >/dev/null; then snabb-only; else echo 'SKIPPED: no snabb-only on PATH'; fi

unset WAYLAND_DISPLAY SEGEL_SOCKET HYPRLAND_INSTANCE_SIGNATURE SWAYSOCK
export RODER_SOCKET="/tmp/segel-test-roder-$$.sock"
export XDG_CONFIG_HOME="/tmp/segel-check-config-$$"

for dep in snabb virke; do
  if [ ! -e "deps/$dep" ]; then
    for d in "../$dep" "../../../$dep" "$HOME/projects/$dep"; do
      if [ -d "$d" ]; then mkdir -p deps && ln -sfn "$(cd "$d" && pwd)" "deps/$dep"; break; fi
    done
  fi
done

resolve_zig() {
  if [ -n "${ZIG:-}" ]; then
    ZIG_BIN="$ZIG"
    return
  fi
  local zig_scm="${1:-}"
  if [ -n "$zig_scm" ] && [ -e "$zig_scm" ] && command -v guix >/dev/null; then
    local scm_real hash cache_file cached
    scm_real=$(realpath "$zig_scm")
    hash=$(sha256sum "$scm_real" | cut -d' ' -f1)
    cache_file="$VARV_CACHE/tools/zig-$hash"
    if [ "$FRESH" != 1 ] && [ -f "$cache_file" ]; then
      cached=$(cat "$cache_file")
      if [ -x "$cached" ]; then
        ZIG_BIN="$cached"
        return
      fi
    fi
    cached=$(guix shell -e "(load \"$scm_real\")" -- sh -c 'command -v zig')
    if [ -x "$cached" ]; then
      mkdir -p "$(dirname "$cache_file")"
      local tmp="$cache_file.tmp.$$"
      printf '%s\n' "$cached" > "$tmp" && mv -f "$tmp" "$cache_file"
      ZIG_BIN="$cached"
      return
    fi
  fi
  ZIG_BIN=$(command -v zig)
}
resolve_zig "$PWD/deps/snabb/zig.scm"
zig() { "$ZIG_BIN" "$@"; }

GUIX_PKGS=(glslang wayland wayland-protocols wlr-protocols libxkbcommon mesa freetype fontconfig harfbuzz font-google-noto-emoji libjpeg-turbo libdrm dbus libnotify pkg-config pipewire wireplumber)
SEGEL_ENV_SH=""
ensure_segel_env() {
  [ -n "$SEGEL_ENV_SH" ] && return
  if ! command -v guix >/dev/null || [ ! -e deps/snabb/zig.scm ]; then return; fi
  local zig_scm guix_ref key cache_file first_dir tmp
  zig_scm=$(realpath "$PWD/deps/snabb/zig.scm")
  guix_ref=$(readlink -f "$HOME/.config/guix/current" 2>/dev/null || readlink -f "$(command -v guix)")
  key=$({ sha256sum "$zig_scm"; printf '%s\n' "$guix_ref" "${GUIX_PKGS[@]}"; } | sha256sum | cut -d' ' -f1)
  cache_file="$VARV_CACHE/tools/segel-env-$key.sh"
  if [ "$FRESH" != 1 ] && [ -f "$cache_file" ]; then
    first_dir=$(sed -n 's/^export PATH="\([^:$"]*\).*/\1/p' "$cache_file" | head -n 1)
    if [ -n "$first_dir" ] && [ -d "$first_dir" ]; then
      SEGEL_ENV_SH="$cache_file"
      return
    fi
  fi
  mkdir -p "$(dirname "$cache_file")"
  tmp="$cache_file.tmp.$$"
  guix shell -e "(load \"$zig_scm\")" "${GUIX_PKGS[@]}" --search-paths > "$tmp"
  mv -f "$tmp" "$cache_file"
  SEGEL_ENV_SH="$cache_file"
}
run_in_env() {
  ensure_segel_env
  if [ -n "$SEGEL_ENV_SH" ]; then
    (
      # shellcheck disable=SC1090
      . "$SEGEL_ENV_SH"
      "$@"
    )
  else
    "$@"
  fi
}

resolve_z3() {
  if [ -n "${MALM_Z3:-}" ] && [ -x "$MALM_Z3" ]; then return; fi
  local found
  found=$(command -v z3 || true)
  if [ -n "$found" ] && [ -x "$found" ]; then
    MALM_Z3=$(realpath "$found")
    export MALM_Z3
    return
  fi
  local guix_ref z3_key cache_file
  guix_ref=$(readlink -f "$HOME/.config/guix/current" 2>/dev/null || readlink -f "$(command -v guix 2>/dev/null || echo guix)")
  z3_key=$(printf '%s\n' "$guix_ref" | sha256sum | cut -d' ' -f1)
  cache_file="$VARV_CACHE/tools/z3-$z3_key"
  if [ "$FRESH" != 1 ] && [ -f "$cache_file" ]; then
    found=$(cat "$cache_file")
    if [ -x "$found" ]; then
      MALM_Z3="$found"
      export MALM_Z3
      return
    fi
  fi
  if command -v guix >/dev/null; then
    found=$(guix shell z3 -- sh -c 'command -v z3' 2>/dev/null || true)
    if [ -n "$found" ] && [ -x "$found" ]; then
      MALM_Z3=$(realpath "$found")
      export MALM_Z3
      mkdir -p "$(dirname "$cache_file")"
      local tmp="$cache_file.tmp.$$"
      printf '%s\n' "$MALM_Z3" > "$tmp" && mv -f "$tmp" "$cache_file"
    fi
  fi
}

malm_closure_hash() {
  local root="$1"
  local -A seen=()
  local queue=("$(realpath "$root")")
  local files=()
  while [ "${#queue[@]}" -gt 0 ]; do
    local cur="${queue[0]}"
    queue=("${queue[@]:1}")
    [ -n "${seen[$cur]:-}" ] && continue
    seen[$cur]=1
    files+=("$cur")
    local dir dep cand
    dir=$(dirname "$cur")
    while IFS= read -r dep; do
      [ -z "$dep" ] && continue
      cand="$dir/$dep"
      if [ -f "$cand" ]; then
        queue+=("$(realpath "$cand")")
      elif [ -f "src/$dep" ]; then
        queue+=("$(realpath "src/$dep")")
      fi
    done < <(sed -n 's/^[[:space:]]*(use[[:space:]]*"\([^"]*\.malm\)".*/\1/p' "$cur")
  done
  printf '%s\n' "${files[@]}" | LC_ALL=C sort | while IFS= read -r f; do
    printf '%s ' "$(basename "$f")"
    sha256sum < "$f"
  done | sha256sum | cut -d' ' -f1
}

malm_compiler_fp() {
  local bin_real malm_src
  bin_real=$(realpath "$1")
  malm_src="$(dirname "$bin_real")/../src/malm"
  {
    printf '%s\n' "$bin_real"
    command -v snabb >/dev/null && realpath "$(command -v snabb)"
    if [ -d "$malm_src" ]; then
      find "$malm_src" -type f -name '*.clj' | LC_ALL=C sort | while IFS= read -r f; do
        printf '%s ' "$(basename "$f")"
        sha256sum < "$f"
      done
    fi
  } | sha256sum | cut -d' ' -f1
}

malm_manifest_of() {
  local rel=${1#src/}
  printf 'specs/malm/%s.edn\n' "${rel%.malm}"
}

malm_cmd=${MALM:-$(command -v malm || true)}
[ -z "$malm_cmd" ] && [ -x ../malm/bin/malm ] && malm_cmd=$PWD/../malm/bin/malm
[ -z "$malm_cmd" ] && [ -x ../../../malm/bin/malm ] && malm_cmd=$PWD/../../../malm/bin/malm
[ -z "$malm_cmd" ] && [ -x "$HOME/projects/malm/bin/malm" ] && malm_cmd=$HOME/projects/malm/bin/malm

run_malm_checks() {
  echo "== 1a. Malm modules match their sources (malm emit-module)"
  if [ -z "$malm_cmd" ]; then
    echo "SKIPPED: no malm (set MALM, or put projects/malm beside segel)"
    return 0
  fi
  resolve_z3
  local malm_fp malm_cas
  malm_fp=$(malm_compiler_fp "$malm_cmd")
  malm_cas="$VARV_CACHE/cas/malm"
  mkdir -p "$malm_cas"
  while read -r src gen; do
    local closure emit_key fresh
    closure=$(malm_closure_hash "$src")
    emit_key=$(printf 'v1-emit\n%s\n%s\n%s\n--rt malm_rt\n' "$closure" "$([ -f "$gen" ] && sha256sum < "$gen" || echo missing)" "$malm_fp" | sha256sum | cut -d' ' -f1)
    if [ "$FRESH" != 1 ] && [ -f "$malm_cas/emit-$emit_key.ok" ]; then
      echo "$gen matches $src (cached)"
    else
      fresh=$(mktemp)
      "$malm_cmd" emit-module "$src" -o "$fresh" --rt malm_rt
      if ! diff -u "$gen" "$fresh"; then
        rm -f "$fresh"
        echo "FAIL: $gen is stale; run zig build malm -Dmalm=$malm_cmd"
        exit 1
      fi
      rm -f "$fresh"
      echo "$gen matches $src"
      touch "$malm_cas/emit-$emit_key.ok"
    fi
  done < <(sed -n 's/^ *\.{ "\(src\/[^"]*\.malm\)", "\(src\/[^"]*\.zig\)" },$/\1 \2/p' build.zig)

  echo "== 1b. Malm proofs hold and match specs/malm (cached per-module malm verify)"
  local verified
  verified=$(sed -n '/^pub const verified_malm_modules/,/^};/s/^ *"\(src\/[^"]*\.malm\)",$/\1/p' build.zig)
  while IFS= read -r src; do
    [ -z "$src" ] && continue
    local closure ver_key want got remake
    closure=$(malm_closure_hash "$src")
    want=$(malm_manifest_of "$src")
    remake="MALM_Z3=${MALM_Z3:-z3} $malm_cmd verify $src -I src --manifest-out $want"
    if [ ! -f "$want" ]; then
      echo "FAIL: $src has no recorded proofs; run mkdir -p $(dirname "$want") && $remake"
      exit 1
    fi
    ver_key=$(printf 'v2-verify\n%s\n%s\n%s\n%s\n%s\n-I src --manifest --expect-manifest\n' "$closure" "$(sha256sum < "$want")" "$malm_fp" "${MALM_Z3:-z3}" "${MALM_Z3_RLIMIT:-}" | sha256sum | cut -d' ' -f1)
    if [ "$FRESH" != 1 ] && [ -f "$malm_cas/verify-$ver_key.ok" ]; then
      echo "  ok   verify $src (cached)"
    else
      got=$(mktemp)
      if ! "$malm_cmd" verify "$src" -I src --manifest --expect-manifest "$want" --manifest-out "$got"; then
        rm -f "$got"
        echo "FAIL: $src: a counterexample, or a proof weaker than $want records"
        exit 1
      fi
      if ! diff -u "$want" "$got"; then
        rm -f "$got"
        echo "FAIL: $want is stale; if the change above is meant, run $remake"
        exit 1
      fi
      rm -f "$got"
      touch "$malm_cas/verify-$ver_key.ok"
    fi
  done <<< "$verified"

  while IFS= read -r want; do
    src=src/${want#specs/malm/}
    if ! grep -qxF "${src%.edn}.malm" <<< "$verified"; then
      echo "FAIL: $want records proofs of ${src%.edn}.malm, which build.zig's verified_malm_modules no longer names"
      exit 1
    fi
  done < <(find specs/malm -name '*.edn' | LC_ALL=C sort)
}

run_malm_quint() {
  if [ -z "$malm_cmd" ]; then return 0; fi
  resolve_z3
  local malm_fp malm_cas quint_real
  malm_fp=$(malm_compiler_fp "$malm_cmd")
  malm_cas="$VARV_CACHE/cas/malm"
  mkdir -p "$malm_cas"
  quint_real=$(command -v quint >/dev/null && realpath "$(command -v quint)" || echo "no-quint")
  echo "== 1b. Router machine holds (malm quint)"
  local m closure q_key out
  for m in src/input/router.malm; do
    closure=$(malm_closure_hash "$m")
    q_key=$(printf 'v1-quint\n%s\n%s\n%s\n%s\n-I src\n' "$closure" "$malm_fp" "${MALM_Z3:-z3}" "$quint_real" | sha256sum | cut -d' ' -f1)
    if [ "$FRESH" != 1 ] && [ -f "$malm_cas/quint-$q_key.ok" ]; then
      echo "  ok   quint $m (cached)"
    else
      out=$("$malm_cmd" quint "$m" -I src) || { echo "$out"; exit 1; }
      echo "$out" | tail -n 3
      case $out in *quint:OK*smt-inductive:PROVED*pbt:PASS*) ;; *) echo "FAIL: $m: want quint:OK smt-inductive:PROVED pbt:PASS"; exit 1 ;; esac
      touch "$malm_cas/quint-$q_key.ok"
    fi
  done
}

run_parinfer_check() {
  echo '== parinfer-stable'
  local pi="${PARINFER_BB:-}"
  [ -z "$pi" ] && [ -f "$HOME/guix/desktop/build/checks/parinfer.bb" ] && pi="$HOME/guix/desktop/build/checks/parinfer.bb"
  if [ -n "$pi" ] && [ -f "$pi" ]; then snabb "$pi" --root .
  else echo 'SKIPPED: no parinfer.bb'; fi
}

if [ "$SUBCMD" = build ]; then
  run_in_env zig build -p build --release -Dstrip=true
  exit
fi

guix_recipe_build() {
  if command -v guix >/dev/null; then
    guix build -f guix.scm
  else
    echo "SKIPPED: guix not on PATH"
  fi
}

if [ "$SUBCMD" = guix ]; then
  guix_recipe_build
  exit
fi

echo "== 0. Tests wait through test/patience.clj, not on deadlines of their own"
if grep -nE '\(\+ \((System/(currentTimeMillis|nanoTime)|now|now-ms)\)' test/*.clj test/*.bb | grep -v '^test/patience\.clj:'; then
  echo 'FAIL: wait with segel.patience/until, or pump a fixed time with segel.patience/for-ms'
  exit 1
fi

if grep -nE '"/tmp' test/*.clj test/*_e2e.bb test/fake_greetd.bb; then
  echo 'FAIL: a fixed /tmp path is shared with every other check: use segel.scratch/dir or fs/create-temp-dir'
  exit 1
fi

if [ "$FAST_MODE" = 1 ]; then
  run_parinfer_check

  echo "== 1a. Event versions match the protocol XML (src/native/wl_event_since.sh)"
  run_in_env src/native/wl_event_since.sh | diff -u src/native/wl_event_since.zig - ||
    { echo "FAIL: src/native/wl_event_since.zig is stale; src/native/wl_event_since.sh says how to make it"; exit 1; }

  run_malm_checks

  echo "== 1. Zig unit & invariant tests (Debug)"
  SEGEL_TOUCH_CORPUS=$(mktemp -d /tmp/segel-touch-corpus-XXXXXX)
  export SEGEL_TOUCH_CORPUS
  snabb test/touch_corpus.bb build "$SEGEL_TOUCH_CORPUS"
  zig build test
  for m in test/sim_mutants/T*.diff; do
    patch -s -R -p1 --dry-run < "$m" > /dev/null || { echo "$m no longer reverts cleanly: refresh it from the fix"; exit 1; }
  done
  rm -rf "$SEGEL_TOUCH_CORPUS"
  unset SEGEL_TOUCH_CORPUS

  echo "== 1e. Pure Zig+Malm native tests (Debug, link_libc = false)"
  zig build native-test

  echo "== 3. Clojure unit, layout, FTS5 & compat tests (Debug build/fast/segel)"
  zig build -p build/fast -Dnative_gpu=false -Dimage=false
  ./build/fast/segel --eval '(load-file "test/clj_tests.clj")'

  echo "== segel fast checks pass"
  exit 0
fi

OUT=$(mktemp -d /tmp/segel-check-XXXXXX)
trap '[ $? -ne 0 ] || rm -rf "$OUT"' EXIT
export HEADLESS_OUT="$OUT/headless" TABMOTION_OUT="$OUT/tabmotion" GLASS_OUT="$OUT/glass"

echo "== 1. Zig unit & invariant tests"
SEGEL_TOUCH_CORPUS=$(mktemp -d /tmp/segel-touch-corpus-XXXXXX)
export SEGEL_TOUCH_CORPUS
snabb test/touch_corpus.bb build "$SEGEL_TOUCH_CORPUS"
zig build test
for m in test/sim_mutants/T*.diff; do
  patch -s -R -p1 --dry-run < "$m" > /dev/null || { echo "$m no longer reverts cleanly: refresh it from the fix"; exit 1; }
done
rm -rf "$SEGEL_TOUCH_CORPUS"
unset SEGEL_TOUCH_CORPUS

echo "== 1a. Event versions match the protocol XML (src/native/wl_event_since.sh)"
run_in_env src/native/wl_event_since.sh | diff -u src/native/wl_event_since.zig - ||
  { echo "FAIL: src/native/wl_event_since.zig is stale; src/native/wl_event_since.sh says how to make it"; exit 1; }

run_malm_checks
run_malm_quint

echo "== 1b. Microbenchmarks allocate nothing (zig build check-allocations)"
zig build check-allocations
if [ -n "$SEGEL_PERF" ]; then
  echo "== 1c. Microbenchmarks against bench/baseline.json (zig build perf)"
  zig build perf
fi

echo "== 1d. GLSL ES shaders compile offline (zig build glsl-check)"
run_in_env zig build glsl-check

echo "== 2. ReleaseSafe build + pre-booted core image"
run_in_env zig build -p build --release -Dstrip=true
echo "== 2b. Guix recipe build (guix build -f guix.scm)"
guix_recipe_build

echo "== 2b'. Build E2E protocol bindings & C test clients"
run_in_env sh -c '
  set -e
  mkdir -p build
  WP=$(pkg-config --variable=pkgdatadir wayland-protocols)
  WLR=$(pkg-config --variable=pkgdatadir wlr-protocols)
  gen() { wayland-scanner client-header "$1" "build/$2-client-protocol.h" && wayland-scanner private-code "$1" "build/$2-client-protocol.c"; }
  gen "$WP/stable/xdg-shell/xdg-shell.xml" xdg-shell
  gen "$WP/unstable/xdg-decoration/xdg-decoration-unstable-v1.xml" xdg-decoration-unstable-v1
  gen "$WLR/unstable/wlr-virtual-pointer-unstable-v1.xml" wlr-virtual-pointer-unstable-v1
  gen "$WP/staging/xdg-activation/xdg-activation-v1.xml" xdg-activation-v1
  gen "$WP/staging/xdg-toplevel-tag/xdg-toplevel-tag-v1.xml" xdg-toplevel-tag-v1
  gen "$WP/unstable/pointer-gestures/pointer-gestures-unstable-v1.xml" pointer-gestures-unstable-v1
  gen "$WP/staging/cursor-shape/cursor-shape-v1.xml" cursor-shape-v1
  gen "$WP/unstable/tablet/tablet-unstable-v2.xml" tablet-unstable-v2
  gen protocols/virtual-keyboard-unstable-v1.xml virtual-keyboard-unstable-v1
  gen "$WP/stable/viewporter/viewporter.xml" viewporter
  gen "$WP/staging/fractional-scale/fractional-scale-v1.xml" fractional-scale-v1
  gen "$WP/stable/linux-dmabuf/linux-dmabuf-v1.xml" linux-dmabuf-v1
  gen "$WP/stable/presentation-time/presentation-time.xml" presentation-time
  gen "$WP/staging/ext-idle-notify/ext-idle-notify-v1.xml" ext-idle-notify-v1
  gen "$WP/unstable/idle-inhibit/idle-inhibit-unstable-v1.xml" idle-inhibit-unstable-v1
  gen "$WP/unstable/relative-pointer/relative-pointer-unstable-v1.xml" relative-pointer-unstable-v1
  gen "$WP/unstable/pointer-constraints/pointer-constraints-unstable-v1.xml" pointer-constraints-unstable-v1
  gen "$WP/unstable/keyboard-shortcuts-inhibit/keyboard-shortcuts-inhibit-unstable-v1.xml" keyboard-shortcuts-inhibit-unstable-v1
  gen "$WP/staging/xdg-system-bell/xdg-system-bell-v1.xml" xdg-system-bell-v1
  gen protocols/wlr-output-power-management-unstable-v1.xml wlr-output-power-management-unstable-v1
  gen "$WLR/unstable/wlr-foreign-toplevel-management-unstable-v1.xml" wlr-foreign-toplevel-management-unstable-v1
  gen "$WP/staging/ext-foreign-toplevel-list/ext-foreign-toplevel-list-v1.xml" ext-foreign-toplevel-list-v1
  gen "$WP/staging/linux-drm-syncobj/linux-drm-syncobj-v1.xml" linux-drm-syncobj-v1
  WL=$(pkg-config --cflags --libs wayland-client)
  zig cc -O2 -Ibuild test/scene_client.c build/xdg-shell-client-protocol.c build/xdg-activation-v1-client-protocol.c build/xdg-toplevel-tag-v1-client-protocol.c $WL -o build/scene_client
  zig build-exe -O ReleaseSafe --dep sgtg2 --dep sys -Mroot=test/sgtg2_mock_inbox.zig -Msgtg2=deps/virke/src/sgtg2.zig -Msys=deps/virke/src/sys.zig -femit-bin=build/sgtg2_mock_inbox
  zig cc -O2 -Ibuild test/pointer_probe.c build/xdg-shell-client-protocol.c build/pointer-gestures-unstable-v1-client-protocol.c build/cursor-shape-v1-client-protocol.c build/tablet-unstable-v2-client-protocol.c $WL -o build/pointer_probe
  zig cc -O2 -Ibuild test/wl_client.c build/xdg-shell-client-protocol.c build/xdg-decoration-unstable-v1-client-protocol.c $WL -o build/wl_client
  zig cc -O2 -Ibuild test/vptr_client.c build/wlr-virtual-pointer-unstable-v1-client-protocol.c $WL -o build/vptr_client
  zig cc -O2 test/ctl_rtt.c -o build/ctl_rtt
  zig cc -O2 -Ibuild test/vkbd_hold.c build/virtual-keyboard-unstable-v1-client-protocol.c $WL $(pkg-config --cflags --libs xkbcommon) -o build/vkbd_hold
  zig cc -O2 -Ibuild test/pattern_client.c build/xdg-shell-client-protocol.c build/viewporter-client-protocol.c build/fractional-scale-v1-client-protocol.c $WL -o build/pattern_client
  zig cc -O2 -Ibuild test/gesture_client.c build/xdg-shell-client-protocol.c build/pointer-gestures-unstable-v1-client-protocol.c $WL -o build/gesture_client
  zig cc -O2 -Ibuild test/popup_client.c build/xdg-shell-client-protocol.c $WL -o build/popup_client
  zig cc -O2 -Ibuild test/dmabuf_client.c build/xdg-shell-client-protocol.c build/linux-dmabuf-v1-client-protocol.c build/viewporter-client-protocol.c build/fractional-scale-v1-client-protocol.c $(pkg-config --cflags --libs wayland-client gbm libdrm) -o build/dmabuf_client
  zig cc -O2 -Ibuild test/positioner_client.c build/xdg-shell-client-protocol.c build/presentation-time-client-protocol.c $WL -o build/positioner_client
  zig cc -O2 -Ibuild test/presence_client.c build/xdg-shell-client-protocol.c build/ext-idle-notify-v1-client-protocol.c build/idle-inhibit-unstable-v1-client-protocol.c build/wlr-virtual-pointer-unstable-v1-client-protocol.c build/relative-pointer-unstable-v1-client-protocol.c build/pointer-constraints-unstable-v1-client-protocol.c build/keyboard-shortcuts-inhibit-unstable-v1-client-protocol.c build/xdg-system-bell-v1-client-protocol.c build/wlr-output-power-management-unstable-v1-client-protocol.c build/wlr-foreign-toplevel-management-unstable-v1-client-protocol.c build/ext-foreign-toplevel-list-v1-client-protocol.c build/xdg-activation-v1-client-protocol.c $WL -lm -o build/presence_client
  zig cc -O2 -Ibuild test/syncobj_client.c build/xdg-shell-client-protocol.c build/linux-dmabuf-v1-client-protocol.c build/linux-drm-syncobj-v1-client-protocol.c $(pkg-config --cflags --libs wayland-client gbm libdrm egl glesv2) -o build/syncobj_client
'

echo "== 2c. C-lib-free segel: gate 2's GPU build and a soft one link no wlroots,"
echo "   wayland-server, libinput, xkbcommon, pixman or libdrm; a tagged client maps, tiles, focuses,"
echo "   answers segel ctl, renders its pixels and the pointer, and closes (test/native_full_e2e.clj);"
echo "   raw evdev scroll/DWT/cursor-visibility/trace-replay + damage-check pass (test/scroll_cursor_e2e.clj);"
echo "   an SGTG v2 producer repaints only its window, nothing idle or hidden (test/sgtg2_damage_e2e.clj);"
echo "   segel-native's render smoke draws Liquid Glass alike on SoftRaster and GLES"
NF_DIR=$(mktemp -d /tmp/segel-native-full-XXXXXX)
run_in_env sh -c '
  set -e
  zig build -p "$1/soft" -Dnative_gpu=false --release=safe
  for gpu in false true; do
    if [ $gpu = true ]; then out=$PWD/build; else out=$1/soft; fi
    if readelf -d "$out/segel" | grep NEEDED | grep -E "wlroots|wayland-server|libinput|xkbcommon|pixman|libdrm"; then
      echo "FAIL: segel (gpu=$gpu) links a library it must not"; exit 1
    fi
    mkdir -p -m 700 "$1/rt-$gpu"
    env -u WAYLAND_DISPLAY XDG_RUNTIME_DIR="$1/rt-$gpu" XDG_STATE_HOME="$1/state-$gpu" SEGEL_SCENE_CLIENT=build/scene_client \
      SEGEL_BIN="$out/segel" NATIVE_FULL_SHOT="$1/frame-$gpu.ppm" \
      "$out/segel" --headless-eval "(load-file \"test/native_full_e2e.clj\")"
    env -u WAYLAND_DISPLAY XDG_RUNTIME_DIR="$1/rt-$gpu" XDG_STATE_HOME="$1/state-$gpu" SEGEL_POINTER_PROBE=build/pointer_probe \
      SEGEL_BIN="$out/segel" \
      "$out/segel" --headless-eval "(load-file \"test/scroll_cursor_e2e.clj\")"
    env -u WAYLAND_DISPLAY XDG_RUNTIME_DIR="$1/rt-$gpu" XDG_STATE_HOME="$1/state-$gpu" SEGEL_SCENE_CLIENT=build/scene_client \
      SEGEL_SGTG2_MOCK=build/sgtg2_mock_inbox \
      "$out/segel" --headless-eval "(load-file \"test/sgtg2_damage_e2e.clj\")"
  done
  zig build build-native -p "$1/native" -Dnative_gpu=true
  "$1/native/segel-native" --headless-soft
  "$1/native/segel-native" --headless-egl
' sh "$NF_DIR"

echo "== 4. Quint formal verification (2,000 traces x 40 steps)"
if command -v quint >/dev/null; then
  quint run --max-samples=2000 --max-steps=40 --invariant=allInvariants specs/quint/segel.qnt | tail -n 6
  quint test --main=idle specs/quint/idle.qnt | tail -n 3
  quint run --max-samples=2000 --max-steps=40 --invariant=allInvariants specs/quint/idle.qnt | tail -n 3
  quint test --main=activation specs/quint/activation.qnt | tail -n 3
  quint run --max-samples=2000 --max-steps=30 --invariant=allInvariants specs/quint/activation.qnt | tail -n 3
  quint run --max-samples=2000 --max-steps=40 --invariant=allInvariants specs/quint/sgtg2_triple.qnt | tail -n 6
else
  echo "SKIPPED: quint not on PATH"
fi

# shellcheck source=test/gates.sh
. test/gates.sh

run_e2e_parallel() {
  local jobs="${SEGEL_E2E_JOBS:-3}"
  [ -n "$SEGEL_PERF" ] && jobs=1
  echo "== Running isolated headless E2E gates (SEGEL_E2E_JOBS=$jobs)"
  local log_dir="$OUT/parallel-logs"
  mkdir -p "$log_dir"
  local pids=() names=() logs=() rc=0 spec name fn log rt
  for spec in "$@"; do
    name="${spec%%::*}"
    fn="${spec#*::}"
    while [ "$(jobs -rp | wc -l)" -ge "$jobs" ]; do
      sleep 0.1
    done
    log="$log_dir/$name.log"
    rt="$OUT/rt-$name"
    mkdir -p -m 700 "$rt"
    (
      export XDG_RUNTIME_DIR="$rt"
      export XDG_CONFIG_HOME="$OUT/cfg-$name"
      export XDG_STATE_HOME="$OUT/state-$name"
      mkdir -p "$XDG_CONFIG_HOME" "$XDG_STATE_HOME"
      "$fn"
    ) >"$log" 2>&1 &
    pids+=("$!")
    names+=("$name")
    logs+=("$log")
  done
  local i st
  for i in "${!pids[@]}"; do
    st=0
    wait "${pids[$i]}" || st=$?
    cat "${logs[$i]}"
    if [ "$st" -ne 0 ]; then
      echo "FAIL: parallel gate ${names[$i]} exited with $st"
      rc=$st
    fi
  done
  return "$rc"
}

run_e2e_parallel "${SEGEL_GATES[@]}"

echo "== 2d. Real Chrome scroll + cursor-visibility E2E (evdev injection, Google Chrome flatpak)"
set +e
run_in_env env SEGEL_BIN=build/segel snabb test/chrome_scroll_e2e.bb
chrome_scroll_rc=$?
set -e
if [ "$chrome_scroll_rc" -eq 77 ]; then echo "SKIPPED: no com.google.Chrome flatpak"; elif [ "$chrome_scroll_rc" -ne 0 ]; then exit "$chrome_scroll_rc"; fi

echo "== 2e. Real Chrome click accuracy, windowed and fullscreen (T615: a click lands on the pixel drawn under the pointer)"
set +e
run_in_env env SEGEL_BIN=build/segel snabb test/chrome_click_e2e.bb
chrome_click_rc=$?
set -e
if [ "$chrome_click_rc" -eq 77 ]; then echo "SKIPPED: no com.google.Chrome flatpak"; elif [ "$chrome_click_rc" -ne 0 ]; then exit "$chrome_click_rc"; fi

echo "== 2f. Real Chrome omnibox dropdown (a subsurface showing a box of a taller buffer) is drawn at the size Chrome asks for"
set +e
run_in_env env SEGEL_BIN=build/segel snabb test/chrome_omnibox_e2e.bb
chrome_omnibox_rc=$?
set -e
if [ "$chrome_omnibox_rc" -eq 77 ]; then echo "SKIPPED: no com.google.Chrome flatpak"; elif [ "$chrome_omnibox_rc" -ne 0 ]; then exit "$chrome_omnibox_rc"; fi

echo "== 14. segel under netem (Hegel properties, every repro; SEGEL_NETEM_CASES=N for a long run)"
if ! command -v uv >/dev/null || ! command -v python3 >/dev/null; then
  echo "SKIPPED: test/netem needs uv and python3"
elif ! unshare -rn true 2>/dev/null; then
  echo "SKIPPED: test/netem needs unprivileged user namespaces (unshare -rn)"
elif [ -n "${SEGEL_NETEM_CASES:-}" ]; then
  SEGEL_BIN=build/segel snabb test/netem/run.bb --cases "$SEGEL_NETEM_CASES"
else
  SEGEL_BIN=build/segel snabb test/netem/run.bb self-test
fi

echo "== 18. Real KMS on vkms: dmabuf feedback, direct scanout, overlay plane"
run_in_env env SEGEL_BIN=build/segel DMABUF_CLIENT=build/dmabuf_client snabb test/vkms_e2e.bb

echo "== 20. Real Chrome menus and bubbles under headless segel (Google Chrome flatpak)"
set +e
run_in_env env SEGEL_BIN=build/segel VKBD=build/vkbd_hold snabb test/chrome_popup_e2e.bb
chrome_rc=$?
set -e
if [ "$chrome_rc" -eq 77 ]; then echo "SKIPPED: no com.google.Chrome flatpak"; elif [ "$chrome_rc" -ne 0 ]; then exit "$chrome_rc"; fi

echo "== 20b. Chrome's fullscreen notice hides (presentation feedback, Google Chrome flatpak)"
set +e
run_in_env env SEGEL_BIN=build/segel VKBD=build/vkbd_hold snabb test/chrome_fullscreen_e2e.bb
chrome_rc=$?
set -e
if [ "$chrome_rc" -eq 77 ]; then echo "SKIPPED: no com.google.Chrome flatpak"; elif [ "$chrome_rc" -ne 0 ]; then exit "$chrome_rc"; fi

echo "== 25. Liquid Glass and damage-limited redraws (real foot, GPU budget)"
run_in_env env SEGEL_BIN=build/segel POPUP_CLIENT=build/popup_client ./build/segel --headless-eval '(load-file "test/glass_e2e.clj")'

echo "== 26. Explicit sync: no client buffer shown before its acquire point signals (T420)"
run_in_env env SYNCOBJ_CLIENT=build/syncobj_client ./build/segel --headless-eval '(load-file "test/syncobj_e2e.clj")'

echo "== all segel checks pass"
