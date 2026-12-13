;; Pure readers of /proc and /sys text, and the label a process is known by.
;; desktop/lib/obs/collect.clj does the reading; these take strings so
;; desktop/build/obs/test.bb can feed them fixtures.
(ns obs.proc
  (:require [clojure.string :as str]))

(defn kv-kb
  "{field kB} from text of `Name:   123 kB` lines (meminfo, smaps_rollup, status)."
  [text]
  (into {} (for [[_ k v] (re-seq #"(?m)^([A-Za-z_()0-9]+):\s+(\d+)" (or text ""))]
             [k (parse-long v)])))

(defn stat
  "Fields of /proc/PID/stat: {:comm :ppid :ticks (utime+stime) :start (ticks after boot)}.
  The comm can hold spaces and parentheses, so fields count from the last ')'."
  [text]
  (when-let [close (some-> text (str/last-index-of ")"))]
    (let [comm (subs text (inc (str/index-of text "(")) close)
          f (str/split (str/trim (subs text (inc close))) #" ")]
      (when (> (count f) 19)
        {:comm comm
         :ppid (parse-long (nth f 1))
         :ticks (+ (parse-long (nth f 11)) (parse-long (nth f 12)))
         :start (parse-long (nth f 19))}))))

(defn rss-kb
  "Resident kB from /proc/PID/statm, given the page size in kB."
  [text page-kb]
  (some-> text (str/split #" ") second parse-long (* page-kb)))

(defn rollup
  "{:rss-kb :pss-kb :swap-kb} from /proc/PID/smaps_rollup, or nil."
  [text]
  (let [m (kv-kb text)]
    (when (m "Pss")
      {:rss-kb (m "Rss") :pss-kb (m "Pss") :swap-kb (+ (m "Swap" 0))})))

(defn cpu-ticks
  "[busy total] jiffies from the first line of /proc/stat."
  [text]
  (when-let [line (re-find #"(?m)^cpu .*" (or text ""))]
    (let [[user nice system idle iowait irq softirq steal] (map parse-long (rest (str/split (str/trim line) #"\s+")))
          idle-all (+ idle (or iowait 0))
          busy (+ user nice system (or irq 0) (or softirq 0) (or steal 0))]
      [busy (+ busy idle-all)])))

(defn meminfo
  [text]
  (let [m (kv-kb text)]
    {:mem-total-kb (m "MemTotal") :mem-avail-kb (m "MemAvailable")
     :swap-used-kb (when (m "SwapTotal") (- (m "SwapTotal") (m "SwapFree" 0)))}))

(def vmstat-keys
  "Counters of /proc/vmstat that show memory pressure without PSI, as the keys
  a sample keeps: swap traffic (pages), major faults, direct reclaim (the
  allocating process does the work, so it stalls), refaults (pages read back
  soon after eviction: thrashing) and the kernel's own OOM kills."
  {"pswpin" :swap-in-pages "pswpout" :swap-out-pages "pgmajfault" :majflt
   "allocstall" :allocstall "pgscan_direct" :scan-direct
   "workingset_refault" :refault "oom_kill" :oom-kill})

(defn vmstat
  "The pressure counters of /proc/vmstat TEXT, cumulative since boot. Counters
  the kernel splits by zone or type (allocstall_normal, workingset_refault_anon)
  are summed under their prefix."
  [text]
  (reduce (fn [m [_ k v]]
            (if-let [kw (or (vmstat-keys k) (some (fn [[p kw]] (when (str/starts-with? k (str p "_")) kw)) vmstat-keys))]
              (update m kw (fnil + 0) (parse-long v))
              m))
          {} (re-seq #"(?m)^(\w+) (\d+)$" (or text ""))))

(defn deltas
  "Counter increases from BEFORE to AFTER, per key both have; nil after a
  reset (a reboot), so a sample never shows a negative rate."
  [before after]
  (when (and (seq before) (seq after))
    (into {} (for [[k v] after :let [b (get before k)] :when (and b (>= v b))] [k (- v b)]))))

(defn zram
  "{:zram-orig-kb :zram-used-kb} from /sys/block/zram0/mm_stat TEXT: what swap
  holds, and the RAM it really costs."
  [text]
  (let [[orig _compr used] (some->> (str/split (str/trim (or text "")) #"\s+") (take 3) (map parse-long))]
    (when (and orig used) {:zram-orig-kb (quot orig 1024) :zram-used-kb (quot used 1024)})))

(defn psi
  "Cumulative stall µs from /proc/pressure/memory TEXT: {:psi-some-us :psi-full-us},
  or nil where the kernel has no PSI."
  [text]
  (let [total (fn [kind] (some-> (re-find (re-pattern (str "(?m)^" kind " .*total=(\\d+)")) (or text "")) second parse-long))]
    (when-let [s (total "some")] {:psi-some-us s :psi-full-us (total "full")})))

(def argv-max
  "Characters of a command line kept: enough to tell which nvim or pytest."
  120)

(def ^:private secret-res
  [;; --token=x, --password x, -p x after a secret-looking flag
   [#"(?i)(--?[\w-]*(?:token|passw(?:or)?d|secret|api[-_]?key|auth\w*|cookie|credential|private[-_]?key)s?[= ])\S+" "$1***"]
   ;; NAME_TOKEN=x in an env-style argument
   [#"(?i)\b([\w]*(?:token|secret|passw(?:or)?d|api[-_]?key)[\w]*=)\S+" "$1***"]
   [#"(?i)(bearer\s+)\S+" "$1***"]
   ;; user:password@ in a URL
   [#"(://)[^/\s:@]+:[^/\s@]+@" "$1***@"]
   ;; well-known token shapes
   [#"\b(?:sk-[\w-]{8,}|gh[pousr]_\w{8,}|github_pat_\w{8,}|xox[abpr]-[\w-]{8,}|AKIA[0-9A-Z]{12,}|tskey-[\w-]{8,})" "***"]
   ;; any long opaque run (base64, hex), not across / or -: a store hash is 32 and stays
   [#"[A-Za-z0-9+_=]{40,}" "***"]])

(defn scrub-argv
  "ARGV as one line of at most argv-max characters, with what looks like a
  secret replaced by ***."
  [argv]
  (let [s (str/join " " (map #(str/replace (str %) #"[\n\r\t]" " ") argv))
        s (reduce (fn [s [re rep]] (str/replace s re rep)) s secret-res)]
    (if (> (count s) argv-max) (str (subs s 0 (dec argv-max)) "…") s)))

(defn- base [s] (-> (str s) (str/replace #".*/" "") (str/replace #"^[0-9a-z]{32}-" "")
                    (str/replace #"^\." "") (str/replace #"-real$" "")
                    (str/replace #"-[0-9][0-9.]*$" "")))

(defn- guix-bin? [s] (boolean (re-find #"(^|/)bin/guix$" (str s))))

(defn- arg-after [argv flag] (second (drop-while #(not= flag %) argv)))

(defn- flag-value [argv prefix] (some #(when (str/starts-with? % prefix) (subs % (count prefix))) argv))

(defn- bb-label
  "The label of a Clojure script on PROG, snabb or bb."
  [prog args]
  (let [config (arg-after args "--config")
        main (arg-after args "-m")
        after-main (when main (rest (drop-while #(not= main %) args)))
        script (first (remove #(str/starts-with? % "-") (remove (set [config main]) args)))]
    (cond
      (= main "varv.main")
      (let [[cmd & more] after-main]
        (str/join " " (remove nil? ["varv" cmd (or (some-> (arg-after more "--id") (str/replace #"^super-" ""))
                                                  (first (remove #(str/starts-with? % "-") more)))])))
      (= main "varv.mcp") "varv mcp"
      (and config (str/includes? config "/varv/") (some #(str/includes? % "nrepl.server") args)) "varv sandbox"
      (and config (str/includes? config "brygga")) (str "brygga " (or (first (remove #(str/starts-with? % "-") (rest (drop-while #(not= config %) args)))) ""))
      main (str prog " " main)
      (and script (not (str/starts-with? script "("))) (str prog " " (base script))
      :else prog)))

(defn label
  "A short, stable name for the process ARGV runs, grouping what is the same
  program: `varv acp W330`, `varv sandbox`, `chrome renderer`, `emacs varv-super`.
  COMM, the kernel's name, stands in when argv is empty (kernel threads)."
  [argv comm]
  (let [argv (vec argv)
        ;; Chrome's children rewrite argv into one space-joined string.
        argv (if (and (= 1 (count argv)) (str/includes? (first argv) " ")) (str/split (first argv) #" ") argv)
        ;; Guix runs some programs through ld.so with --argv0.
        argv (if (and (str/includes? (str (first argv)) "ld-linux") (arg-after argv "--argv0"))
               (into [(arg-after argv "--argv0")] (drop 3 argv))
               argv)
        prog (base (first argv))
        args (rest argv)]
    (cond
      (empty? argv) (str "[" comm "]")
      (#{"snabb" "bb"} prog) (bb-label prog args)
      (re-find #"^(chrome|chromium)" prog)
      ;; Flatpak Chrome's renderers keep the zygote's argv they forked from.
      (str "chrome " (case (flag-value args "--type=") nil "browser" "zygote" "renderer"
                           (str/replace (flag-value args "--type=") #"-process$" "")))
      (= prog "emacs") (str "emacs " (or (flag-value args "--fg-daemon=") (flag-value args "--bg-daemon=")
                                           (when (some #(str/starts-with? % "--daemon") args) "daemon") "frame"))
      ;; guix's commands run as guile on bin/guix; the daemon's offload hook
      ;; passes a lone \ before it.  The subcommand tells a 12 GB `guix home`
      ;; evaluation from an idle `guix offload`.
      (and (= prog "guile") (some guix-bin? args))
      (let [sub (->> args (drop-while (complement guix-bin?)) rest (remove #(str/starts-with? % "-")) first)]
        (str/trim (str "guix " sub)))
      (#{"node" "python3" "python" "guile"} prog)
      (let [script (first (remove #(or (str/starts-with? % "-") (= "\\" %)) args))]
        (cond (and (= prog "guile") (= "shepherd" (base script))) "shepherd"
              (and script (str/includes? script "claude")) "claude-code"
              script (str prog " " (base script))
              :else prog))
      (= prog "claude") "claude-code"
      (= prog "java") (str "java " (or (some-> (arg-after args "-jar") base) (last args)))
      :else prog)))

(defn group
  "The first word of a label: varv, chrome, emacs, brygga."
  [label]
  (first (str/split label #" ")))

(defn keep-procs
  "The rows worth storing: resident at least MIN-KB or busy at least MIN-CPU-MS
  in the interval, largest first, at most N."
  [rows {:keys [min-kb min-cpu-ms n] :or {min-kb 20480 min-cpu-ms 100 n 40}}]
  (->> rows
       (filter #(or (>= (or (:pss-kb %) (:rss-kb %) 0) min-kb) (>= (or (:cpu-ms %) 0) min-cpu-ms)))
       (sort-by #(- (or (:pss-kb %) (:rss-kb %) 0)))
       (take n)
       vec))
