(ns obs.incidents
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [obs.store :as store]))

(def kills-log "/var/log/earlyoom-kills.log")

(defn parse-kill [line]
  (when-let [[_ ts pid uid nm] (re-find #"^(\S+) pid=(\d+) uid=(\d+) name=(\S*)" line)]
    (try {:at (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse ts (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssZ"))))
          :pid (parse-long pid) :uid (parse-long uid) :name nm}
         (catch Exception _ nil))))

(def ^:private window-ms (* 2 3600000))

(defn enrich [db {:keys [at pid] :as kill}]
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

(defn kills [log since-ms db]
  (->> (when (fs/exists? log) (str/split-lines (slurp log)))
       (keep parse-kill)
       (filter #(>= (:at %) since-ms))
       (mapv #(cond->> % db (enrich db)))))

(defn- day [ms] (str (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))))

(defn kills-summary [ks]
  (vec (for [[d xs] (sort-by key (group-by (comp day :at) ks))]
         {:day d :kills (count xs) :minutes (count (distinct (map #(quot (:at %) 60000) xs)))
          :by-label (->> xs (map #(or (:label %) (str "name=" (:name %)))) frequencies (sort-by (comp - val)) (into []))})))

(def ^:private exit-re
  #"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) Service (\S+) (?:\(PID \d+\) (terminated with signal \d+|exited with \S+?)\.?$|(has been disabled)\.)")

(def signal-names {"6" "SIGABRT" "9" "SIGKILL" "11" "SIGSEGV" "15" "SIGTERM" "1" "SIGHUP" "2" "SIGINT"})

(defn parse-exit [line]
  (when-let [[_ ts svc how disabled] (re-find exit-re line)]
    {:at-local ts :service svc
     :how (cond disabled "disabled (respawning too fast)"
                (str/starts-with? how "terminated") (let [n (re-find #"\d+$" how)] (signal-names n (str "signal " n)))
                :else (str/replace how #"exited with " "exit "))}))

(defn start-failures [lines since]
  (->> lines
       (keep #(when-let [[_ ts svc] (re-find #"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) Service (\S+) could not be started\." %)]
                (when (>= (compare ts since) 0) [svc (subs ts 0 10)])))
       frequencies
       (map (fn [[[svc d] n]] {:service svc :day d :failures n}))
       (sort-by (juxt :day :service))
       vec))

(defn recovered
  "The services whose last failure is history: they had started again by BEFORE,
  the Home Shepherd restarted, or someone has since disabled or removed them."
  [lines before]
  (let [stop? #{"SIGTERM" "exit 0" "exit 143"}
        by? #(<= (compare % before) 0)
        {:keys [failed started home handled]}
        (reduce (fn [acc line]
                  (let [ts (re-find #"^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d" line)
                        e (parse-exit line)
                        fail (re-find #"^\S+ \S+ Service (\S+) (?:could not be started|failed to start)\." line)
                        start (re-find #"^\S+ \S+ Service (\S+) has been started\." line)
                        [_ disabled removed] (re-find #"^\S+ \S+ (?:Disabled service (\S+)\.$|Removing service '([^']+)')" line)
                        by-hand (or disabled removed)]
                    (cond
                      (nil? ts) acc
                      (and e (not (stop? (:how e)))) (-> (assoc-in acc [:failed (:service e)] ts) (update :handled disj (:service e)))
                      fail (-> (assoc-in acc [:failed (second fail)] ts) (update :handled disj (second fail)))
                      by-hand (cond-> acc (get-in acc [:failed by-hand]) (update :handled conj by-hand))
                      (and start (by? ts)) (assoc-in acc [:started (second start)] ts)
                      (and (by? ts) (str/includes? line "Configuration successfully loaded from '/gnu/store/")) (assoc acc :home ts)
                      :else acc)))
                {:handled #{}} lines)]
    (set (for [[svc at] failed
               :when (or (handled svc) (some #(and % (pos? (compare % at))) [(get started svc) home]))]
           svc))))

(defn crashes [lines since]
  (let [xs (filter #(and % (>= (compare (:at-local %) since) 0)) (map parse-exit lines))]
    (->> (group-by (juxt :service #(subs (:at-local %) 0 10)) xs)
         (map (fn [[[svc d] es]]
                (let [stop? #(#{"SIGTERM" "exit 0" "exit 143"} (:how %))
                      stops (count (filter stop? es))]
                  {:service svc :day d :stops stops :last (last (sort (map :at-local (remove stop? es))))
                   :crashes (- (count es) stops (count (filter #(str/starts-with? (:how %) "disabled") es)))
                   :disabled (count (filter #(str/starts-with? (:how %) "disabled") es))
                   :how (into {} (frequencies (map :how (remove stop? es))))})))
         (remove #(and (zero? (:crashes %)) (zero? (:disabled %))))
         (sort-by (juxt :day #(- (:crashes %))))
         vec)))
