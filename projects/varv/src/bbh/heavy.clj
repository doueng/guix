(ns bbh.heavy
  "The machine-wide heavy-job slot. Test suites, guix builds, model checks, browsers
  and eval replays each take a few hundred MB to a few GB, and several at once
  froze the laptop (T108). A heavy command runs under flock(1) on one lock
  file, so the next waits, printing who holds the slot, and gives up after a
  timeout with exit 75. The lock dies with its holder, so a crash frees it.

  A command that runs inside a held slot gets BBH_HEAVY_SLOT in its
  environment, so a heavy command it starts, such as bb test under make
  test, runs at once instead of waiting for its own parent."
  (:require [babashka.fs :as fs]
            [bbh.sysenv :as sysenv]
            [clojure.string :as str]))

(def held-var "BBH_HEAVY_SLOT")

(defn default-timeout-s
  "How long a heavy command waits for the slot before it gives up:
  BBH_HEAVY_TIMEOUT_S, else 30 minutes."
  []
  (or (some-> (sysenv/getenv "BBH_HEAVY_TIMEOUT_S") parse-long) 1800))

(def timeout-exit
  "The exit status of a command that timed out waiting, EX_TEMPFAIL."
  75)

(def ^:private heavy-re
  (re-pattern
   (str "(?x)"
        "(^|[\\s;&|(])("
        "bb\\s+(test(:[\\w-]+)?|verify:quint(-mc)?|eval:(replay|fork|tools|contracts|review|judge|graders|agreement))"
        "|make\\s+(\\S+\\s+)*?(test|verify|build|switch|home|mux)"
        "|(bb\\s+)?desktop/build/(keybindings/(check|hypr-nested)|dusk/(test|verify))\\.bb"
        "|guix\\s+(build|system|home|pull|package|time-machine)"
        "|quint\\s+(verify|run|test)|apalache-mc|chrome|chromium|com\\.google\\.Chrome|playwright"
        "|(\\S*/)?py\\.?test|python[\\d.]*\\s+(-\\S+\\s+)*-m\\s+pytest"
        ")(?=$|[\\s;&|)])")))

(defn heavy?
  "Whether shell command CMD runs something heavy: a test suite, a guix or
  make build, a model check, a browser or an eval replay."
  [cmd]
  (boolean (and (string? cmd) (re-find heavy-re cmd))))

(defn held?
  "Whether this process already runs inside the slot."
  []
  (some? (sysenv/getenv held-var)))

(defn lock-file
  "The slot's lock: BBH_HEAVY_LOCK, else heavy.lock in the bbh super directory."
  []
  (or (sysenv/getenv "BBH_HEAVY_LOCK")
      (str (fs/path (or (sysenv/getenv "XDG_DATA_HOME") (fs/expand-home "~/.local/share")) "bbh" "super" "heavy.lock"))))

(defn holder-file [lock] (str lock ".holder"))

(defn who
  "Who is asking, for the waiting message: the Worker (W108) or conversation
  of this bbh session, else the pid."
  []
  (let [conv (some-> (sysenv/getenv "BBH_PORT_FILE") fs/parent fs/file-name str)]
    (cond (nil? conv) (str "pid " (.pid (java.lang.ProcessHandle/current)))
          (str/starts-with? conv "super-") (subs conv 6)
          :else conv)))

(defn- q
  "S quoted for bash."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn requests-dir
  "Where a slot holder asks the root helper for its memory cap
  (desktop/build/root-helper/root-helper.scm): BBH_HEAVY_CGROUP_REQUESTS, else
  /run/root-helper/requests."
  []
  (or (sysenv/getenv "BBH_HEAVY_CGROUP_REQUESTS") "/run/root-helper/requests"))

(defn- json-str
  "S as a JSON string literal, ASCII only, so bash can paste it as is."
  [s]
  (str "\""
       (apply str (map (fn [c] (let [n (int c)]
                                 (cond (= c \") "\\\"" (= c \\) "\\\\"
                                       (or (< n 32) (> n 126)) (format "\\u%04x" n)
                                       :else (str c))))
                       (str s)))
       "\""))

(defn obs-dir
  "obs's state directory, as desktop/lib/obs/span.clj finds it, through
  bbh.sysenv so a hermetic test writes its own."
  []
  (or (sysenv/getenv "OBS_DIR")
      (str (or (sysenv/getenv "XDG_STATE_HOME") (str (or (sysenv/getenv "HOME") (System/getProperty "user.home")) "/.local/state")) "/obs")))

(defn- span-fn
  "The bash function that appends one obs span (desktop/lib/obs/span.clj's
  format) to the spans file in DIR: span NAME START-MS STATUS ATTRS-JSON."
  [dir]
  (str "span() {\n"
       "  local d=" (q dir) " now; now=$(date +%s%3N)\n"
       "  mkdir -p \"$d\" 2>/dev/null || return 0\n"
       "  printf '{\"traceId\":\"%04x%04x%04x%04x\",\"spanId\":\"%04x%04x%04x%04x\",\"name\":\"%s\",\"start\":\"%s\",\"ms\":%s,\"status\":\"%s\",\"attributes\":%s}\\n' "
       "$RANDOM $RANDOM $RANDOM $RANDOM $RANDOM $RANDOM $RANDOM $RANDOM \"$1\" "
       "\"$(date -u -d @$(($2 / 1000)) +%Y-%m-%dT%H:%M:%S).$(printf %03d $(($2 % 1000)))Z\" $((now - $2)) \"$3\" \"$4\" "
       ">> \"$d/spans.jsonl\" 2>/dev/null || true\n"
       "}\n"))

(defn label
  "The first line of CMD, cut to 80 characters, for the holder file."
  [cmd]
  (let [l (str/trim (first (str/split-lines (str cmd " "))))]
    (if (> (count l) 80) (str (subs l 0 77) "...") l)))

(defn wrap
  "A bash script that runs the bash script CMD in the heavy-job slot: at once
  when free, else after printing who holds it and waiting up to TIMEOUT-S
  seconds, exiting 75 if it stays taken. The exit status is CMD's. The lock's
  descriptor is closed for CMD, so a process CMD leaves behind cannot hold the
  slot.

  Once it holds the slot it asks the root helper to move it into its own
  memory-capped cgroup, so a runaway job meets its own OOM, and goes on
  uncapped after 3 s without one. A wait records an obs span heavy.wait (ok
  or timeout, with the holder) and the hold one heavy.hold (with CMD's exit
  and whether it ran capped), so obs trace --name heavy shows the queue."
  [cmd & {:keys [who timeout-s lock requests]}]
  (let [timeout-s (or timeout-s (default-timeout-s))
        lock (or lock (lock-file))
        holder (holder-file lock)
        requests (or requests (requests-dir))
        who (or who (bbh.heavy/who))
        attrs (str "\"who\":" (json-str who) ",\"cmd\":" (json-str (label cmd)))]
    (str (span-fn (obs-dir))
         "mkdir -p " (q (str (fs/parent lock))) "\n"
         "exec 9>>" (q lock) "\n"
         "asked=$(date +%s%3N)\n"
         "if ! flock -n 9; then\n"
         "  held_by=$(head -c 200 " (q holder) " 2>/dev/null | tr -d '\"\\\\\\n\\r' || true)\n"
         "  echo \"bbh: waiting for the heavy-job slot held by ${held_by:-another process}; one heavy command runs at a time (timeout " timeout-s " s)\" >&2\n"
         "  if ! flock -w " timeout-s " 9; then\n"
         "    echo \"bbh: gave up after " timeout-s " s waiting for the heavy-job slot held by $(cat " (q holder) " 2>/dev/null || echo another process)\" >&2\n"
         "    span heavy.wait \"$asked\" timeout " (q (str "{" attrs ",\"holder\":\"")) "\"$held_by\"" (q "\"}") "\n"
         "    exit " timeout-exit "\n"
         "  fi\n"
         "  span heavy.wait \"$asked\" ok " (q (str "{" attrs ",\"holder\":\"")) "\"$held_by\"" (q "\"}") "\n"
         "fi\n"
         "printf '%s\\n' " (q (str who ": " (label cmd))) "\" since $(date +%H:%M:%S), pid $$\" > " (q holder) "\n"
         "capped=false\n"
         "if [ -d " (q requests) " ] && : > " (q requests) "/heavy-$$ 2>/dev/null; then\n"
         "  for _ in $(seq 30); do grep -q '^0::/heavy/' /proc/$$/cgroup && { capped=true; break; }; sleep 0.1; done\n"
         "  $capped || echo 'bbh: the heavy job runs without its memory cap (the root helper did not move it)' >&2\n"
         "fi\n"
         "export " held-var "=1\n"
         "started=$(date +%s%3N)\n"
         "bash -c " (q cmd) " bash 9>&-\n"
         "rc=$?\n"
         "span heavy.hold \"$started\" \"$([ $rc = 0 ] && echo ok || echo error)\" " (q (str "{" attrs ",\"exit\":")) "$rc" (q ",\"capped\":") "$capped" (q "}") "\n"
         "exit $rc\n")))

(defn command
  "CMD as it should run: wrapped in the slot when heavy? and not already held?."
  [cmd & opts]
  (if (and (heavy? cmd) (not (held?))) (apply wrap cmd opts) cmd))

(defn reexec-held!
  "Unless this process already holds the slot, replace it with ARGV run in the
  slot, so a bb task such as bb test takes the slot however it was started.
  Returns only when the slot is held."
  [argv]
  (when-not (held?)
    ((requiring-resolve 'babashka.process/exec) "bash" "-c" (wrap (str/join " " (map q argv))))))
