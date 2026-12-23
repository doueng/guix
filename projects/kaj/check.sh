#!/usr/bin/env bash
# kaj verification gates:
#   0. snabb-only check (no Python, no raw bb), and no test that depends on the machine's speed
#   1. Zig unit, Malm differential, OSC 7577, hints, phone sync tests + virke-guard (zig build test)
#   2. Malm freshness (malm emit-module matches checked-in Zig), Z3 proof verification (malm verify),
#      and for a module with a defmachine (lifecycle_core.malm) malm quint: Quint simulation,
#      Z3 1-step induction and Malm's stateful PBT of the machine
#   3. Isolated throwaway-daemon cross-process E2E (test/e2e.bb)
#   4. Tern pair focus after a tab switch, on a headless segel (test/pair_focus_e2e.clj, T639)
#   5. Pointer selection on a headless segel: drag, double-click word, triple-click line,
#      touchpad click-drag (test/select_e2e.clj)
#   6. kaj reload onto another build keeps shells and scrollback (test/reload_e2e.bb)
#   7. Kaj reconnects to a restarted segel with its windows back (test/segel_restart_e2e.bb)
#
# --fast (Tier 1): gates 0, 0b, 1 (Debug), and 2 (Malm freshness + cached Z3/Quint proofs).
# --fresh / FRESH=1: bypass tool and Malm proof caches.
# Zig 0.17.1: ZIG=path, else cached from deps/virke/zig.scm via guix shell, else zig.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"

export ZIG_GLOBAL_CACHE_DIR="${ZIG_GLOBAL_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/zig}"
VARV_CACHE="${VARV_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/varv}"

FAST_MODE=0
FRESH="${FRESH:-0}"
for arg in "$@"; do
  case "$arg" in
    --fast) FAST_MODE=1 ;;
    --fresh) FRESH=1 ;;
    *) echo "usage: ./check.sh [--fast] [--fresh]"; exit 2 ;;
  esac
done

echo '== 0. snabb only (snabb-only: no Python, no bb)'
if command -v snabb-only >/dev/null; then snabb-only; else echo 'SKIPPED: no snabb-only on PATH'; fi

# Never touch the user's live kaj, segel, Wayland session, or D-Bus!
unset WAYLAND_DISPLAY SEGEL_SOCKET SGTG2_SOCKET KAJ_SOCKET KAJ_PANE KAJ_NATIVE_FD OSC7577_TOKEN HYPRLAND_INSTANCE_SIGNATURE SWAYSOCK
export DBUS_SESSION_BUS_ADDRESS="unix:path=$(mktemp -u -t kaj-check-no-bus.XXXXXX)"

echo '== 0b. No test waits a fixed time or shares a path'
# Each of these made this suite fail on a loaded machine with nothing wrong in kaj.
# Wait for the event itself, with hang-ms as the only deadline; see test/events.clj.
flaky=$(
  grep -nE 'Thread/sleep +[0-9]{3,}|constantly false|\((pump-until!|poll-until|wait-pane-contains|await-[a-z]+|deref|k?ctl "wait") .*[ "][0-9]{3,}"?\)' test/*.bb test/*.clj /dev/null
  grep -nE 'getpid|"/tmp/kaj|nanosleep|linux\.poll\(.*, *[1-9][0-9]*\)|monoMs|Thread\.spawn' src/*tests.zig /dev/null
  grep -n 'random_seed' src/*tests.zig /dev/null | tail -n +2 | sed 's/$/  <- use runSwarm/'
) || true
if [ -n "$flaky" ]; then echo "$flaky"; echo 'FAIL: tests that depend on timing or on a shared path'; exit 1; fi

# Build against the virke commit in virke.rev, never the sibling's working copy: someone
# else's change there turned this check red. VIRKE=dir builds against that directory.
virke_rev=$(cat virke.rev)
if [ -n "${VIRKE:-}" ]; then
  virke_dir=$(realpath "$VIRKE")
else
  virke_dir=$PWD/deps/virke-$virke_rev
  if [ ! -d "$virke_dir" ]; then
    mkdir -p deps
    for d in ../virke ../../../virke "$HOME/projects/virke"; do
      git -C "$d" cat-file -e "$virke_rev^{commit}" 2>/dev/null || continue
      fresh=$(mktemp -d deps/tmp.XXXXXX)
      git -C "$d" archive "$virke_rev" | tar -x -C "$fresh"
      mv -T "$fresh" "$virke_dir" 2>/dev/null || rm -rf "$fresh" # another check got there first
      break
    done
  fi
  [ -d "$virke_dir" ] || { echo "FAIL: no virke checkout has commit $virke_rev"; exit 1; }
fi
mkdir -p deps && ln -sfn "$virke_dir" deps/virke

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
resolve_zig "$PWD/deps/virke/zig.scm"
zig() { "$ZIG_BIN" "$@"; }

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

echo '== 1. Zig unit, Malm invariant, OSC 7577, hints & phone sync tests (zig build test)'
zig build test --summary new --test-timeout 20m

echo '== 2. Malm modules match their sources & verify cleanly'
malm_cmd=${MALM:-$(command -v malm || true)}
if [ -z "$malm_cmd" ]; then
  for cand in ../malm/bin/malm ../../../malm/bin/malm "$HOME/projects/malm/bin/malm"; do
    if [ -x "$cand" ]; then malm_cmd=$(realpath "$cand"); break; fi
  done
fi
if [ -n "$malm_cmd" ]; then
  resolve_z3
  malm_fp=$(malm_compiler_fp "$malm_cmd")
  malm_cas="$VARV_CACHE/cas/malm"
  mkdir -p "$malm_cas"
  quint_real=$(command -v quint >/dev/null && realpath "$(command -v quint)" || echo "no-quint")
  while read -r src gen; do
    closure=$(malm_closure_hash "$src")
    emit_key=$(printf 'v1-emit\n%s\n%s\n%s\n--rt malm_rt\n' "$closure" "$([ -f "$gen" ] && sha256sum < "$gen" || echo missing)" "$malm_fp" | sha256sum | cut -d' ' -f1)
    if [ "$FRESH" != 1 ] && [ -f "$malm_cas/emit-$emit_key.ok" ]; then
      echo "  ok   $gen matches $src (cached)"
    else
      fresh=$(mktemp)
      "$malm_cmd" emit-module "$src" -o "$fresh" --rt malm_rt
      if ! diff -u "$gen" "$fresh"; then
        rm -f "$fresh"
        echo "FAIL: $gen is stale; run zig build malm -Dmalm=$malm_cmd"
        exit 1
      fi
      rm -f "$fresh"
      echo "  ok   $gen matches $src"
      touch "$malm_cas/emit-$emit_key.ok"
    fi

    ver_key=$(printf 'v1-verify\n%s\n%s\n%s\n%s\n' "$closure" "$malm_fp" "${MALM_Z3:-z3}" "${MALM_Z3_RLIMIT:-}" | sha256sum | cut -d' ' -f1)
    if [ "$FRESH" != 1 ] && [ -f "$malm_cas/verify-$ver_key.ok" ]; then
      echo "  ok   verify $src (cached)"
    else
      "$malm_cmd" verify "$src"
      touch "$malm_cas/verify-$ver_key.ok"
    fi

    if grep -q '^(defmachine' "$src"; then
      q_key=$(printf 'v1-quint\n%s\n%s\n%s\n%s\n' "$closure" "$malm_fp" "${MALM_Z3:-z3}" "$quint_real" | sha256sum | cut -d' ' -f1)
      if [ "$FRESH" != 1 ] && [ -f "$malm_cas/quint-$q_key.ok" ]; then
        echo "  ok   quint $src (cached)"
      else
        "$malm_cmd" quint "$src" || { echo "FAIL: $src machine does not hold"; exit 1; }
        touch "$malm_cas/quint-$q_key.ok"
      fi
    fi
  done < <(sed -n 's/^ *\.{ "\(src\/[^"]*\.malm\)", "\(src\/[^"]*\.zig\)" },$/\1 \2/p' build.zig)
else
  echo 'SKIPPED: no malm (set MALM, or put projects/malm beside kaj)'
fi

if [ "$FAST_MODE" = 1 ]; then
  echo '== kaj fast checks pass'
  exit 0
fi

echo '== 3. Build kaj & run isolated cross-process E2E (test/e2e.bb)'
zig build
KAJ_BIN="$PWD/zig-out/bin/kaj" snabb test/e2e.bb

echo '== 4. Back on a Tern pair tab, the pane that had the keyboard has it again (test/pair_focus_e2e.clj, headless segel)'
if command -v segel >/dev/null && command -v tern >/dev/null; then
  root=$PWD
  pf_out=$(cd "$(mktemp -d)" && XDG_RUNTIME_DIR="$(mktemp -d)" KAJ_BIN="$root/zig-out/bin/kaj" \
    timeout 400 segel --headless-eval "(load-file \"$root/test/pair_focus_e2e.clj\")" 2>&1 | tail -20 || true)
  echo "$pf_out"
  echo "$pf_out" | grep -q '^PAIR-FOCUS-E2E OK' || { echo 'FAIL: pair focus e2e'; exit 1; }
  # And after kaj reload, from either pane.
  [ "$(echo "$pf_out" | grep -c '^RELOAD-FOCUS-E2E OK')" = 2 ] || { echo 'FAIL: the keyboard after kaj reload'; exit 1; }
else
  echo 'SKIPPED: needs segel and tern on PATH'
fi

echo '== 5. Drag, double- and triple-click and a touchpad click-drag select Kaj text (test/select_e2e.clj, headless segel)'
if command -v "${SEGEL:-segel}" >/dev/null && command -v wl-copy >/dev/null; then
  KAJ_BIN="$PWD/zig-out/bin/kaj" test/select_e2e.sh || { echo 'FAIL: select e2e'; exit 1; }
else
  echo 'SKIPPED: needs segel and wl-clipboard on PATH'
fi

echo '== 6. kaj reload hands the daemon to another build, shells and scrollback intact (test/reload_e2e.bb)'
KAJ_BIN="$PWD/zig-out/bin/kaj" snabb test/reload_e2e.bb

echo '== 6b. One server per session, however many start and however the last one ended (test/lock_e2e.bb)'
KAJ_BIN="$PWD/zig-out/bin/kaj" snabb test/lock_e2e.bb

echo '== 7. Kaj comes back on a restarted segel with the same shells (test/segel_restart_e2e.bb, headless segels)'
if command -v segel >/dev/null; then
  KAJ_BIN="$PWD/zig-out/bin/kaj" timeout 400 snabb test/segel_restart_e2e.bb
else
  echo 'SKIPPED: needs segel on PATH'
fi

echo '== all kaj checks pass'
