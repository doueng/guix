(ns skal.frecency
  "Directory frecency database for skal's `z` and `zi` builtins (replaces zoxide).
  Backed by the Z3-verified Malm core `skal.native/frecency-*` when running in
  the compiled skal binary, with an identical pure-Clojure fallback for tests."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [skal.state :as st]))

(def ^:private scale-unit 1024)
(def ^:private max-score 1000000000)
(def ^:private default-max-total (* 10000 scale-unit))

(def ^:private native-bump (delay (resolve 'skal.native/frecency-bump)))
(def ^:private native-score (delay (resolve 'skal.native/frecency-score)))
(def ^:private native-aging-scale (delay (resolve 'skal.native/frecency-aging-scale)))
(def ^:private native-apply-aging (delay (resolve 'skal.native/frecency-apply-aging)))

(defn bump-score [score-milli add-milli]
  (let [s (min max-score (max 0 (long score-milli)))
        a (min max-score (max 0 (long add-milli)))]
    (if-let [f @native-bump]
      (f s a)
      (min max-score (+ s a)))))

(defn frecency-score [score-milli age-secs]
  (let [s (min max-score (max 0 (long score-milli)))
        age (max 0 (long age-secs))]
    (if-let [f @native-score]
      (f s age)
      (let [w (cond (< age 3600) 16
                    (< age 86400) 8
                    (< age 604800) 2
                    :else 1)]
        (quot (* s w) 4)))))

(defn aging-scale [total-milli max-total-milli]
  (let [t (max 0 (long total-milli))
        m (max 1 (long max-total-milli))]
    (if-let [f @native-aging-scale]
      (f t m)
      (if (<= t m)
        scale-unit
        (max 1 (min scale-unit (quot (* 922 m) t)))))))

(defn apply-aging [score-milli scale-milli]
  (let [s (min max-score (max 0 (long score-milli)))
        k (min scale-unit (max 0 (long scale-milli)))]
    (if-let [f @native-apply-aging]
      (f s k)
      (bit-shift-right (* s k) 10))))

(defn db-file []
  (or (not-empty (get @st/env "SKAL_FRECENCY_DB"))
      (str (st/xdg-dir "XDG_DATA_HOME" ".local/share" true) "/frecency.edn")))

(defn read-db
  ([] (read-db (db-file)))
  ([path]
   (try
     (if (fs/regular-file? path)
       (let [v (edn/read-string (slurp path))]
         (if (map? v) v {}))
       {})
     (catch Exception _ {}))))

(defn write-db!
  ([db] (write-db! (db-file) db))
  ([path db]
   (try
     (fs/create-dirs (fs/parent path))
     (let [tmp (str path ".tmp." (System/nanoTime))]
       (spit tmp (pr-str db))
       (fs/move tmp path {:replace-existing true :atomic-move true}))
     (catch Exception _ nil))))

(defn record
  "Pure transition: record a visit to DIR at epoch seconds NOW, applying aging
  when total score exceeds MAX-TOTAL."
  ([db dir now] (record db dir now default-max-total))
  ([db dir now max-total]
   (let [prev (get db dir {:score 0 :ts now})
         updated (assoc db dir {:score (bump-score (:score prev 0) scale-unit) :ts now})
         total (reduce + 0 (map (comp :score val) updated))
         k (aging-scale total max-total)]
     (if (< k scale-unit)
       (into {} (keep (fn [[p {:keys [score ts]}]]
                        (let [s' (apply-aging score k)]
                          (when (>= s' scale-unit) [p {:score s' :ts ts}]))))
             updated)
       updated))))

(defn add!
  ([dir] (add! (db-file) dir (quot (System/currentTimeMillis) 1000)))
  ([path dir now]
   (let [db (record (read-db path) dir now)]
     (write-db! path db)
     db)))

(defn- matches-keywords?
  "Zoxide-style ordered case-insensitive keyword matching across path segments,
  with the final keyword anchored to the last path component when possible."
  [path words]
  (if (empty? words)
    true
    (let [low (str/lower-case path)
          ws (mapv str/lower-case words)
          last-w (peek ws)
          base (str/lower-case (str (fs/file-name path)))]
      (and (str/includes? base last-w)
           (loop [idx 0 [w & more] ws]
             (if-not w
               true
               (let [found (.indexOf ^String low ^String w (int idx))]
                 (when (>= found 0)
                   (recur (+ found (count w)) more)))))))))

(defn rank
  "Return matching directory paths from DB at epoch seconds NOW, excluding
  EXCLUDE-DIR, sorted by frecency descending."
  ([db now exclude-dir args] (rank db now exclude-dir args true))
  ([db now exclude-dir args check-exists?]
   (->> db
        (keep (fn [[dir {:keys [score ts]}]]
                (when (and (not= dir exclude-dir)
                           (matches-keywords? dir args)
                           (or (not check-exists?) (fs/directory? dir)))
                  {:dir dir
                   :rank (frecency-score score (max 0 (- now (long (or ts now)))))})))
        (sort-by (juxt (comp - :rank) :dir))
        (mapv :dir))))

(defn query-all
  ([exclude-dir args] (query-all (db-file) exclude-dir args (quot (System/currentTimeMillis) 1000)))
  ([path exclude-dir args now]
   (rank (read-db path) now exclude-dir args true)))

(defn query
  ([exclude-dir args] (first (query-all exclude-dir args)))
  ([path exclude-dir args now] (first (query-all path exclude-dir args now))))
