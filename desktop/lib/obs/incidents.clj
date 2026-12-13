;; Incidents: earlyoom's kills and the Home Shepherd's service exits, read from
;; their logs and joined with the store, so obs can say what was killed (its
;; label and memory) and which services crash, by day (T322).
(ns obs.incidents
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [obs.store :as store]))

(def kills-log "/var/log/earlyoom-kills.log")

(defn parse-kill
  "{:at ms :pid :uid :name} of a line of earlyoom-kills.log, or nil."
  [line]
  (when-let [[_ ts pid uid nm] (re-find #"^(\S+) pid=(\d+) uid=(\d+) name=(\S*)" line)]
    (try {:at (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse ts (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssZ"))))
          :pid (parse-long pid) :uid (parse-long uid) :name nm}
         (catch Exception _ nil))))

(def ^:private window-ms
  "How far before a kill to look for the process's last sample: two hours, since
  rows older than two days fold into hourly rows."
  (* 2 3600000))

(defn enrich
  "KILL with what the store knew of it: the label and memory of its pid's last
  sample before the kill (an hourly row's label sum once folded), and the
  host's available memory and swap in the minute before."
  [db {:keys [at pid] :as kill}]
  (let [p (first (store/q db "select label, pss_kb, rss_kb, swap_kb, at from proc where pid = ? and at <= ? and at > ? order by at desc limit 1"
                          pid at (- at window-ms)))
        h (first (store/q db "select mem_avail_kb, swap_used_kb from host where at <= ? and at > ? order by at desc limit 1"
                          at (- at 180000)))
        c (first (store/q db "select argv from cmd where pid = ? and at <= ? and at > ? order by at desc limit 1"
                          pid at (- at (* 14 86400000))))]
    (cond-> kill
      p (assoc :label (:label p) :pss-mb (some-> (or (:pss-kb p) (:rss-kb p)) (quot 1024))
               :swap-mb (some-> (:swap-kb p) (quot 1024)))
      c (assoc :cmd (:argv c))
      h (assoc :host-avail-mb (some-> (:mem-avail-kb h) (quot 1024)) :host-swap-mb (some-> (:swap-used-kb h) (quot 1024))))))

(defn kills
  "Kills at or after SINCE-MS from LOG, newest last, enriched from DB when given."
  [log since-ms db]
  (->> (when (fs/exists? log) (str/split-lines (slurp log)))
       (keep parse-kill)
       (filter #(>= (:at %) since-ms))
       (mapv #(cond->> % db (enrich db)))))

(defn- day [ms] (str (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))))

(defn kills-summary
  "KILLS by day: how many, in how many distinct minutes (storms), and by label
  (the process name when the store had no sample of it)."
  [ks]
  (vec (for [[d xs] (sort-by key (group-by (comp day :at) ks))]
         {:day d :kills (count xs) :minutes (count (distinct (map #(quot (:at %) 60000) xs)))
          :by-label (->> xs (map #(or (:label %) (str "name=" (:name %)))) frequencies (sort-by (comp - val)) (into []))})))

(def ^:private exit-re
  #"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) Service (\S+) (?:\(PID \d+\) (terminated with signal \d+|exited with \S+?)\.?$|(has been disabled)\.)")

(def signal-names {"6" "SIGABRT" "9" "SIGKILL" "11" "SIGSEGV" "15" "SIGTERM" "1" "SIGHUP" "2" "SIGINT"})

(defn parse-exit
  "{:at-local :service :how} of a Shepherd log line saying a service ended or
  was disabled for respawning too fast, else nil."
  [line]
  (when-let [[_ ts svc how disabled] (re-find exit-re line)]
    {:at-local ts :service svc
     :how (cond disabled "disabled (respawning too fast)"
                (str/starts-with? how "terminated") (let [n (re-find #"\d+$" how)] (signal-names n (str "signal " n)))
                :else (str/replace how #"exited with " "exit "))}))

(defn start-failures
  "Services in Shepherd log LINES that could not be started, per service and day
  at or after local date-time SINCE: {:service :day :failures}. A one-shot that
  fails stays stopped without an exit, so crashes never sees it (T464)."
  [lines since]
  (->> lines
       (keep #(when-let [[_ ts svc] (re-find #"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) Service (\S+) could not be started\." %)]
                (when (>= (compare ts since) 0) [svc (subs ts 0 10)])))
       frequencies
       (map (fn [[[svc d] n]] {:service svc :day d :failures n}))
       (sort-by (juxt :day :service))
       vec))

(defn recovered
  "Services in Shepherd log LINES that recovered by local date-time BEFORE
  (yyyy-MM-dd HH:mm:ss): after their last failure (an abnormal exit, a disable
  or a start that failed), the service started again, or the Home Shepherd did
  (a login or home-shepherd-restart; a config outside the store is a test's),
  at or before BEFORE. A crash loop or a one-shot failing at every login fails
  again after each start, so it never counts; one Home no longer has, such as a
  service moved to the system Shepherd, does once the Home restarted (T475)."
  [lines before]
  (let [stop? #{"SIGTERM" "exit 0" "exit 143"}
        by? #(<= (compare % before) 0)
        {:keys [failed started home]}
        (reduce (fn [acc line]
                  (let [ts (re-find #"^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d" line)
                        e (parse-exit line)
                        fail (re-find #"^\S+ \S+ Service (\S+) (?:could not be started|failed to start)\." line)
                        start (re-find #"^\S+ \S+ Service (\S+) has been started\." line)]
                    (cond
                      (nil? ts) acc
                      (and e (not (stop? (:how e)))) (assoc-in acc [:failed (:service e)] ts)
                      fail (assoc-in acc [:failed (second fail)] ts)
                      (and start (by? ts)) (assoc-in acc [:started (second start)] ts)
                      (and (by? ts) (str/includes? line "Configuration successfully loaded from '/gnu/store/")) (assoc acc :home ts)
                      :else acc)))
                {} lines)]
    (set (for [[svc at] failed
               :when (some #(and % (pos? (compare % at))) [(get started svc) home])]
           svc))))

(defn crashes
  "Service exits and disables in Shepherd LOG at or after local date-time
  SINCE (yyyy-MM-dd HH:mm:ss), per service and day. SIGTERM, the normal stop,
  counts apart as :stops, as do exit 0 and exit 143 (128 + SIGTERM)."
  [lines since]
  (let [xs (filter #(and % (>= (compare (:at-local %) since) 0)) (map parse-exit lines))]
    (->> (group-by (juxt :service #(subs (:at-local %) 0 10)) xs)
         (map (fn [[[svc d] es]]
                (let [stop? #(#{"SIGTERM" "exit 0" "exit 143"} (:how %))
                      stops (count (filter stop? es))]
                  {:service svc :day d :stops stops
                   :crashes (- (count es) stops (count (filter #(str/starts-with? (:how %) "disabled") es)))
                   :disabled (count (filter #(str/starts-with? (:how %) "disabled") es))
                   :how (into {} (frequencies (map :how (remove stop? es))))})))
         (remove #(and (zero? (:crashes %)) (zero? (:disabled %))))
         (sort-by (juxt :day #(- (:crashes %))))
         vec)))
