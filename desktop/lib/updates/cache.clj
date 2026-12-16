(ns updates.cache
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [updates.pins :as pins]))

(def schema-version 2)

(def default-max-age-hours
  (or (some-> (System/getenv "UPDATES_MAX_AGE_HOURS") parse-double) 24.0))

(defn default-cache-file []
  (let [home (System/getProperty "user.home")]
    (str (or (System/getenv "XDG_CACHE_HOME") (str home "/.cache"))
         "/updates/latest.edn")))

(defn empty-cache []
  {:schema schema-version :refreshed {} :latest {}})

(defn read-cache
  ([file] (read-cache file nil))
  ([file warn!]
   (if (fs/exists? file)
     (try
       (let [v (edn/read-string (slurp file))]
         (if (and (map? v) (= schema-version (:schema v)) (map? (:latest v)))
           (merge (empty-cache) v)
           (empty-cache)))
       (catch Exception e
         (when warn! (warn! "corrupt cache " file " (" (ex-message e) "); ignoring"))
         (empty-cache)))
     (empty-cache))))

(defn write-cache! [file cache]
  (pins/write-atomic! file (pr-str (assoc cache :schema schema-version))))

(defn hours-between [from to]
  (/ (.toMinutes (java.time.Duration/between (java.time.Instant/parse from) to)) 60.0))

(defn age [from now]
  (let [m (max 0 (.toMinutes (java.time.Duration/between (java.time.Instant/parse from) now)))
        [d h mm] [(quot m 1440) (quot (mod m 1440) 60) (mod m 60)]]
    (cond (pos? d) (str d "d " h "h")
          (pos? h) (str h "h " mm "m")
          (pos? mm) (str mm "m")
          :else "<1m")))

(defn item-cached-at [cache source name]
  (or (get-in cache [:latest [source name] :refreshed-at])
      (get-in cache [:refreshed source])))

(defn stale-reason
  "Return a short reason string if item needs refresh, else nil."
  ([cache item now] (stale-reason cache item now default-max-age-hours))
  ([cache {:keys [source name current error]} now max-age-hours]
   (when-not error
     (let [entry (get-in cache [:latest [source name]])
           at (item-cached-at cache source name)]
       (cond
         (nil? entry) "new item"
         (nil? at) "never refreshed"
         (:error entry) "failed last time"
         (not (contains? entry :current)) "older cache format"
         (not= current (:current entry)) "pin changed"
         (> (hours-between at now) max-age-hours) (str "cached " (age at now) " ago"))))))

(defn partition-stale
  "Split items into {:stale [...] :fresh [...] :reasons {source #{reason ...}}}."
  ([cache items now] (partition-stale cache items now default-max-age-hours))
  ([cache items now max-age-hours]
   (reduce (fn [acc item]
             (if-let [why (stale-reason cache item now max-age-hours)]
               (-> acc
                   (update :stale conj item)
                   (update-in [:reasons (:source item)] (fnil conj #{}) why))
               (update acc :fresh conj item)))
           {:stale [] :fresh [] :reasons {}}
           items)))

(defn merge-results
  "Merge freshly checked items into cache, pruning entries for sources in
  prune-sources (map of source -> set of active item names) and dropping any
  sources not in valid-sources when provided."
  [cache refreshed-items now & [{:keys [prune-sources valid-sources]}]]
  (let [entries (into {}
                      (for [{:keys [source name] :as item} refreshed-items]
                        [[source name]
                         (-> (select-keys item [:latest :changelog :compare :error :current
                                                :latest-commit :latest-build :download-url
                                                :verify-algo :verify-digest :impact :prunable])
                             (assoc :refreshed-at now))]))
        sources (distinct (map :source refreshed-items))
        pruned-latest (into {}
                            (remove (fn [[[src item-name] _]]
                                      (or (and (seq valid-sources)
                                               (not (contains? valid-sources src)))
                                          (and (contains? prune-sources src)
                                               (not (contains? (get prune-sources src) item-name)))))
                                    (:latest cache)))
        pruned-refreshed (if (seq valid-sources)
                           (select-keys (:refreshed cache) valid-sources)
                           (:refreshed cache))]
    (-> cache
        (assoc :schema schema-version)
        (assoc :refreshed (merge pruned-refreshed (zipmap sources (repeat now))))
        (assoc :latest (merge pruned-latest entries)))))

(defn record-applied
  "Update cache entries for items that were just applied so subsequent status
  doesn't re-fetch everything."
  [cache applied-items now]
  (reduce (fn [c {:keys [source name latest]}]
            (if latest
              (update-in c [:latest [source name]]
                         (fn [e]
                           (-> (or e {})
                               (assoc :current latest :latest latest :refreshed-at now)
                               (dissoc :error))))
              c))
          cache
          applied-items))
