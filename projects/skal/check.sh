#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
export ZIG_GLOBAL_CACHE_DIR=${ZIG_GLOBAL_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/zig}
VARV_CACHE="${VARV_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/varv}"
unset KAJ_PANE KAJ_NATIVE_FD
export XDG_DATA_HOME=$(mktemp -d)
export XDG_CACHE_HOME=$XDG_DATA_HOME/cache
trap 'rm -rf "$XDG_DATA_HOME"' EXIT

FAST_MODE=0
PERF_MODE=0
FRESH="${FRESH:-0}"
for arg in "$@"; do
  case "$arg" in
    --fast) FAST_MODE=1 ;;
    --perf) PERF_MODE=1 ;;
    --fresh) FRESH=1 ;;
    *) echo 'usage: ./check.sh [--fast] [--perf] [--fresh]'; exit 2 ;;
  esac
done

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
  ZIG_BIN=$(command -v zig || true)
}
resolve_zig "$PWD/deps/snabb/zig.scm"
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
  local cache_file="$VARV_CACHE/tools/z3-path"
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
      elif [ -f "native/$dep" ]; then
        queue+=("$(realpath "native/$dep")")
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

perf_gates() {
  if [ -z "${ZIG_BIN:-}" ] || [ ! -e deps/snabb/zig.scm ]; then echo 'SKIPPED: needs zig and deps/snabb'; return; fi
  echo '== microbenchmarks on snabb (bench/main.zig): no regression'
  zig build perf
  snabb -e '(let [rs (-> (slurp (str (or (System/getenv "XDG_STATE_HOME") (str (System/getProperty "user.home") "/.local/state")) "/virke/bench/skal/latest.json"))
                      cheshire.core/parse-string (get "results"))
               over (for [n ["width/ascii-60" "width/prompt-lambda-60" "clj-width/ascii-60" "clj-width/prompt-lambda-60"]
                          :let [r (some #(when (= n (get % "name")) %) rs)]
                          :when (or (nil? r) (>= (get r "median") 1000))]
                      n)]
           (when (seq over) (println "over the 1 us budget, or not measured:" over) (System/exit 1))
           (println "skal.width under 1 us"))'
  echo '== benchmarks (bench/bench.clj, bench/budgets.edn)'
  snabb bench/bench.clj ${QUICK:+--quick}
  echo 'perf gates pass'
}
if [ "$PERF_MODE" = 1 ]; then perf_gates; exit; fi

echo '== snabb only (snabb-only: no Python, no bb)'
if command -v snabb-only >/dev/null; then snabb-only; else echo 'SKIPPED: no snabb-only on PATH'; fi

echo '== every src/skal namespace is embedded in the static binary (src/embedded.zig)'
for f in src/skal/*.clj; do
  grep -qF "@embedFile(\"${f#src/}\")" src/embedded.zig || { echo "src/embedded.zig: $f is not embedded"; exit 1; }
done

echo '== native build reaches into no other project (virke-guard)'
if [ -n "${ZIG_BIN:-}" ] && [ -e deps/snabb/zig.scm ]; then
  zig build test
  if [ "$FAST_MODE" != 1 ]; then
    echo '== microbenchmarks on snabb (bench/main.zig): no allocation where none is allowed'
    zig build check-allocations
  fi
  echo '== Malm modules match their sources and verify (malm emit-module, cached malm verify)'
  malm_cmd=${MALM:-$(command -v malm || true)}
  [ -z "$malm_cmd" ] && [ -x ../malm/bin/malm ] && malm_cmd=$PWD/../malm/bin/malm
  [ -z "$malm_cmd" ] && [ -x ../../../malm/bin/malm ] && malm_cmd=$PWD/../../../malm/bin/malm
  [ -z "$malm_cmd" ] && [ -x "$HOME/projects/malm/bin/malm" ] && malm_cmd=$HOME/projects/malm/bin/malm
  if [ -n "$malm_cmd" ]; then
    resolve_z3
    malm_fp=$(malm_compiler_fp "$malm_cmd")
    malm_cas="$VARV_CACHE/cas/malm"
    mkdir -p "$malm_cas"
    while read -r src gen; do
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

      ver_key=$(printf 'v1-verify\n%s\n%s\n%s\n%s\n--manifest\n' "$closure" "$malm_fp" "${MALM_Z3:-z3}" "${MALM_Z3_RLIMIT:-}" | sha256sum | cut -d' ' -f1)
      if [ "$FRESH" != 1 ] && [ -f "$malm_cas/verify-$ver_key.ok" ]; then
        echo "  ok   verify $src (cached)"
      else
        "$malm_cmd" verify "$src" --manifest
        touch "$malm_cas/verify-$ver_key.ok"
      fi
    done < <(sed -n 's/^ *\.{ "\(native\/[^"]*\.malm\)", "\(native\/[^"]*\.zig\)" },$/\1 \2/p' build.zig)
  else
    echo 'SKIPPED: no malm (set MALM, or put projects/malm beside skal)'
  fi
else echo 'SKIPPED: needs zig and deps/snabb'; fi

if [ "$FAST_MODE" = 1 ]; then
  echo 'skal fast checks pass'
  exit 0
fi

echo '== tests'
snabb -cp src:test -m skal.test-runner

echo '== pbcopy and pbpaste in a pty (a headless Wayland compositor, OSC 52)'
if snabb -e "(require 'snabb.pty)" >/dev/null 2>&1; then snabb test/clipboard_session.clj
else echo 'SKIPPED: this snabb has no snabb.pty'; fi

echo '== terminal session (job control)'
mkdir -p "$XDG_DATA_HOME/noconfig"
out=$(XDG_CONFIG_HOME=$XDG_DATA_HOME/noconfig snabb bench/pty.clj script '\u00a0  ' test/session/jobctl.json -- snabb -cp src -m skal.main)
for want in 'λ' '[1] stopped' 'status=130' 'interrupted'; do
  if ! grep -qF "$want" <<<"$out"; then echo "session: missing '$want'"; exit 1; fi
done
for want in $'\e[?25l' $'\e[?25h\e[4 q' $'\e[?25h\e[0 q'; do
  if ! grep -qF "$want" <<<"$out"; then echo "session: missing cursor code $(printf %q "$want")"; exit 1; fi
done
echo 'session ok'

echo '== instant prompt and type-ahead'
out=$(snabb bench/pty.clj script '\u00a0  ' test/session/typeahead.json -- \
  bash -c 'snabb -cp src -m skal.main; echo TTY $(stty -a | grep -oE "(^| )-?echo( |$)")')
before=${out%%$'\e[J'*}
if grep -qF 'typed-ahead' <<<"$before"; then echo 'type-ahead: echoed before the editor drew it'; exit 1; fi
if ! grep -qF 'TTY echo' <<<"$out"; then echo 'type-ahead: terminal echo not restored on exit'; exit 1; fi
echo 'type-ahead ok'

echo '== history prefix search, exit with jobs'
snabb bench/pty.clj script '\u00a0  ' test/session/history.json -- \
  bash -c 'snabb -cp src -m skal.main; echo SLEEPS $(pgrep -s 0 -fx "(.*/)?sleep 30" | wc -l)' >/dev/null
echo 'history ok'

echo '== multi-line Clojure'
snabb bench/pty.clj script '\u00a0  ' test/session/multiline.json -- snabb -cp src -m skal.main >/dev/null
echo 'multi-line ok'

echo '== balanced parens and ='
snabb test/paren_session.clj

echo '== wide text: the cursor where Ghostty draws'
status=0; snabb test/width_session.clj || status=$?
if [ $status = 2 ]; then echo 'skip: no build/ghostty-probe (needs guix and libghostty-vt)'; elif [ $status != 0 ]; then exit $status; fi

echo '== keys (fish defaults, Rex encodings, bracketed paste, Ctrl+X Ctrl+E)'
out=$(snabb bench/pty.clj script '\u00a0  ' test/session/keys.json -- \
  env VISUAL='sed -i s/before-edit/after-edit/' bash -c 'snabb -cp src -m skal.main; echo SHELL-ENDED')
if ! grep -qF 'SHELL-ENDED' <<<"$out"; then echo 'keys: Ctrl+D did not end the shell'; exit 1; fi
if tr -d '\r' <<<"$out" | grep -qx 'never-ran'; then echo 'keys: Ctrl+C ran the line'; exit 1; fi
echo 'keys ok'

local() { snabb -e "(print (or (get (try (read-string (slurp \"local.edn\")) (catch Exception _ nil)) $1) \"\"))"; }

if command -v quint >/dev/null; then
  echo '== Quint models (verify/quint) and model-based tests'
  if [ -n "${QUINT_SRC:-$(local :quint-src)}" ]; then
    snabb verify:quint ${QUICK:+--quick}
  else
    echo 'skipping snabb verify:quint: no QUINT_SRC or :quint-src in local.edn'
  fi
  snabb -cp src:test -m skal.test-runner skal.editor-mbt-test skal.reader-mbt-test
  bash test/jobs_mbt.sh
fi

if [ -r "$HOME/.guix-home/setup-environment" ]; then
  echo '== stripped environment'
  snabb bench/pty.clj script '\u00a0  ' test/session/stripped_env.json -- \
    env -i HOME="$HOME" PATH="$PATH" TERM=xterm-256color snabb -cp src -m skal.main >/dev/null
  echo 'stripped env ok'
fi

echo '== fish habits'
out=$(snabb bench/pty.clj script '\u00a0  ' test/session/fish_habits.json -- snabb -cp src -m skal.main)
n=$(grep -cF $'\e[0 qBANG-OUT' <<<"$out" || true)
if [ "$n" != 3 ]; then echo "fish habits: !! and !\$ ran $n of 3 times"; exit 1; fi
echo 'fish habits ok'

echo '== resize'
snabb bench/pty.clj script '\u00a0  ' test/session/resize.json -- snabb -cp src -m skal.main | snabb test/resize_check.clj

echo '== Clojure jobs'
snabb bench/pty.clj script '\u00a0  ' test/session/clj_jobs.json -- snabb -cp src -m skal.main >/dev/null
echo 'Clojure jobs ok'

echo '== hangup and SIGTERM'
snabb test/hangup_session.clj

echo '== *1..*3 across a restart'
snabb test/values_session.clj

echo '== a day in the life'
bash test/day_in_the_life.sh

echo '== streaming'
snabb bench/pty.clj script '\u00a0  ' test/session/stream.json -- snabb -cp src -m skal.main >/dev/null
echo 'streaming ok'

echo '== value-aware completion'
snabb bench/pty.clj script '\u00a0  ' test/session/complete.json -- snabb -cp src -m skal.main >/dev/null
echo 'completion ok'

echo '== completion pager'
XDG_CONFIG_HOME=$XDG_DATA_HOME/noconfig snabb bench/pty.clj script '\u00a0  ' test/session/pager.json -- snabb -cp src -m skal.main >/dev/null
echo 'pager ok'

echo '== Ctrl+R history search'
XDG_DATA_HOME=$XDG_DATA_HOME/history-search XDG_CONFIG_HOME=$XDG_DATA_HOME/noconfig snabb bench/pty.clj script '\u00a0  ' test/session/history_search.json -- snabb -cp src -m skal.main >/dev/null
echo 'history search ok'

echo '== Kaj pane: job control, and the autosuggestion stays on the input line'
status=0; snabb test/kaj_session.clj || status=$?
if [ $status = 2 ]; then echo 'skip: no kajdrive (KAJDRIVE or :kajdrive in local.edn)'; elif [ $status != 0 ]; then exit $status; fi

if command -v guix >/dev/null; then
  echo '== Guix recipe build (guix build -f guix.scm)'
  guix build -f guix.scm
fi

