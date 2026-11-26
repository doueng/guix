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

(defn- base [s] (-> (str s) (str/replace #".*/" "") (str/replace #"^\." "") (str/replace #"-real$" "")
                    (str/replace #"-[0-9][0-9.]*$" "")))

(defn- arg-after [argv flag] (second (drop-while #(not= flag %) argv)))

(defn- flag-value [argv prefix] (some #(when (str/starts-with? % prefix) (subs % (count prefix))) argv))

(defn- bb-label [args]
  (let [config (arg-after args "--config")
        main (arg-after args "-m")
        after-main (when main (rest (drop-while #(not= main %) args)))
        script (first (remove #(str/starts-with? % "-") (remove (set [config main]) args)))]
    (cond
      (= main "bbh.main")
      (let [[cmd & more] after-main]
        (str/join " " (remove nil? ["bbh" cmd (or (some-> (arg-after more "--id") (str/replace #"^super-" ""))
                                                  (first (remove #(str/starts-with? % "-") more)))])))
      (= main "bbh.mcp") "bbh mcp"
      (and config (str/includes? config "/bbh/") (some #(str/includes? % "nrepl.server") args)) "bbh sandbox"
      (and config (str/includes? config "ghostty-rex")) (str "ghostty-rex " (or (first (remove #(str/starts-with? % "-") (rest (drop-while #(not= config %) args)))) ""))
      main (str "bb " main)
      (and script (not (str/starts-with? script "("))) (str "bb " (base script))
      :else "bb")))

(defn label
  "A short, stable name for the process ARGV runs, grouping what is the same
  program: `bbh acp W330`, `bbh sandbox`, `chrome renderer`, `emacs bbh-super`.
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
      (= prog "bb") (bb-label args)
      (re-find #"^(chrome|chromium)" prog)
      ;; Flatpak Chrome's renderers keep the zygote's argv they forked from.
      (str "chrome " (case (flag-value args "--type=") nil "browser" "zygote" "renderer"
                           (str/replace (flag-value args "--type=") #"-process$" "")))
      (= prog "emacs") (str "emacs " (or (flag-value args "--fg-daemon=") (flag-value args "--bg-daemon=")
                                           (when (some #(str/starts-with? % "--daemon") args) "daemon") "frame"))
      (#{"node" "python3" "python" "guile"} prog)
      (let [script (first (remove #(str/starts-with? % "-") args))]
        (cond (and (= prog "guile") (some #(str/includes? % "shepherd") argv)) "shepherd"
              (and script (str/includes? script "claude")) "claude-code"
              script (str prog " " (base script))
              :else prog))
      (= prog "claude") "claude-code"
      (= prog "java") (str "java " (or (some-> (arg-after args "-jar") base) (last args)))
      :else prog)))

(defn group
  "The first word of a label: bbh, chrome, emacs, ghostty-rex."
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
