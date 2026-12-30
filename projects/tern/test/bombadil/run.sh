#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
repo=$PWD
if command -v test-display >/dev/null && [ -z "${TEST_DISPLAY:-}" ]; then
  exec test-display -- "$PWD/test/bombadil/run.sh" "$@"
fi
secs=${1:-60}
root=$(mktemp -d /tmp/tern-bombadil.XXXXXX)
spec=$PWD/test/bombadil/tern.ts
sample="$root/sample.clj"
if [ "${2:-}" = org ]; then
  spec=$PWD/test/bombadil/org.ts
  sample="$root/sample.org"
  cp test/org/sample.org "$sample"
elif [ "${2:-}" = anchor ]; then
  spec=$PWD/test/bombadil/anchor.ts
  sample="$root/anchor.txt"
  { echo BEGIN
    for i in $(seq 40); do
      if [ $((i % 3)) = 0 ]; then printf 'line %d %s\n' "$i" "$(printf 'wrapped words %.0s' $(seq 25))"
      else printf 'line %d short\n' "$i"; fi
    done
    echo END-OF-VIEW; } > "$sample"
  mkdir -p "$root/home/.config/tern"
  printf '(ns user.config (:require [tern.api :as t]))\n(t/reload-on-save! false)\n(t/wrap! true)\n' > "$root/home/.config/tern/init.clj"
elif [ "${2:-}" = lsp ]; then
  spec=$PWD/test/bombadil/lsp.ts
  mkdir -p "$root/proj/.git"
  sample="$root/proj/main.rs"
  for i in $(seq 40); do
    printf 'fn add(a: i32, b: i32) -> i32 { a + b }\nfn main() {\n    let x = add(1, 2); // BAD %d\n}\n' "$i"
  done > "$sample"
  PATH="$repo/test/lsp/bin:$PATH"
else
  cp src/clj/tern/default.clj "$sample"
  printf ';; %s\n' "$(printf 'wrap me %.0s' $(seq 400))" >> "$sample"
fi
mkdir -p "$root/home" "$root/run"
chmod 700 "$root/run"
cd "$root"
tern_bin="${TERN_BIN:-}"
if [ -z "$tern_bin" ]; then
  if [ -x "$repo/rel/tern" ]; then
    tern_bin="$repo/rel/tern"
  elif command -v tern >/dev/null; then
    tern_bin=$(command -v tern)
  else
    echo "tern bombadil: set TERN_BIN or put tern on PATH" >&2
    exit 1
  fi
fi
env -u KAJ_PANE -u KAJ_FOCUS -u KAJ_NATIVE_FD -u KAJ_SOCKET -u KAJ_PROFILE -u SGTG2_SOCKET \
  -u WAYLAND_DISPLAY -u WAYLAND_SOCKET -u DISPLAY -u SWAYSOCK -u OSC7577_TOKEN \
  -u TERM_PROGRAM -u TERM_PROGRAM_VERSION \
HOME="$root/home" XDG_DATA_HOME="$root/home/.local/share" XDG_STATE_HOME="$root/home/.local/state" \
XDG_CONFIG_HOME="$root/home/.config" XDG_CACHE_HOME="$root/home/.cache" \
XDG_RUNTIME_DIR="$root/run" DBUS_SESSION_BUS_ADDRESS="unix:path=$root/run/no-bus" \
TERN_LEADER=/dev/null SEGEL_SOCKET="$root/no-segel.sock" \
TERN_SYNC_OUTPUT=0 bombadil terminal test \
  --specification "$spec" \
  --time-limit "${secs}s" --exit-on-violation \
  --columns 100 --rows 30 --quiescence-timeout-ms 50 \
  --output-path "$root/trace.bin" --output-path-overwrite \
  -- timeout $((secs + 30)) "$tern_bin" "$sample" \
  > "$root/bombadil.log" 2>&1 \
  || { tail -60 "$root/bombadil.log"; echo "bombadil failed; log and trace in $root"; exit 1; }
{ bombadil trace --json "$root/trace.bin" || echo "WARNING: unreadable trace $root/trace.bin" >&2; } | snabb -e '(let [ss (keep #(some-> % (cheshire.core/parse-string true) :metadata :snapshots) (line-seq (clojure.java.io/reader *in*)))
      vs (keep #(-> % first :value) ss)
      ms (keep :mode vs)]
  (println "states" (count ms) "by mode" (into (sorted-map) (frequencies ms))
           "in a jump" (count (filter :jumping vs)) "jump prompts" (into (sorted-map) (frequencies (keep #(re-find #"^(?:char [12]|jump)" (:bottom % "")) vs)))
           "wrap toggles" (count (filter #(re-find #"^wrap here" (:bottom % "")) vs))
           "hover tips" (count (filter (fn [v] (some #(re-find #"doc for " %) (:lines v))) vs))
           "pickers" (count (filter :prompt vs))
           "with a fold" (count (filter (fn [s] (some #(-> % :value :folded) s)) ss))))'
rm -rf "$root"
