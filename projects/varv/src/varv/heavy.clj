(ns varv.heavy
  "The machine-wide heavy-job slots. Test suites, guix builds, model checks, browsers
  and eval replays each take a few hundred MB to a few GB, and several at once
  froze the laptop (T108). A heavy command runs under flock(1) on a lock
  file, so the next waits, printing who holds the slots, and gives up after
  a timeout with exit 75: 30 minutes, or a day in a detached job, which nobody
  sits waiting for. The lock dies with its holder, so a crash frees it.

  A second slot, its own lock beside the first (second-lock-file), lets two
  heavy commands run together, but a command joins a running one, in either
  lock, only while MemAvailable is at least second-min-mb. Both jobs share
  the root helper's /heavy cgroup cap, so two cannot take more memory than
  one could.

  A command that runs inside a held slot gets VARV_HEAVY_SLOT in its
  environment, so a heavy command it starts, such as bb test under make
  test, runs at once instead of waiting for its own parent.

  Heavy waiters are served in the order they came, unless the person changed
  it (move!). Each keeps a file in waiters-dir while it waits, and those files
  are the queue: unlinking one cancels its waiter (cancel!). A third lock, the
  ticket (ticket-file), lets one waiter at a time try the two slots; one that
  gets it with a live waiter ahead gives it back.

  The laptop's queue is one of the places a heavy command runs; the builder's
  is the same machinery over another lock (places). A Bazel test or
  monorepo-check tries guix-builder first and joins the laptop's queue only when
  the builder is busy or did not pass it (builder-first)."
  (:require [babashka.fs :as fs]
            [varv.sysenv :as sysenv]
            [clojure.string :as str]))

(def held-var "VARV_HEAVY_SLOT")

(def timeout-var "VARV_HEAVY_TIMEOUT_S")

(defn default-timeout-s
  "How long a heavy command waits for the slot before it gives up:
  VARV_HEAVY_TIMEOUT_S, else 2 hours, or a day when JOB?, for a detached
  job (varv.tools/job). Raising the non-job default from 30 min avoids
  discarding queue position and livelocking under burst load."
  [& {:keys [job?]}]
  (or (some-> (sysenv/getenv timeout-var) parse-long) (if job? 86400 7200)))

(defn estimate-cmd-s
  "Estimated duration in seconds of heavy command CMD for SJF+aging queue
  ordering. Equal-cost commands (including test stubs) tie-break in strict FIFO
  order by arrival timestamp."
  [cmd]
  (let [s (str cmd)]
    (cond
      (or (re-find #"(?i)\b(soak|bombadil|verify:quint|quint\s+verify|apalache-mc|test:props|make\s+verify|prebuild)\b" s)
          (re-find #"(?i)(?:^|[\s'\"])--slow(?:[\s'\"]|$)" s)) 1200
      (or (re-find #"(?i)\bbazel(?:-runner)?\s+(test|build|run)\b[^\n]*--config=(verify|slow|perf)\b" s)
          (re-find #"(?i)\bmonorepo-check\b[^\n]*--verify\b" s)) 600
      (or (re-find #"(?i)\b(guix\s+(system|home|build|pull|time-machine)|ReleaseSafe|ReleaseFast)\b" s)
          (re-find #"(?i)(?:^|[\s'\"])--release(?:[\s'\"]|$)" s)) 300
      (re-find #"(?i)\b(make\s+lint|parinfer|hygiene|snabb-only)\b" s) 15
      (or (re-find #"(?i)\bbazel(?:-runner)?\s+(test|build)\b[^\n]*--config=fast\b" s)
          (re-find #"(?i)\bmonorepo-check\b" s)) 20
      (re-find #"(?i)(check\.sh\s+[^\n]*--fast|snabb\s+test\s+[^\n]*--fast)" s) 30
      (re-find #"(?i)\bbazel(?:-runner)?\s+(build|test|run)\b" s) 45
      (re-find #"(?i)\b(make\s+test|check\.sh)\b" s) 180
      (re-find #"(?i)\b(zig\s+(build|test)|cargo\s+(test|build|check)|snabb\s+test|bb\s+test|pytest|npm\s+test)\b" s) 60
      :else 60)))

(def cancelled-line
  "How the line on stderr starts when the person cancelled or stopped a command
  from the queue, which then exits with timeout-exit."
  "varv: cancelled from the heavy queue")

(def ^:private waiting-line
  "How the line on stderr starts when a heavy command has to wait."
  "varv: waiting for the heavy-job slot")

(def ^:private started-line
  "The line on stderr when a heavy command that waited starts."
  "varv: got the heavy-job slot")

(def ^:private fallback-line
  "How the line on stderr starts when guix-builder did not pass a command and
  the laptop runs it."
  "varv: no pass from guix-builder")

(defn ended-waiting?
  "Whether ERR, all a heavy command wrote to stderr before it ended, shows it
  still waiting for the slot."
  [err]
  (let [err (str err)]
    (when-let [waited (str/last-index-of err waiting-line)]
      (not-any? #(str/index-of err % waited) [started-line fallback-line]))))

(def timeout-exit
  "The exit status of a command that timed out waiting or that the person
  cancelled, EX_TEMPFAIL."
  75)

(def ^:private stopped-exit
  "What wrap exits with when the person stopped a command on guix-builder, so
  builder-first can tell it from a builder with no room and not start it here."
  130)

(def light-held-var "VARV_LIGHT_SLOT")

(def run-timeout-var
  "How many seconds a command that takes the slot itself (reexec-held!) may run
  once it holds it: wf's gate limit, so the queue wait is not timed."
  "VARV_SLOT_RUN_TIMEOUT_S")

(def ^:private heavy-re
  "A heavy command at the start of a segment's words, joined by spaces."
  (re-pattern
   (str "(?x)^("
        "(bb|snabb)\\s+(test(:[\\w-]+)?|verify:quint(-mc)?|eval:(replay|fork|tools|contracts|review|judge|graders|agreement))"
        "|make\\s+(\\S+\\s+)*?(test|verify|build|switch|home|mux|check|bazel-test)"
        "|(\\S*/)?monorepo-check"
        "|(\\S*/)?bazel(?:-runner)?\\s+(?:--\\S+\\s+)*(?:--\\s+)?(build|test|run)"
        "|(\\S*/)?check\\.sh"
        "|zig\\s+(build|test)"
        "|(\\S*/)?cargo\\s+(test|build|check|clippy)"
        "|npm\\s+(test|run\\s+(test|check|build|e2e))"
        "|((bb|snabb)\\s+)?desktop/build/keybindings/check\\.bb"
        "|guix\\s+(system|home)\\s+(\\S+\\s+)*?(reconfigure|build|vm|image|init|container|docker-image)"
        "|guix\\s+(pull|time-machine)"
        "|quint\\s+(verify|run|test)|apalache-mc|(npx\\s+)?playwright"
        "|(\\S*/)?py\\.?test|python[\\d.]*\\s+(-\\S+\\s+)*-m\\s+pytest"
        ")(?=$|\\s)")))

(def ^:private info-tools
  "Tools whose --help and --version print and exit. A script such as check.sh
  or a bb task may ignore the flag and run, so it is not here."
  #{"make" "zig" "cargo" "npm" "npx" "guix" "quint" "apalache-mc" "playwright" "pytest" "py.test"
    "bazel" "bazel-runner" "monorepo-check" "chrome" "chromium" "com.google.Chrome"})

(defn- prints-only?
  [[w & args]]
  (let [tool (str (fs/file-name w))
        more (take-while #(not= "--" %) args)
        has? (fn [flags] (some (fn [a] (some #(or (= a %) (str/starts-with? a (str % "="))) flags)) more))]
    (boolean
     (or (and (info-tools tool) (has? ["--help" "--version"]))
         (and (= "make" tool) (or (has? ["-n" "--dry-run" "--just-print" "--recon" "-q" "--question"])
                                  (some #(re-find #"^LIST=." %) more)))
         (and (= "monorepo-check" tool) (has? ["--dry-run"]))
         (and (= "zig" tool) (= "build" (first more)) (has? ["-l" "--list-steps"]))
         (and (= "guix" tool) (or (has? ["-n" "--dry-run"])
                                  (and (= "pull" (first more))
                                       (has? ["-l" "--list-generations" "--news" "-N" "--roll-back" "-S" "--switch-generation" "-d" "--delete-generations"]))))))))

(def ^:private browser-re #"^(\S*/)?(chrome|chromium|com\.google\.Chrome)(?=$|\s)")

(def ^:private screenshot-re #"^--(screenshot|print-to-pdf|dump-dom)\b")

(defn- segments
  [cmd]
  (let [n (count cmd)]
    (loop [i 0, in-q nil, word nil, seg [], segs []]
      (let [c (when (< i n) (.charAt ^String cmd i))
            end-word (fn [seg] (cond-> seg word (conj word)))]
        (cond
          (nil? c) (let [seg (end-word seg)] (cond-> segs (seq seg) (conj seg)))
          (= in-q \') (if (= c \') (recur (inc i) nil word seg segs) (recur (inc i) in-q (str word c) seg segs))
          (= in-q \") (cond (= c \") (recur (inc i) nil word seg segs)
                              (and (= c \\) (< (inc i) n)) (recur (+ i 2) in-q (str word (.charAt ^String cmd (inc i))) seg segs)
                              :else (recur (inc i) in-q (str word c) seg segs))
          (or (= c \') (= c \")) (recur (inc i) c (str word) seg segs)
          (and (= c \\) (< (inc i) n)) (recur (+ i 2) nil (str word (.charAt ^String cmd (inc i))) seg segs)
          (and (= c \$) (< (inc i) n) (= \( (.charAt ^String cmd (inc i))))
          (let [seg (end-word seg)] (recur (+ i 2) nil nil [] (cond-> segs (seq seg) (conj seg))))
          (#{\; \& \| \newline \( \) \`} c)
          (let [seg (end-word seg)] (recur (inc i) nil nil [] (cond-> segs (seq seg) (conj seg))))
          (Character/isWhitespace c) (recur (inc i) nil nil (end-word seg) segs)
          (and (= c \#) (nil? word)) (recur (or (str/index-of cmd "\n" i) n) nil nil seg segs)
          :else (recur (inc i) nil (str word c) seg segs))))))

(defn- option? [w] (str/starts-with? w "-"))

(defn- defined-fn-names
  "Shell function names defined in CMD via `name() {` or `function name`."
  [cmd]
  (into #{}
        (concat (map second (re-seq #"(?:^|[;&|\n])\s*([A-Za-z_][A-Za-z0-9_-]*)\s*\(\s*\)" cmd))
                (map second (re-seq #"(?:^|[;&|\n])\s*function\s+([A-Za-z_][A-Za-z0-9_-]*)\b" cmd)))))

(defn- commands
  [cmd]
  (let [local-fns (defined-fn-names cmd)]
    (letfn [(unwrap [[w & more :as ws]]
              (cond
                (empty? ws) nil
                (or (re-find #"^[A-Za-z_]\w*=" w)
                    (local-fns w)
                    (#{"do" "then" "else" "elif" "if" "while" "until" "!" "{" "time" "nohup" "exec" "command" "setsid"} w))
                (unwrap more)
                (#{"env" "sudo" "nice" "stdbuf"} w)
                (unwrap (loop [ws more] (cond (#{"-u" "-n" "-C"} (first ws)) (recur (drop 2 ws))
                                              (some-> (first ws) (as-> x (or (option? x) (re-find #"^[A-Za-z_]\w*=" x)))) (recur (rest ws))
                                              :else ws)))
                (= "xargs" w)
                (unwrap (loop [ws more] (cond (#{"-I" "-L" "-n" "-P" "-d" "-E" "-a"} (first ws)) (recur (drop 2 ws))
                                              (some-> (first ws) option?) (recur (rest ws))
                                              :else ws)))
                (= "timeout" w)
                (unwrap (rest (loop [ws more] (cond (#{"-k" "-s"} (first ws)) (recur (drop 2 ws))
                                                    (some-> (first ws) option?) (recur (rest ws))
                                                    :else ws))))
                (and (#{"flatpak" "uv" "poetry"} w) (= "run" (first more)))
                (unwrap (drop-while option? (rest more)))
                (#{"bash" "sh"} w)
                (let [[opts args] (loop [opts [] ws more]
                                    (cond (not (some-> (first ws) option?)) [opts ws]
                                          (re-find #"^-[A-Za-z]*[oO]$" (first ws)) (recur (conj opts (first ws)) (drop 2 ws))
                                          :else (recur (conj opts (first ws)) (rest ws))))]
                  (cond (some #(re-find #"^-[a-z]*n" %) opts) nil
                        (some #(re-find #"^-[a-z]*c" %) opts) (some-> (first args) commands)
                        (seq args) [(with-meta (vec args) {:script true})]))
                (and (= "guix" w) (= "shell" (first more)) (some #{"--"} more))
                (cons ws (unwrap (rest (drop-while #(not= "--" %) more))))
                :else [ws]))]
      (mapcat unwrap (segments cmd)))))

(def self-marker
  "A line that marks a check.sh as taking the heavy slot itself, once it knows
  it has work to do, so a run whose steps are all cached green needs no slot."
  #"(?m)^(;;|#) varv-heavy: self\b")

(defn- script-file [dir w] (str (fs/path (fs/expand-home (str dir)) (fs/expand-home w))))

(defn- script-head
  [f]
  (when (fs/regular-file? f)
    (try (with-open [in (java.io.FileInputStream. (str f))]
           (String. (.readNBytes in 4096)))
         (catch java.io.IOException _ nil))))

(defn- marked-self? [dir w]
  (boolean (and (re-find #"^(\S*/)?check\.sh$" w)
                (some->> (script-head (script-file dir w)) (re-find self-marker)))))

(defn placed
  "CMD's commands, each with :dir, the directory it runs in after the cd
  commands before it, starting from DIR (default the current directory)."
  [cmd dir]
  (first (reduce (fn [[acc d] [w x :as ws]]
                   [(conj acc {:ws ws :dir d})
                    (if (and (= "cd" w) x) (str (fs/path (fs/expand-home (str d)) (fs/expand-home x))) d)])
                 [[] (or dir (str (fs/cwd)))]
                 (commands cmd))))

(defn- placed-in-scripts
  [cmd dir seen]
  (mapcat (fn [{:keys [ws dir] :as p}]
            (let [f (when (:script (meta ws)) (script-file dir (first ws)))
                  text (when (and f (not (seen f)) (not (marked-self? dir (first ws)))) (script-head f))]
              (cons p (when text (placed-in-scripts text dir (conj seen f))))))
          (placed cmd dir)))

(defn self-slotted?
  "Whether shell command CMD, run in DIR, runs a check.sh that takes the slot
  itself (self-marker)."
  [cmd & {:keys [dir]}]
  (boolean (and (string? cmd) (some (fn [{:keys [ws dir]}] (marked-self? dir (first ws))) (placed cmd dir)))))

(defn- slot-commands
  [cmd dir]
  (->> (placed-in-scripts cmd dir #{})
       (remove (fn [{:keys [ws dir]}] (marked-self? dir (first ws))))
       (map :ws)
       (remove prints-only?)))

(defn- heavy-words?
  [ws]
  (boolean (or (re-find heavy-re (str/join " " ws))
               (and (re-find browser-re (first ws)) (not-any? #(re-find screenshot-re %) ws)))))

(defn slot-kind
  "Which slot shell command CMD needs: :heavy for a test suite, a guix or make
  build, a model check, a browser session or an eval replay; :light for a
  browser screenshot and nothing heavier; nil for neither. Only a command word
  counts, so make test as a grep pattern or in a commit message does not, and
  a command that only prints or plans (make -n, --help) needs no slot. guix
  build, guix shell and guix package need none either: the laptop's guix-daemon
  runs with --max-jobs=0 and offloads every build to guix-builder
  (modules/engstrand/system/asahi.scm in ~/guix), outside the slot's cgroup, so
  holding the slot for one only made checks queue behind a remote build. guix
  system and home builds need it to evaluate the whole configuration here, and
  give it back before they build when wrap-command can split them.
  A check.sh that carries self-marker, read from DIR or the directory a cd
  before it names, needs none from its caller: it takes the slot itself. The
  first 4 KB of a script file run with bash or sh count as commands too."
  [cmd & {:keys [dir]}]
  (when (string? cmd)
    (let [cmds (slot-commands cmd dir)]
      (cond (some heavy-words? cmds) :heavy
            (some #(re-find browser-re (first %)) cmds) :light))))

(defn heavy?
  "Whether shell command CMD, run in DIR, needs the heavy slot (see slot-kind)."
  [cmd & {:keys [dir]}]
  (= :heavy (slot-kind cmd :dir dir)))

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

(defn second-lock-file
  "The second heavy slot's lock, beside the first slot's LOCK."
  [lock]
  (if (str/ends-with? lock ".lock")
    (str (subs lock 0 (- (count lock) 5)) "-2.lock")
    (str lock "-2")))

(defn ticket-file
  "The lock a heavy command needs before it may take either slot, beside the
  first slot's LOCK: whoever holds it is first in line."
  [lock]
  (if (str/ends-with? lock ".lock")
    (str (subs lock 0 (- (count lock) 5)) "-ticket.lock")
    (str lock "-ticket")))

(defn builder-lock-file
  "The lock of the queue for guix-builder, beside the laptop's LOCK."
  [lock]
  (if (str/ends-with? lock ".lock")
    (str (subs lock 0 (- (count lock) 5)) "-builder.lock")
    (str lock "-builder")))

(defn places
  "Every queue of heavy work, in the order to show them: {:place :label :lock}."
  []
  (let [lock (lock-file)]
    [{:place "laptop" :label "Laptop" :lock lock}
     {:place "builder" :label "guix-builder" :lock (builder-lock-file lock)}]))

(defn waiters-dir
  "Where the waiters for LOCK's slots keep a file each, ARRIVAL-MS-PID, holding
  `WHO: COMMAND` and flocked while the waiter lives. Its .order file, waiter
  ids first in line first, is the order the person gave them; a waiter it does
  not name comes after those it does, by arrival."
  [lock]
  (str (if (str/ends-with? lock ".lock") (subs lock 0 (- (count lock) 5)) lock) "-waiters"))

(defn second-min-mb
  "How much MemAvailable, in MB, the second heavy slot needs before it admits
  a command: VARV_HEAVY_SECOND_MIN_MB, else 3072. The /heavy cgroup caps both
  jobs together at 6 GB, so 3 GB free leaves headroom alongside desktop apps
  without collapsing the laptop to a single serial lane."
  []
  (or (some-> (sysenv/getenv "VARV_HEAVY_SECOND_MIN_MB") parse-long) 3072))

(defn who
  "Who is asking, for the waiting message: the Worker (W108) or conversation
  of this varv session, else the pid."
  []
  (let [conv (some-> (sysenv/getenv "VARV_PORT_FILE") fs/parent fs/file-name str)]
    (cond (nil? conv) (str "pid " (.pid (java.lang.ProcessHandle/current)))
          (str/starts-with? conv "super-") (subs conv 6)
          :else conv)))

(defn- q
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn requests-dir
  "Where a slot holder asks the root helper for its memory cap
  (desktop/build/root-helper/root-helper.scm): VARV_HEAVY_CGROUP_REQUESTS, else
  /run/root-helper/requests."
  []
  (or (sysenv/getenv "VARV_HEAVY_CGROUP_REQUESTS") "/run/root-helper/requests"))

(defn- json-str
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

(defn- ticket-pids
  [lock]
  (let [ticket (ticket-file lock)
        {:keys [holder waiters]} (queue-now ticket)
        first-pid (when holder
                    (or (try (some->> (slurp (holder-file ticket)) str/trim parse-long) (catch Exception _ nil))
                        holder))]
    (into (if first-pid [first-pid] []) waiters)))

(defn proc-stat
  "The fields of /proc/PID/stat after the command name, nil once PID is gone."
  [pid]
  (when-let [s (try (String. (fs/read-all-bytes (str "/proc/" pid "/stat"))) (catch Exception _ nil))]
    (str/split (subs s (+ 2 (str/last-index-of s ")"))) #"\s+")))

(defn- order-file [lock] (str (fs/path (waiters-dir lock) ".order")))

(defn- held-by
  "The entries [PID FILE] of HOLDS where PID holds a flock on FILE, from the
  process's own fdinfo. The kernel hands out /proc/locks a page at a time, so
  once the machine's locks fill more than one, a read misses held locks while
  others come and go, and a live job looked gone."
  [holds]
  (when (seq holds)
    (let [out (:out (apply (requiring-resolve 'babashka.process/shell) {:out :string :err :discard :continue true}
                           "stat" "-c" "%i %n" (map second holds)))
          inodes (into {} (map #(vec (reverse (str/split % #" " 2)))) (str/split-lines out))
          fdinfo (fn [pid]
                   (try (vec (for [f (fs/list-dir (str "/proc/" pid "/fdinfo"))]
                               (try (String. (fs/read-all-bytes f)) (catch Exception _ ""))))
                        (catch Exception _ nil)))]
      (filterv (fn [[pid f]]
                 (when-let [inode (get inodes (str f))]
                   (some #(re-find (re-pattern (str "(?m)^lock:.* FLOCK .*:" inode " ")) %) (fdinfo pid))))
               holds))))

(defn- waiter-est-s [dir id]
  (or (try (some-> (slurp (str (fs/path dir (str ".est-" id)))) str/trim parse-long)
           (catch Exception _ nil))
      60))

(defn waiting
  "Who waits for the heavy slots of LOCK, next to run first: [{:id :pid :text
  :since-ms :est-s}], :text the waiter's `WHO: COMMAND`. Waiters explicitly
  ordered by move! (.order) come first; remaining waiters are ordered by
  shortest-job-first with aging (effective score = est_s - waited_s/2,
  tie-breaking FIFO by :id). Equal-cost waiters stay in strict FIFO order."
  [lock]
  (let [dir (waiters-dir lock)
        files (when (fs/directory? dir) (remove #(str/starts-with? (fs/file-name %) ".") (map str (fs/list-dir dir))))
        order (try (remove str/blank? (str/split-lines (slurp (order-file lock)))) (catch Exception _ nil))
        rank (into {} (map-indexed (fn [i id] [id i])) order)
        now-s (quot (System/currentTimeMillis) 1000)
        sjf? (not= "0" (sysenv/getenv "VARV_HEAVY_SJF"))
        mine (->> (for [[pid f] (held-by (keep (fn [f] (some-> (re-find #"/\d+-(\d+)$" f) second parse-long (vector f))) files))
                        :let [id (str (fs/file-name f))
                              ms (re-find #"^\d+" id)
                              text (try (str/trim (slurp f)) (catch Exception _ nil))]
                        :when text
                        :let [since-ms (parse-long ms)
                              est-s (waiter-est-s dir id)
                              waited-s (max 0 (- now-s (quot since-ms 1000)))
                              score (if sjf? (- est-s (quot waited-s 2)) 0)]]
                    {:id id :pid pid :since-ms since-ms :est-s est-s :score score :text text})
                  (sort-by (fn [{:keys [id score]}]
                             [(if (contains? rank id) 0 1)
                              (get rank id 0)
                              score
                              id])))
        known (into #{} (map :pid) mine)]
    (into (vec (for [pid (ticket-pids lock)
                     :when (not (or (known pid) (known (some-> (proc-stat pid) (nth 1 nil) parse-long))))]
                 {:pid pid}))
          mine)))

(defn heavy-waiters
  "The pids waiting for the heavy slots of LOCK, first in line first."
  [lock]
  (mapv :pid (waiting lock)))

(defn- gone! [what]
  (throw (ex-info what {:error :gone})))

(defn move!
  "Put waiter ID of LOCK's queue right before waiter BEFORE, or last when
  BEFORE is nil. Throws {:error :gone} when either no longer waits."
  [lock id before]
  (let [ids (keep :id (waiting lock))
        others (remove #{id} ids)]
    (when-not (some #{id} ids) (gone! "It no longer waits."))
    (when (and before (not (some #{before} others))) (gone! "The queue changed; look again."))
    (let [[ahead behind] (split-with #(not= before %) others)
          f (order-file lock)
          tmp (str f "." (random-uuid))]
      (spit tmp (str (str/join "\n" (concat ahead [id] behind)) "\n"))
      (fs/move tmp f {:replace-existing true :atomic-move true})
      nil)))

(defn cancel!
  "Take waiter ID out of LOCK's queue. A waiter must unlink its own file to
  start, so either it starts or this cancels it, never both. Throws {:error
  :gone} when it no longer waits."
  [lock id]
  (when-not (and (re-matches #"\d+-\d+" (str id))
                 (some #{id} (map :id (waiting lock)))
                 (fs/delete-if-exists (fs/path (waiters-dir lock) id)))
    (gone! "It no longer waits: it started, ended or was cancelled.")))

(def ^:private holder-re #"^([^:]+): (.*) since \S+, pid (\d+)$")

(defn holder-label
  "The holder file's line, `WHO: COMMAND since HH:MM:SS, pid N`, as {:who :cmd :pid}."
  [line]
  (when-let [[_ who cmd pid] (some->> line str/trim (re-find holder-re))]
    {:who who :cmd cmd :pid (parse-long pid)}))

(defn running
  "The commands in LOCK's two slots: [{:id :lane :pid :who :cmd :since-ms}]. The
  :id names the process by its start time as well as its pid, which the kernel
  reuses."
  [lock]
  (vec (for [[lane l] [[1 lock] [2 (second-lock-file lock)]]
             :let [f (fs/file (holder-file l))
                   {:keys [pid] :as label} (when (.exists f) (holder-label (slurp f)))
                   locker (if (and pid (seq (held-by [[pid l]]))) pid (:holder (queue-now l)))]
             :when locker
             :let [ticks (some-> pid proc-stat (nth 19 nil))]]
         (assoc label :lane lane :pid (or pid locker) :id (when ticks (str ticks "-" pid))
                :since-ms (when (.exists f) (.lastModified f))))))

(defn- stopped-file [lock pid] (str (fs/path (waiters-dir lock) (str ".stopped-" pid))))

(defn stop!
  "End running command ID of LOCK's slots: TERM to every process under its
  wrapper, or KILL when it was asked to stop before. The wrapper itself lives on
  to say what happened. Throws {:error :gone} when it no longer runs."
  [lock id]
  (let [{:keys [pid]} (or (some #(when (and id (= id (:id %))) %) (running lock))
                          (gone! "It no longer runs."))
        f (stopped-file lock pid)
        again? (fs/exists? f)]
    (fs/create-dirs (fs/parent f))
    (spit f "")
    (when-let [h (.orElse (java.lang.ProcessHandle/of pid) nil)]
      (doseq [^java.lang.ProcessHandle child (vec (iterator-seq (.iterator (.descendants ^java.lang.ProcessHandle h))))]
        (if again? (.destroyForcibly child) (.destroy child))))))

(defn hold-history
  "The durations in ms of the last N heavy-slot holds, oldest first, from the
  heavy.hold spans at the end of obs's spans file in DIR. Holds of the
  screenshot slot and of the builder's queue do not count."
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
                (filter #(and (str/includes? % "\"name\":\"heavy.hold\"") (not (re-find #"\"slot\":\"(light|builder)\"" %))))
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
        waiters (if (= :heavy kind) (heavy-waiters lock) waiters)
        lane2 (when (and (= :heavy kind) (not holder)) (second-lock-file lock))
        holder (or holder (some-> lane2 queue-now :holder))
        hf (fs/file (holder-file (or lane2 lock)))]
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
  TIMEOUT-S seconds, exiting 75 if it stays taken. Without TIMEOUT-S it is
  default-timeout-s, a job's when JOB? or when this process runs inside a job
  (VARV_JOB is set). The exit status is CMD's.
  The locks' descriptors are closed for CMD, so a process CMD leaves behind
  cannot hold a slot.

  KIND :heavy (the default) uses LOCK or the second slot's lock
  (second-lock-file): alone at once, but beside a command holding the other
  one only while the MemAvailable line of MEMINFO (default /proc/meminfo)
  shows at least SECOND-MIN-MB (second-min-mb). A waiter keeps a file in
  waiters-dir, and a new command joins that queue rather than pass it. The
  first in line holds the ticket (ticket-file), blocks on LOCK in steps of 2 s
  and tries the second slot between them, so it takes whichever frees first
  while memory allows, then lets the ticket go. Each step it also looks
  whether the person moved it back or cancelled it, which exits 75 too. Once it
  holds a slot it asks the root helper to move it into its own memory-capped
  cgroup, so a runaway job meets its own OOM, and goes on uncapped after 3 s
  without one. KIND :light, for screenshots, uses the lock beside it
  (light-lock-file) and no cgroup, so a screenshot waits only for other
  screenshots. A wait records an obs span heavy.wait (ok, timeout or cancelled,
  with the holders of the busy lanes) and the hold one heavy.hold (with CMD's
  exit, whether it ran capped and which lane, 1 or 2), each with its slot, so
  obs trace --name heavy shows the queue.

  BUILDER? says that LOCK is guix-builder's (builder-lock-file). It runs one
  check at a time, whatever memory the laptop has, its spans' slot is builder,
  and a command the person stops exits with stopped-exit."
  [cmd & {:keys [who timeout-s job? lock requests kind note meminfo second-min-mb est-s builder?]}]
  (let [kind (or kind :heavy)
        light? (= :light kind)
        timeout-s (or timeout-s (default-timeout-s :job? (or job? (not (str/blank? (sysenv/getenv "VARV_JOB"))))))
        est-s (long (or est-s (estimate-cmd-s cmd)))
        soak? (and (not light?) (>= est-s 600))
        lock (cond-> (or lock (lock-file)) light? light-lock-file)
        lock2 (second-lock-file lock)
        ticket (ticket-file lock)
        holder (holder-file lock)
        waiters (waiters-dir lock)
        requests (or requests (requests-dir))
        who (or who (varv.heavy/who))
        min-kb (if builder? Long/MAX_VALUE (* 1024 (long (or second-min-mb (varv.heavy/second-min-mb)))))
        slot-name (if light? "screenshot slot" "heavy-job slot")
        attrs (str "\"who\":" (json-str who) ",\"cmd\":" (json-str (label cmd)) ",\"slot\":" (json-str (if builder? "builder" (name kind))) ",\"est_s\":" est-s)]
    (str (span-fn (obs-dir))
         "mkdir -p " (q (str (fs/parent lock))) "\n"
         "exec 9>>" (q lock) "\n"
         "busy() { flock -n \"$1\" && { flock -u \"$1\"; return 1; }; return 0; }\n"
         "holder_of() { busy \"$1\" && head -c 200 \"$2\" 2>/dev/null | tr -d '\"\\\\\\n\\r'; }\n"
         (if light?
           (str "runs() { holder_of 9 " (q holder) "; }\n"
                "take() { flock -n 9 && lane=1; }\n")
           (str "exec 8>>" (q lock2) " 7>>" (q ticket) "\n"
                "queue=" (q waiters) " me=$(date +%s%3N)-$$ my_est=" est-s "\n"
                "ticket() { flock \"$@\" 7 6>&- && echo $$ > " (q (holder-file ticket)) "; }\n"
                "enter() { mkdir -p \"$queue\" && printf '%s\\n' \"$my_est\" > \"$queue/.est-$me\" && exec 6>\"$queue/.$me\" && flock 6 && printf '%s\\n' " (q (str who ": " (label cmd))) " >&6 && mv \"$queue/.$me\" \"$queue/$me\"; }\n"
                "leave() { rm -f \"$queue/.est-$me\" 2>/dev/null; unlink \"$queue/$me\" 2>/dev/null; }\n"
                "waits() { [ -e \"$queue/$1\" ] && ! flock -n \"$queue/$1\" rm -f \"$queue/$1\" \"$queue/.est-$1\"; }\n"
                "score_of() {\n"
                "  local id=$1 now=$2 est since waited\n"
                "  [ \"${VARV_HEAVY_SJF:-1}\" = 0 ] && { echo 0; return; }\n"
                "  est=$(cat \"$queue/.est-$id\" 2>/dev/null); [ -n \"$est\" ] || est=60\n"
                "  since=${id%%-*}; since=$((since / 1000))\n"
                "  waited=$((now - since)); [ \"$waited\" -lt 0 ] && waited=0\n"
                "  echo $((est - waited / 2))\n"
                "}\n"
                "ahead() {\n"
                "  local id now my_score o_score in_order=0\n"
                "  if [ -e \"$queue/.order\" ]; then\n"
                "    while read -r id; do\n"
                "      [ \"$id\" = \"$me\" ] && { in_order=1; break; }\n"
                "      [ -n \"$id\" ] && waits \"$id\" && return 0\n"
                "    done < \"$queue/.order\"\n"
                "    [ \"$in_order\" = 1 ] && return 1\n"
                "  fi\n"
                "  now=$(date +%s)\n"
                "  my_score=$(score_of \"$me\" \"$now\")\n"
                "  for id in \"$queue\"/*; do\n"
                "    id=${id##*/}\n"
                "    [ \"$id\" = '*' ] && break\n"
                "    [ \"$id\" = \"$me\" ] && continue\n"
                "    waits \"$id\" || continue\n"
                "    o_score=$(score_of \"$id\" \"$now\")\n"
                "    if [ \"$o_score\" -lt \"$my_score\" ] || { [ \"$o_score\" -eq \"$my_score\" ] && [[ \"$id\" < \"$me\" ]]; }; then\n"
                "      return 0\n"
                "    fi\n"
                "  done\n"
                "  return 1\n"
                "}\n"
                "roomy() {\n"
                "  local k v rest\n"
                "  [ -r " (q (or meminfo "/proc/meminfo")) " ] || return 1\n"
                "  while read -r k v rest; do\n"
                "    [ \"$k\" = MemAvailable: ] && { [ \"$v\" -ge " min-kb " ] 2>/dev/null; return; }\n"
                "  done < " (q (or meminfo "/proc/meminfo")) "\n"
                "  return 1\n"
                "}\n"
                "first() { busy 8 && ! roomy && { flock -u 9; return 1; }; lane=1; }\n"
                "runs() { local a b; a=$(holder_of 9 " (q holder) "); b=$(holder_of 8 " (q (holder-file lock2)) "); printf '%s' \"$a${a:+${b:+ and }}$b\"; }\n"
                "lanes() { flock -n 9 && first || { roomy && flock -n 8 && lane=2; }; }\n"
                "take() { ticket -n && { ! ahead && lanes || { flock -u 7; false; }; }; }\n"))
         "lane=\n"
         (when-not light?
           (str "cancelled() {\n"
                "  echo " (q (str cancelled-line ": it did not run. The person cancelled it, so do not run it again unless they ask.")) " >&2\n"
                "  span heavy.wait \"$asked\" cancelled " (q (str "{" attrs ",\"holder\":\"")) "\"$held_by\"" (q "\"}") "\n"
                "  exit " timeout-exit "\n"
                "}\n"))
         "asked=$(date +%s%3N)\n"
         "waited=\n"
         "if ! take; then\n"
         (if (and builder? (zero? timeout-s))
           (str "  exit " timeout-exit "\nfi\n")
           (str "  waited=1\n"
                "  held_by=$(runs)\n"
                "  echo \"" (if light? (str "varv: waiting for the " slot-name) waiting-line) " held by ${held_by:-another process}; "
                (cond light? "one screenshot runs at a time"
                      builder? "guix-builder runs one check at a time"
                      :else (str "a second heavy command runs only while " (quot min-kb 1024) " MB is available"))
                " (timeout " timeout-s " s)\" >&2\n"
                (when note (str "  echo " (q note) " >&2\n"))
                "  deadline=$((SECONDS + " timeout-s "))\n"
                (when-not light? "  enter || { echo \"varv: could not join the heavy queue in $queue\" >&2; exit 1; }\n")
                "  until [ -n \"$lane\" ]; do\n"
                "    left=$((deadline - SECONDS))\n"
                "    if [ \"$left\" -le 0 ]; then\n"
                "      echo \"varv: gave up after " timeout-s " s waiting for the " slot-name " held by $(h=$(runs); echo \"${h:-another process}\")\" >&2\n"
                (when-not light? "      leave\n")
                "      span heavy.wait \"$asked\" timeout " (q (str "{" attrs ",\"holder\":\"")) "\"$held_by\"" (q "\"}") "\n"
                "      exit " timeout-exit "\n"
                "    fi\n"
                (if light?
                  "    flock -w \"$left\" 9 && lane=1\n"
                  (str "    w=$((left < 2 ? left : 2))\n"
                       "    [ -e \"$queue/$me\" ] || cancelled\n"
                       "    ticket -w \"$w\" || continue\n"
                       "    if ahead; then flock -u 7; sleep 0.1 6>&-; continue; fi\n"
                       "    if flock -w \"$w\" 9 6>&-; then\n"
                       "      if ahead; then flock -u 9; continue; fi\n"
                       "      first || { roomy && flock -n 8 && lane=2; } || sleep \"$w\" 6>&-\n"
                       "    else roomy && ! ahead && flock -n 8 && lane=2; fi\n"
                       "    if [ -n \"$lane\" ]; then leave || cancelled; fi\n"))
                "  done\n"
                "  span heavy.wait \"$asked\" ok " (q (str "{" attrs ",\"holder\":\"")) "\"$held_by\"" (q "\"}") "\n"
                "fi\n"))
         (when-not light? (str "exec 7>&- 6>&-\nstopped=\"$queue/.stopped-$$\"; rm -f \"$stopped\"\n"))
         "held=" (q holder) "\n"
         (when-not light? (str "[ \"$lane\" = 2 ] && held=" (q (holder-file lock2)) "\n"))
         "printf '%s\\n' " (q (str who ": " (label cmd))) "\" since $(date +%H:%M:%S), pid $$\" > \"$held\"\n"
         "capped=false\n"
         (when-not light?
           (str "if [ -d " (q requests) " ] && : > " (q requests) "/heavy-$$ 2>/dev/null; then\n"
                "  for _ in $(seq 30); do grep -q '^0::/heavy/' /proc/$$/cgroup && { capped=true; break; }; sleep 0.1; done\n"
                "  $capped || echo 'varv: the heavy job runs without its memory cap (the root helper did not move it)' >&2\n"
                "fi\n"))
         "export " (if light? light-held-var held-var) "=1\n"
         (when-not light? (str "[ -z \"$waited\" ] || echo " (q started-line) " >&2\n"))
         "started=$(date +%s%3N)\n"
         (when-not light? "( [ -e \"$stopped\" ] || exec ") (when soak? "nice -n 15 ") "bash -c " (q cmd) " bash 9>&-" (when-not light? " 8>&- )") "\n"
         "rc=$?\n"
         (when-not light?
           (str "if [ -e \"$stopped\" ]; then rm -f \"$stopped\"; rc=" (if builder? stopped-exit timeout-exit) "; echo " (q (str cancelled-line ": stopped while running, by the person. Do not run it again unless they ask.")) " >&2; fi\n"))
         "span heavy.hold \"$started\" \"$([ $rc = 0 ] && echo ok || echo error)\" " (q (str "{" attrs ",\"exit\":")) "$rc" (q ",\"capped\":") "$capped" (q ",\"lane\":") "$lane" (q "}") "\n"
         "exit $rc\n")))

(defn- scan-word
  [^String s i]
  (let [n (count s)
        i (loop [k i] (if (and (< k n) (Character/isWhitespace (.charAt s k))) (recur (inc k)) k))]
    (when (< i n)
      (let [c0 (.charAt s i)]
        (when-not (or (#{\; \& \| \newline \( \) \`} c0)
                      (and (= c0 \$) (< (inc i) n) (= \( (.charAt s (inc i)))))
          (loop [k i, in-q nil, sb (StringBuilder.)]
            (let [c (when (< k n) (.charAt s k))]
              (cond
                (nil? c) (when-not in-q {:start i :end k :raw (subs s i k) :text (.toString sb)})
                (= in-q \') (if (= c \') (recur (inc k) nil sb) (recur (inc k) in-q (.append sb c)))
                (= in-q \") (cond (= c \") (recur (inc k) nil sb)
                                  (and (= c \\) (< (inc k) n)) (recur (+ k 2) in-q (.append sb (.charAt s (inc k))))
                                  :else (recur (inc k) in-q (.append sb c)))
                (or (= c \') (= c \")) (recur (inc k) c sb)
                (and (= c \\) (< (inc k) n)) (recur (+ k 2) nil (.append sb (.charAt s (inc k))))
                (or (Character/isWhitespace c) (#{\; \& \| \newline \( \) \`} c)
                    (and (= c \$) (< (inc k) n) (= \( (.charAt s (inc k)))))
                {:start i :end k :raw (subs s i k) :text (.toString sb)}
                :else (recur (inc k) nil (.append sb c))))))))))

(defn- has-unquoted-op?
  [^String s]
  (let [n (count s)]
    (loop [k 0, in-q nil]
      (if (>= k n)
        false
        (let [c (.charAt s k)]
          (cond
            (= in-q \') (recur (inc k) (when-not (= c \') in-q))
            (= in-q \") (cond (= c \") (recur (inc k) nil)
                              (and (= c \\) (< (inc k) n)) (recur (+ k 2) in-q)
                              :else (recur (inc k) in-q))
            (or (= c \') (= c \")) (recur (inc k) c)
            (and (= c \\) (< (inc k) n)) (recur (+ k 2) nil)
            (or (#{\; \& \| \newline \( \) \`} c)
                (and (= c \$) (< (inc k) n) (= \( (.charAt s (inc k))))) true
            :else (recur (inc k) nil)))))))

(defn split-guix-shell
  "When CMD is an optional `cd DIR &&` followed by `guix shell <args> -- <inner>`
  with no shell operators outside quotes in `<args>` or `<inner>`, returns
  {:prefix :inner :cd-dir}. Lets `guix shell` resolve its profile outside the
  heavy slot while only `<inner>` holds the lock."
  [cmd]
  (when (string? cmd)
    (let [n (count cmd)
          skip-ws (fn [i] (loop [k i] (if (and (< k n) (Character/isWhitespace (.charAt ^String cmd k))) (recur (inc k)) k)))
          w0 (scan-word cmd 0)
          [pos cd-dir]
          (if (and w0 (= "cd" (:text w0)))
            (let [w1 (scan-word cmd (:end w0))
                  after (when w1 (skip-ws (:end w1)))]
              (if (and w1 after (<= (+ after 2) n) (= "&&" (subs cmd after (+ after 2))))
                [(skip-ws (+ after 2)) (:text w1)]
                [0 nil]))
            [0 nil])
          g1 (scan-word cmd pos)
          g2 (when (and g1 (= "guix" (:text g1))) (scan-word cmd (:end g1)))]
      (when (and g2 (= "shell" (:text g2)))
        (loop [k (:end g2)]
          (when-let [w (scan-word cmd k)]
            (if (= "--" (:text w))
              (let [inner (str/trim (subs cmd (:end w)))]
                (when (and (seq inner) (not (has-unquoted-op? inner)))
                  {:prefix (subs cmd 0 (:end w)) :inner inner :cd-dir cd-dir}))
              (recur (:end w)))))))))

(defn- splittable-guix-build?
  [[tool what action & args]]
  (and (= "guix" tool) (#{"home" "system"} what) (= "build" action)
       (every? #(or (not (option? %)) (re-find #"^(-L|-e|--(load-path|expression)=.*|--save-provenance)$" %)) args)))

(defn- only-guix-builds-heavy?
  [cmd dir]
  (let [guix-build? (fn [[tool what & more]] (and (= "guix" tool) (#{"home" "system"} what) (some #{"build"} more)))
        own (filter guix-build? (segments cmd))
        heavy (filter heavy-words? (slot-commands cmd dir))]
    (and (seq own) (every? splittable-guix-build? own) (= own heavy))))

(defn- build-outside-slot
  [cmd wrapped-eval]
  (str "guix() {\n"
       "  case \"$1 $2\" in 'home build'|'system build') ;; *) command guix \"$@\"; return ;; esac\n"
       "  local eval drv\n"
       "  printf -v eval '%q ' guix \"$@\" -d\n"
       "  drv=$(VARV_GUIX_EVAL=$eval bash -c " (q wrapped-eval) ") && command guix build \"$drv\"\n"
       "}\n"
       cmd))

(defn wrap-command
  "Wrap CMD for slot KIND (or return CMD unchanged when KIND is nil), letting a
  top-level `guix shell ... -- <heavy>` resolve its profile outside the lock.
  When guix home and system builds are all that is heavy in CMD, only their
  evaluation holds the slot: the builds run on guix-builder, and guix offload can
  wait there for as long as the machine is busy (T870). WHOLE? keeps all of CMD
  in the slot."
  [cmd kind & {:keys [dir whole?] :as opts}]
  (if (nil? kind)
    cmd
    (let [opts (dissoc opts :dir :whole?)
          lock (cond-> (or (:lock opts) (lock-file)) (= :light kind) light-lock-file)
          wrap-opts (mapcat identity (merge {:kind kind :note (wait-note lock kind)} opts))]
      (if-let [{:keys [prefix inner cd-dir]} (when (= :heavy kind) (split-guix-shell cmd))]
        (let [eff-dir (if (and cd-dir dir) (str (fs/path (fs/expand-home (str dir)) (fs/expand-home cd-dir))) (or cd-dir dir))]
          (if (= :heavy (slot-kind inner :dir eff-dir))
            (str prefix " bash -c " (q (apply wrap inner wrap-opts)))
            (apply wrap cmd wrap-opts)))
        (if (and (= :heavy kind) (not whole?) (only-guix-builds-heavy? cmd dir))
          (build-outside-slot cmd (apply wrap (str "# " (label cmd) "\neval \"$VARV_GUIX_EVAL\"") wrap-opts))
          (apply wrap cmd wrap-opts))))))

(def ^:private builder-cmd-re
  "A command line that is one Bazel test, monorepo-check or make check and nothing
  else, but for a cd, time or timeout before it and a redirect or a filter such as tail
  or grep after it. Groups: what
  comes before, the tool's directory, the tool, its arguments, what comes after."
  (let [word "(?:[\\w@:/.=+,-]+|'[^']*')"]
    (re-pattern (str "\\s*((?:cd " word " && )?(?:time )?(?:timeout \\d+ )?)([\\w./-]*/)?(bazel-runner|bazel|monorepo-check|make check)"
                     "((?: +" word ")*)"
                     "((?: *> *[\\w./-]+)?(?: +2>&1)?(?: *\\| *(?:tail|head|grep|cut)(?: +" word ")*)*)\\s*"))))

(defn on-builder
  "The command that tries shell command CMD's tests on guix-builder, or nil when
  only the laptop can run it: monorepo-check --builder for a plain monorepo-check,
  make check or bazel test. That fails when the builder leaves out a test the laptop runs. A bazel flag it cannot pass on, --local or an
  environment variable set in front keeps CMD here."
  [cmd]
  (when-let [[_ before dir tool args after] (re-matches builder-cmd-re (str cmd))]
    (let [words (remove str/blank? (re-seq #"'[^']*'|\S+" args))
          args (case tool
                 "make check" (when (and (empty? words) (nil? dir)) [])
                 "monorepo-check" (when-not (some #{"--builder" "--local" "--no-runner" "--dry-run" "--help" "-h"} words) (remove #{"--builder-first"} words))
                 (let [[sub & more] (remove #{"--"} words)
                       {targets true flags false} (group-by #(str/starts-with? % "//") more)
                       tier (remove #{"--test_output=errors" "--keep_going"} flags)]
                   (when (and (= "test" sub) (seq targets))
                     (case (vec tier)
                       ["--config=fast"] targets
                       ["--config=verify"] (cons "--verify" targets)
                       nil))))]
      (when args
        (str before (or dir "\"$(jj root)\"/desktop/bin/") "monorepo-check --builder"
             (str/join (map #(str " " %) args)) after)))))

(defn builder-first
  "LOCAL, the script that runs heavy command CMD on the laptop, preceded by a try
  on guix-builder when on-builder knows how. The try holds no laptop slot and
  waits for nobody: when the builder is busy or away, LOCAL runs at once. Only a
  pass there is final, since a test can fail there and pass here (Neoverse N1,
  4 KB pages, two CPUs); LOCAL then finds the rest of the results in the shared
  cache. The try ends after LIMIT-S seconds. OPTS are wrap's."
  [cmd local & {:keys [lock limit-s] :or {limit-s 1800} :as opts}]
  (if-let [remote (on-builder cmd)]
    (let [tried (apply wrap (str "timeout " limit-s " bash -o pipefail -c " (q remote))
                       (mapcat identity (assoc (select-keys opts [:who :requests :est-s])
                                               :lock (builder-lock-file (or lock (lock-file))) :timeout-s 0 :builder? true)))]
      (str "bash -c " (q tried) "\nrc=$?\n"
           "case $rc in 0) exit 0 ;; " stopped-exit ") exit " timeout-exit " ;; esac\n"
           "echo \"" fallback-line " (exit $rc), so the laptop runs it\" >&2\n"
           local))
    local))

(defn command
  "CMD as it should run: wrapped in the slot slot-kind names, unless this
  process already holds the heavy slot or, for a screenshot, the screenshot
  slot. For `guix shell ... -- <heavy>`, wraps only `<heavy>` so Guix profile
  resolution and offloaded builds do not hold the local heavy slot. The wait
  note is read now, so it shows the queue CMD joins. With HEAVY true, CMD takes
  the heavy slot whatever its words say. guix-builder gets the first try at a
  command it can run (builder-first)."
  [cmd & {:keys [heavy] :as opts}]
  (let [dir (:dir opts)
        opts (dissoc opts :heavy)
        kind (if heavy :heavy (slot-kind cmd :dir dir))
        held (or (held?) (and (= :light kind) (some? (sysenv/getenv light-held-var))))]
    (if (or (nil? kind) held)
      cmd
      (cond->> (apply wrap-command cmd kind (mapcat identity (assoc opts :whole? heavy)))
        (= :heavy kind) (#(apply builder-first cmd % (mapcat identity opts)))))))

(defn reexec-held!
  "Unless this process already holds the slot, replace it with ARGV run in the
  slot, so a bb task such as bb test takes the slot however it was started.
  Returns only when the slot is held. With run-timeout-var set, as wf sets it
  for a self-slotted gate, ARGV gets that many seconds once it holds the slot."
  [argv]
  (when-not (held?)
    (let [limit (some-> (sysenv/getenv run-timeout-var) parse-long)]
      ((requiring-resolve 'babashka.process/exec) "bash" "-c"
       (wrap (str (when limit (str "timeout " limit " ")) (str/join " " (map q argv))))))))

(defn- shim-script
  "POSIX shell wrapper for TOOL that acquires the heavy lock when invoked for a
  heavy subcommand outside VARV_HEAVY_SLOT, so nested scripts, shell functions,
  or subprocesses cannot bypass the queue."
  [shim-dir tool default-lock]
  (let [check-case (case tool
                     ("bazel" "bazel-runner")
                     (str "sub=\n"
                          "for a in \"$@\"; do\n"
                          "  case \"$a\" in --help|--version) exec \"$real\" \"$@\" ;; --) continue ;; -*) continue ;; *) sub=\"$a\"; break ;; esac\n"
                          "done\n"
                          "case \"$sub\" in build|test|run|coverage) ;; *) exec \"$real\" \"$@\" ;; esac\n")
                     "zig"
                     (str "sub=\n"
                          "for a in \"$@\"; do\n"
                          "  case \"$a\" in --help|--version|-l|--list-steps) exec \"$real\" \"$@\" ;; -*) continue ;; *) sub=\"$a\"; break ;; esac\n"
                          "done\n"
                          "case \"$sub\" in build|test) ;; *) exec \"$real\" \"$@\" ;; esac\n"))]
    (str "#!/bin/sh\n"
         "set -eu\n"
         "shim_dir=" (q shim-dir) "\n"
         "real=\n"
         "clean_path=\n"
         "old_ifs=$IFS; IFS=:\n"
         "for d in $PATH; do\n"
         "  [ \"$d\" = \"$shim_dir\" ] && continue\n"
         "  clean_path=\"${clean_path:+$clean_path:}$d\"\n"
         "  if [ -z \"$real\" ] && [ -x \"$d/" tool "\" ] && [ ! -d \"$d/" tool "\" ]; then real=\"$d/" tool "\"; fi\n"
         "done\n"
         "IFS=$old_ifs\n"
         "[ -n \"$real\" ] || { echo \"varv-heavy-shim: " tool " not found on PATH\" >&2; exit 127; }\n"
         "if [ -n \"${" held-var ":-}\" ] || [ -n \"${VARV_HEAVY_NO_SHIM:-}\" ]; then PATH=\"$clean_path\" exec \"$real\" \"$@\"; fi\n"
         check-case
         "lock=\"${VARV_HEAVY_LOCK:-" default-lock "}\"\n"
         "mkdir -p \"$(dirname \"$lock\")\"\n"
         "exec 9>>\"$lock\"\n"
         "flock 9\n"
         "if [ -w '/run/root-helper/requests' ] && touch \"/run/root-helper/requests/heavy-$$\" 2>/dev/null; then\n"
         "  for _ in 1 2 3 4 5 6 7 8 9 10; do grep -q '^0::/heavy/' \"/proc/$$/cgroup\" 2>/dev/null && break; sleep 0.05; done\n"
         "fi\n"
         "export " held-var "=1\n"
         "export PATH=\"$clean_path\"\n"
         (if (= tool "bazel")
           (str "if [ -z \"${BAZEL_NO_RUNNER:-}\" ]; then\n"
                "  case \"$sub\" in build|test|query|cquery|aquery|coverage)\n"
                "    ws_root=$(jj root 2>/dev/null || true)\n"
                "    if [ -n \"$ws_root\" ] && [ -x \"$ws_root/desktop/bin/bazel-runner\" ]; then\n"
                "      \"$ws_root/desktop/bin/bazel-runner\" --repo \"$ws_root\" -- \"$@\" 9>&-\n"
                "      exit $?\n"
                "    fi ;;\n"
                "  esac\n"
                "fi\n")
           "")
         "\"$real\" \"$@\" 9>&-\n"
         "rc=$?\n"
         "exit $rc\n")))

(defn ensure-shim-dir!
  "Write idempotent PATH shims for bazel, bazel-runner and zig beside LOCK
  (default lock-file) and return the shim directory path."
  ([] (ensure-shim-dir! (lock-file)))
  ([lock]
   (let [dir (str (fs/path (fs/parent lock) "heavy-shims"))]
     (fs/create-dirs dir)
     (doseq [tool ["bazel" "bazel-runner" "zig"]]
       (let [p (str (fs/path dir tool))
             body (shim-script dir tool lock)]
         (when-not (and (fs/exists? p) (= body (try (slurp p) (catch Exception _ nil))))
           (let [tmp (str p ".tmp-" (System/nanoTime))]
             (spit tmp body)
             (fs/set-posix-file-permissions tmp "rwxr-xr-x")
             (fs/move tmp p {:replace-existing true})))))
     dir)))

(defn shim-env
  "Extra environment map prepending the heavy-slot shim dir to PATH, or {} when
  this process already holds the slot or shims are disabled."
  ([] (shim-env (lock-file)))
  ([lock]
   (if (or (held?) (some? (sysenv/getenv "VARV_HEAVY_NO_SHIM")))
     {}
     (let [dir (ensure-shim-dir! lock)
           path (or (System/getenv "PATH") "/run/current-system/profile/bin:/bin:/usr/bin")]
       {"PATH" (if (str/starts-with? path (str dir ":")) path (str dir ":" path))}))))
