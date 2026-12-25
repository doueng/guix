(ns obs.silicon
  "What this Apple Silicon machine says of itself right now: obs-sampler's
  one-second sample, j313-sched's state, ane-d's resident models, and one
  process from /proc. The parsers are pure. A source that cannot answer gives
  {:error why}, so one missing daemon costs only its own line on screen."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn sampler [] (or (System/getenv "OBS_SAMPLER") "obs-sampler"))
(defn schedctl [] (or (System/getenv "OBS_J313_CTL") "j313-schedctl"))
(defn ane-ctl [] (or (System/getenv "OBS_ANE_CTL") "ane-d"))
(defn proc-root [] (or (System/getenv "OBS_PROC") "/proc"))

(def now-window-ms "obs-sampler --now measures over one second." 1000)

(def timeout-ms 8000)

(defn- first-line [s] (first (remove str/blank? (str/split-lines (str s)))))

(defn- ask
  "PARSE of what ARGV prints, or {:error why}."
  [parse & argv]
  (try
    (let [proc (p/process (vec argv) {:in "" :out :string :err :string})
          {:keys [exit out err]} (deref proc timeout-ms nil)]
      (cond
        (nil? exit) (do (p/destroy-tree proc) {:error (str (first argv) " did not answer")})
        (zero? exit) (parse out)
        :else {:error (or (first-line err) (first-line out) (str (first argv) " exited " exit))}))
    (catch Exception e {:error (or (first-line (ex-message e)) (str (first argv) " did not run"))})))

(defn parse-sample
  "obs-sampler --now's JSON as {:host {...} :procs [{:pid :label :rss-mb :pss-mb :cpu-ms}]}."
  [s]
  (let [m (try (json/parse-string s true) (catch Exception _ nil))]
    (if (and (map? m) (map? (:host m)) (sequential? (:procs m)))
      {:host (:host m) :procs (filterv :pid (:procs m))}
      {:error "obs-sampler --now printed no sample"})))

(defn parse-sched
  "j313-schedctl status as {:state :regime :slice-us :p-spill? :pinned? :p-spills :dispatches {lane n}}."
  [s]
  (let [m (try (edn/read-string {:default (fn [_ v] v)} s) (catch Exception _ nil))]
    (if (and (map? m) (:state m))
      (let [{:keys [state policy stats]} m]
        {:state state :regime (some-> (:regime policy) name) :slice-us (:batch-slice-us policy)
         :p-spill? (:allow-p-spill? policy) :pinned? (:pinned? policy)
         :p-spills (:p-spills stats) :dispatches (:dispatches stats)})
      {:error (or (first-line s) "j313-schedctl said nothing")})))

(defn- num [s] (some-> s parse-double))

(defn parse-ane
  "ane-d status as {:models [{:key :mats :pinned-mib :idle-s :mode}] :pinned-mib :cap-mib
  :governor {:mem-avail-mib :psi-some :psi-full :heatpipe-w :paused?}}. It prints text only."
  [s]
  (let [[_ pinned cap] (re-find #"(\d+) MiB / (\d+) MiB cap" (str s))
        [_ avail some-p full-p heat paused]
        (re-find #"governor: MemAvail=(\d+) MiB PSI\(some=([\d.]+)% full=([\d.]+)%\) heatpipe=([\d.]+)W .*p3_paused=(\d)" (str s))
        models (vec (for [[_ k mode mats idle mib]
                          (re-seq #"slot \d+: key=\"([^\"]*)\" prio=\S+ mode=(\S+) mats=(\d+) .*?idle=(\d+)s pinned=(\d+) MiB" (str s))]
                      {:key k :mode mode :mats (parse-long mats) :idle-s (parse-long idle) :pinned-mib (parse-long mib)}))]
    (if (or pinned avail (str/includes? (str s) "no model resident"))
      (cond-> {:models models :pinned-mib (or (some-> pinned parse-long) 0)}
        cap (assoc :cap-mib (parse-long cap))
        avail (assoc :governor {:mem-avail-mib (parse-long avail) :psi-some (num some-p) :psi-full (num full-p)
                                :heatpipe-w (num heat) :paused? (not= "0" paused)}))
      {:error (or (first-line s) "ane-d said nothing")})))

(defn sample [] (ask parse-sample (sampler) "--now"))
(defn sched [] (ask parse-sched (schedctl) "status"))
(defn ane [] (ask parse-ane (ane-ctl) "status"))

(defn- read-file [f] (try (slurp f) (catch Exception _ nil)))

(defn parse-status
  "The /proc/<pid>/status fields the drill-down shows."
  [s]
  (let [m (into {} (for [l (str/split-lines (str s)) :let [[k v] (str/split l #":\s*" 2)] :when v] [k (str/trim v)]))
        kb #(some->> (m %) (re-find #"^\d+") parse-long)]
    {:state (m "State") :ppid (kb "PPid") :threads (kb "Threads")
     :rss-kb (kb "VmRSS") :peak-rss-kb (kb "VmHWM") :swap-kb (kb "VmSwap")}))

(defn parse-start
  "The start time in /proc/<pid>/stat. The comm before it may hold spaces and
  parentheses, so fields count from the last one."
  [s]
  (when-let [i (str/last-index-of (str s) ")")]
    (some-> (nth (str/split (str/trim (subs s (inc i))) #"\s+") 19 nil) parse-long)))

(defn start-of
  "PID's start time, which with the pid names one process for good, or nil when it is gone."
  [pid]
  (parse-start (read-file (str (proc-root) "/" pid "/stat"))))

(defn proc-detail
  "What /proc tells of PID, or nil when it is gone."
  [pid]
  (let [f #(read-file (str (proc-root) "/" pid "/" %))]
    (when-let [status (f "status")]
      (assoc (parse-status status)
             :cmdline (str/trim (str/replace (str (f "cmdline")) "\u0000" " "))
             :cgroup (some-> (f "cgroup") first-line (str/split #":" 3) last)
             :oom-score (some-> (f "oom_score") str/trim parse-long)))))

(defn terminate!
  "SIGTERM to PID if it is still the process that started at START; what happened, in words."
  [{:keys [pid label start]}]
  (if (or (nil? start) (not= start (start-of pid)))
    (str label " (" pid ") is already gone")
    (let [{:keys [exit err]} (p/sh ["sh" "-c" "kill -TERM \"$1\"" "sh" (str pid)])]
      (if (zero? exit)
        (str "sent SIGTERM to " label " (" pid ")")
        (str "could not stop " label " (" pid "): " (last (str/split (str/trim (str err)) #": ")))))))
