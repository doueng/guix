(ns varv.heavy
  "The machine-wide heavy-job slot. Test suites, guix builds, model checks, browsers
  and eval replays each take a few hundred MB to a few GB, and several at once
  froze the laptop (T108). A heavy command runs under flock(1) on one lock
  file, so the next waits, printing who holds the slot, and gives up after a
  timeout with exit 75. The lock dies with its holder, so a crash frees it.

  A command that runs inside a held slot gets VARV_HEAVY_SLOT in its
  environment, so a heavy command it starts, such as bb test under make
  test, runs at once instead of waiting for its own parent."
  (:require [babashka.fs :as fs]
            [varv.sysenv :as sysenv]
            [clojure.string :as str]))

(def held-var "VARV_HEAVY_SLOT")

(defn default-timeout-s
  "How long a heavy command waits for the slot before it gives up:
  VARV_HEAVY_TIMEOUT_S, else 30 minutes."
  []
  (or (some-> (sysenv/getenv "VARV_HEAVY_TIMEOUT_S") parse-long) 1800))

(def timeout-exit
  "The exit status of a command that timed out waiting, EX_TEMPFAIL."
  75)

(def light-held-var "VARV_LIGHT_SLOT")

(def ^:private heavy-re
  (re-pattern
   (str "(?x)"
        "(^|[\\s;&|(\"'`])("
        "(bb|snabb)\\s+(test(:[\\w-]+)?|verify:quint(-mc)?|eval:(replay|fork|tools|contracts|review|judge|graders|agreement))"
        "|make\\s+(\\S+\\s+)*?(test|verify|build|switch|home|mux)"
        "|(\\S*/)?check\\.sh"
        "|zig\\s+(build|test)"
        "|(\\S*/)?cargo\\s+(test|build|check|clippy)"
        "|npm\\s+(test|run\\s+(test|check|build|e2e))"
        "|((bb|snabb)\\s+)?desktop/build/keybindings/check\\.bb"
        "|guix\\s+(build|system|home|pull|package|time-machine)"
        "|quint\\s+(verify|run|test)|apalache-mc|playwright"
        "|(\\S*/)?py\\.?test|python[\\d.]*\\s+(-\\S+\\s+)*-m\\s+pytest"
        ")(?=$|[\\s;&|)\"'`])")))

(def ^:private browser-re #"(^|[\s;&|(\"'`])(chrome|chromium|com\.google\.Chrome)(?=$|[\s;&|)\"'`])")

(def ^:private screenshot-re #"--(screenshot|print-to-pdf|dump-dom)\b")

(def ^:private message-re
  "A message flag and its quoted text, such as wf attest --claim '...' or jj
  describe -m \"...\": words, not a command that runs."
  #"(^|\s)(--claim|--reason|--note|--task|--check|--repro|--bench|--message|-m)(=|\s+)('[^']*'|\"([^\"\\\\]|\\\\.)*\")")

(defn slot-kind
  "Which slot shell command CMD needs: :heavy for a test suite, a guix or make
  build, a model check, a browser session or an eval replay; :light for a
  browser screenshot and nothing heavier; nil for neither. Quoted message
  text, such as a wf attest claim that says make test, does not count."
  [cmd]
  (when (string? cmd)
    (let [c (str/replace cmd message-re " ")]
      (cond (re-find heavy-re c) :heavy
            (re-find browser-re c)
            (let [parts (str/split c #"&&|\|\||[;|\n]")]
              (if (some #(and (re-find browser-re %) (not (re-find screenshot-re %))) parts)
                :heavy
                :light))))))

(defn heavy?
  "Whether shell command CMD needs the heavy slot (see slot-kind)."
  [cmd]
  (= :heavy (slot-kind cmd)))

(defn held?
  "Whether this process already runs inside the heavy slot."
  []
  (some? (sysenv/getenv held-var)))

(defn lock-file
  "The slot's lock: VARV_HEAVY_LOCK, else heavy.lock in the varv super directory."
  []
  (or (sysenv/getenv "VARV_HEAVY_LOCK")
      (str (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_DATA_HOME") (fs/expand-home "~/.local/share"))) "super" "heavy.lock"))))

(defn light-lock-file
  "The screenshot slot's lock, beside the heavy slot's LOCK."
  [lock]
  (if (str/ends-with? lock ".lock")
    (str (subs lock 0 (- (count lock) 5)) "-light.lock")
    (str lock "-light")))

(defn holder-file [lock] (str lock ".holder"))

(defn who
  "Who is asking, for the waiting message: the Worker (W108) or conversation
  of this varv session, else the pid."
  []
  (let [conv (some-> (sysenv/getenv "VARV_PORT_FILE") fs/parent fs/file-name str)]
    (cond (nil? conv) (str "pid " (.pid (java.lang.ProcessHandle/current)))
          (str/starts-with? conv "super-") (subs conv 6)
          :else conv)))

(defn- q
  "S quoted for bash."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn requests-dir
  "Where a slot holder asks the root helper for its memory cap
  (desktop/build/root-helper/root-helper.scm): VARV_HEAVY_CGROUP_REQUESTS, else
  /run/root-helper/requests."
  []
  (or (sysenv/getenv "VARV_HEAVY_CGROUP_REQUESTS") "/run/root-helper/requests"))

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
  varv.sysenv so a hermetic test writes its own."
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

(defn lock-queue
  "The flock(2) holder and blocked waiters of the file with inode INODE in
  LOCKS, the text of /proc/locks: {:holder pid :waiters [pid ...]}, waiters in
  the kernel's queue order."
  [locks inode]
  (reduce (fn [q line]
            (let [[_ waiter? kind pid id] (re-find #"^\d+:\s+(->\s+)?(\w+)\s+\w+\s+\w+\s+(\d+)\s+(\S+)" line)]
              (cond (not (and (= "FLOCK" kind) id (str/ends-with? id (str ":" inode)))) q
                    waiter? (update q :waiters conj (parse-long pid))
                    :else (assoc q :holder (parse-long pid)))))
          {:holder nil :waiters []}
          (str/split-lines (or locks ""))))

(defn queue-now
  "LOCK's holder and waiters now, from /proc/locks: {:holder pid :waiters [pid]}."
  [lock]
  (or (try (when (fs/exists? lock)
             (lock-queue (String. (fs/read-all-bytes "/proc/locks"))
                         (-> ((requiring-resolve 'babashka.process/shell) {:out :string :err :discard :continue true} "stat" "-c" "%i" (str lock)) :out str/trim)))
           (catch Exception _ nil))
      {:holder nil :waiters []}))

(defn hold-history
  "The durations in ms of the last N heavy-slot holds, oldest first, from the
  heavy.hold spans at the end of obs's spans file in DIR. Holds of the
  screenshot slot do not count."
  ([] (hold-history (obs-dir) 60))
  ([dir n]
   (let [f (fs/file dir "spans.jsonl")]
     (if-not (.exists f)
       []
       (with-open [r (java.io.RandomAccessFile. f "r")]
         (let [len (.length r)
               from (max 0 (- len 262144))
               buf (byte-array (- len from))]
           (.seek r from)
           (.readFully r buf)
           (->> (str/split-lines (String. buf "UTF-8"))
                (filter #(and (str/includes? % "\"name\":\"heavy.hold\"") (not (str/includes? % "\"slot\":\"light\""))))
                (keep #(some-> (re-find #"\"ms\":(\d+)" %) second parse-long))
                (take-last n)
                vec)))))))

(defn- median [xs]
  (let [v (vec (sort xs))]
    (when (seq v) (nth v (quot (count v) 2)))))

(defn estimate
  "How long a new command waits for the slot, in ms, given DURATIONS of past
  holds, the holder's ELAPSED-MS (nil when free) and AHEAD waiters already
  queued: the holder's remaining time, the median of what past holds that ran
  longer than it so far had left, plus a mean hold for each waiter (holds
  are mostly seconds with a tail of builds, so the median would hide the
  tail). Nil without history. :overrun is true when the holder already ran longer than
  every past hold, so its remaining time is a guess."
  [{:keys [durations elapsed-ms ahead]}]
  (let [durations (keep #(when (and (number? %) (not (neg? %))) (long %)) durations)]
    (when (seq durations)
      (let [mean (long (quot (reduce +' 0 durations) (count durations)))
            elapsed-ms (when (number? elapsed-ms) (max 0 (long elapsed-ms)))
            ahead (max 0 (long (or ahead 0)))
            left (when elapsed-ms (keep #(when (> % elapsed-ms) (- % elapsed-ms)) durations))
            remaining (cond (nil? elapsed-ms) 0 (seq left) (median left) :else mean)]
        {:ms (long (min Long/MAX_VALUE (+' remaining (*' ahead mean)))) :mean mean :holds (count durations)
         :overrun (boolean (and elapsed-ms (empty? left)))}))))

(defn dur
  "MS as 45s, 3m05s or 1h02m."
  [ms]
  (let [s (quot (max 0 ms) 1000)]
    (cond (< s 60) (str s "s")
          (< s 3600) (format "%dm%02ds" (quot s 60) (rem s 60))
          :else (format "%dh%02dm" (quot s 3600) (quot (rem s 3600) 60)))))

(defn estimate-text
  "One line on the expected wait E (from estimate), or on its absence."
  [e]
  (if-not e
    "expected wait unknown: no hold history yet"
    (str "expected wait about " (dur (:ms e)) (when (:overrun e) " or more")
         " (mean hold " (dur (:mean e)) " over the last " (:holds e) " holds)")))

(defn wait-note
  "What a command about to wait for LOCK's slot should know: who holds it and
  for how long, how many wait ahead and, for the heavy slot, the expected wait.
  Nil when nobody holds it."
  [lock kind]
  (let [{:keys [holder waiters]} (queue-now lock)
        hf (fs/file (holder-file lock))]
    (when holder
      (let [elapsed (when (.exists hf) (- (System/currentTimeMillis) (.lastModified hf)))]
        (str "varv: " (if (= :light kind) "screenshot" "heavy-job") " slot queue: held for "
             (if elapsed (dur elapsed) "?") ", " (count waiters) " waiting ahead"
             (when (= :heavy kind)
               (str "; " (estimate-text (estimate {:durations (hold-history) :elapsed-ms elapsed :ahead (count waiters)}))))
             ". varv queue (make queue in ~/guix) shows the whole queue.")))))

(defn wrap
  "A bash script that runs the bash script CMD in a slot: at once when free,
  else after printing who holds it, the NOTE (wait-note) and waiting up to
  TIMEOUT-S seconds, exiting 75 if it stays taken. The exit status is CMD's.
  The lock's descriptor is closed for CMD, so a process CMD leaves behind
  cannot hold the slot.

  KIND :heavy (the default) uses LOCK, and once it holds the slot asks the root
  helper to move it into its own memory-capped cgroup, so a runaway job meets
  its own OOM, and goes on uncapped after 3 s without one. KIND :light, for
  screenshots, uses the lock beside it (light-lock-file) and no cgroup, so a
  screenshot waits only for other screenshots. A wait records an obs span
  heavy.wait (ok or timeout, with the holder) and the hold one heavy.hold
  (with CMD's exit and whether it ran capped), each with its slot, so obs
  trace --name heavy shows the queue."
  [cmd & {:keys [who timeout-s lock requests kind note]}]
  (let [kind (or kind :heavy)
        light? (= :light kind)
        timeout-s (or timeout-s (default-timeout-s))
        lock (cond-> (or lock (lock-file)) light? light-lock-file)
        holder (holder-file lock)
        requests (or requests (requests-dir))
        who (or who (varv.heavy/who))
        slot-name (if light? "screenshot slot" "heavy-job slot")
        attrs (str "\"who\":" (json-str who) ",\"cmd\":" (json-str (label cmd)) ",\"slot\":" (json-str (name kind)))]
    (str (span-fn (obs-dir))
         "mkdir -p " (q (str (fs/parent lock))) "\n"
         "exec 9>>" (q lock) "\n"
         "asked=$(date +%s%3N)\n"
         "if ! flock -n 9; then\n"
         "  held_by=$(head -c 200 " (q holder) " 2>/dev/null | tr -d '\"\\\\\\n\\r' || true)\n"
         "  echo \"varv: waiting for the " slot-name " held by ${held_by:-another process}; one "
         (if light? "screenshot" "heavy command") " runs at a time (timeout " timeout-s " s)\" >&2\n"
         (when note (str "  echo " (q note) " >&2\n"))
         "  if ! flock -w " timeout-s " 9; then\n"
         "    echo \"varv: gave up after " timeout-s " s waiting for the " slot-name " held by $(cat " (q holder) " 2>/dev/null || echo another process)\" >&2\n"
         "    span heavy.wait \"$asked\" timeout " (q (str "{" attrs ",\"holder\":\"")) "\"$held_by\"" (q "\"}") "\n"
         "    exit " timeout-exit "\n"
         "  fi\n"
         "  span heavy.wait \"$asked\" ok " (q (str "{" attrs ",\"holder\":\"")) "\"$held_by\"" (q "\"}") "\n"
         "fi\n"
         "printf '%s\\n' " (q (str who ": " (label cmd))) "\" since $(date +%H:%M:%S), pid $$\" > " (q holder) "\n"
         "capped=false\n"
         (when-not light?
           (str "if [ -d " (q requests) " ] && : > " (q requests) "/heavy-$$ 2>/dev/null; then\n"
                "  for _ in $(seq 30); do grep -q '^0::/heavy/' /proc/$$/cgroup && { capped=true; break; }; sleep 0.1; done\n"
                "  $capped || echo 'varv: the heavy job runs without its memory cap (the root helper did not move it)' >&2\n"
                "fi\n"))
         "export " (if light? light-held-var held-var) "=1\n"
         "started=$(date +%s%3N)\n"
         "bash -c " (q cmd) " bash 9>&-\n"
         "rc=$?\n"
         "span heavy.hold \"$started\" \"$([ $rc = 0 ] && echo ok || echo error)\" " (q (str "{" attrs ",\"exit\":")) "$rc" (q ",\"capped\":") "$capped" (q "}") "\n"
         "exit $rc\n")))

(defn command
  "CMD as it should run: wrapped in the slot slot-kind names, unless this
  process already holds the heavy slot or, for a screenshot, the screenshot
  slot. The wait note is read now, so it shows the queue CMD joins."
  [cmd & {:as opts}]
  (let [kind (slot-kind cmd)
        held (or (held?) (and (= :light kind) (some? (sysenv/getenv light-held-var))))]
    (if (or (nil? kind) held)
      cmd
      (let [lock (cond-> (or (:lock opts) (lock-file)) (= :light kind) light-lock-file)]
        (apply wrap cmd (mapcat identity (merge {:kind kind :note (wait-note lock kind)} opts)))))))

(defn reexec-held!
  "Unless this process already holds the slot, replace it with ARGV run in the
  slot, so a bb task such as bb test takes the slot however it was started.
  Returns only when the slot is held."
  [argv]
  (when-not (held?)
    ((requiring-resolve 'babashka.process/exec) "bash" "-c" (wrap (str/join " " (map q argv))))))
