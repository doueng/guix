(ns obs.span
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn]
            [clojure.string :as str]))

(def ^:dynamic *dir* nil)

(defn state-dir []
  (or *dir* (System/getenv "OBS_DIR")
      (str (or (System/getenv "XDG_STATE_HOME") (str (System/getProperty "user.home") "/.local/state")) "/obs")))

(defn spans-file [] (str (state-dir) "/spans.jsonl"))

(def rotate-bytes (* 5 1024 1024))

(defn- hex [n] (apply str (repeatedly n #(Integer/toHexString (rand-int 16)))))

(defn new-id [] (hex 16))

(defn- rotate! [f]
  (when (and (fs/exists? f) (> (fs/size f) rotate-bytes))
    (fs/move f (str f ".1") {:replace-existing true})))

(defn record! [name start-ms ms & [{:keys [status trace id parent attrs]}]]
  (try
    (let [f (spans-file)]
      (fs/create-dirs (fs/parent f))
      (rotate! f)
      (spit f (str (json/generate-string
                    (cond-> {"traceId" (or trace (new-id)) "spanId" (or id (new-id)) "name" name
                             "start" (str (java.time.Instant/ofEpochMilli start-ms)) "ms" ms
                             "status" (or status "ok")}
                      parent (assoc "parentSpanId" parent)
                      (seq attrs) (assoc "attributes" attrs)))
                   "\n")
            :append true))
    (catch Exception _ nil)))

(defmacro with-span [name attrs & body]
  `(let [start# (System/currentTimeMillis) t0# (System/nanoTime)]
     (try (let [r# (do ~@body)]
            (record! ~name start# (quot (- (System/nanoTime) t0#) 1000000) {:attrs ~attrs})
            r#)
          (catch Throwable e#
            (record! ~name start# (quot (- (System/nanoTime) t0#) 1000000)
                     {:status "error" :attrs (assoc ~attrs :error (ex-message e#))})
            (throw e#)))))

(defn- open-file [name] (str (state-dir) "/open/" (str/replace name #"[^A-Za-z0-9._-]" "_")))

(defn begin! [name]
  (let [f (open-file name)]
    (when (fs/exists? f)
      (let [start (parse-long (str/trim (slurp f)))]
        (record! name start nil {:status "incomplete"})))
    (fs/create-dirs (fs/parent f))
    (spit f (str (System/currentTimeMillis)))))

(defn end! [name status attrs]
  (let [f (open-file name)]
    (when (fs/exists? f)
      (let [start (parse-long (str/trim (slurp f)))]
        (fs/delete f)
        (record! name start (- (System/currentTimeMillis) start) {:status status :attrs attrs})))))

(defn- run-file [name pid] (str (open-file name) "." pid ".edn"))

(defn- alive? [pid]
  (boolean (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) .isAlive)))

(defn- read-run [f] (try (clojure.edn/read-string (slurp (str f))) (catch Exception _ nil)))

(defn sweep! []
  (let [dir (str (state-dir) "/open")]
    (count (for [f (when (fs/exists? dir) (fs/glob dir "*.edn"))
                 :let [{:keys [name start pid trace id step] :as r} (read-run f)]
                 :when (or (nil? r) (not (alive? pid)))]
             (do (fs/delete-if-exists f)
                 (when r
                   (record! name start nil {:status "incomplete" :trace trace :id id
                                            :attrs (cond-> {:pid pid} step (assoc :last-step step))})))))))

(defn open! [name {:keys [trace id start]}]
  (try
    (sweep!)
    (let [pid (.pid (java.lang.ProcessHandle/current))
          f (run-file name pid)]
      (fs/create-dirs (fs/parent f))
      (spit f (pr-str {:name name :start (or start (System/currentTimeMillis)) :pid pid :trace trace :id id})))
    (catch Exception _ nil)))

(defn step! [name step]
  (try
    (let [f (run-file name (.pid (java.lang.ProcessHandle/current)))]
      (when-let [r (and (fs/exists? f) (read-run f))]
        (spit f (pr-str (assoc r :step step)))))
    (catch Exception _ nil)))

(defn close! [name status attrs]
  (let [f (run-file name (.pid (java.lang.ProcessHandle/current)))
        {:keys [start trace id]} (when (fs/exists? f) (read-run f))]
    (fs/delete-if-exists f)
    (when start
      (record! name start (- (System/currentTimeMillis) start) {:status status :trace trace :id id :attrs attrs}))))
