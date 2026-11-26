;; Spans for our own code paths, one JSON line each in the spans file, with
;; OpenTelemetry's field names so an export later is a mapping. Writers only
;; append; desktop/lib/obs/trace.clj reads them back.
(ns obs.span
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:dynamic *dir* "Overrides the state directory, for tests." nil)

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

(defn record!
  "Append one finished span: NAME, START-MS, MS, and optional :status (ok or
  error), :trace, :id, :parent and :attrs. Never throws: a span is not worth
  failing the work it measures."
  [name start-ms ms & [{:keys [status trace id parent attrs]}]]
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

(defmacro with-span
  "Run BODY as span NAME with ATTRS; an exception marks it an error and rethrows."
  [name attrs & body]
  `(let [start# (System/currentTimeMillis) t0# (System/nanoTime)]
     (try (let [r# (do ~@body)]
            (record! ~name start# (quot (- (System/nanoTime) t0#) 1000000) {:attrs ~attrs})
            r#)
          (catch Throwable e#
            (record! ~name start# (quot (- (System/nanoTime) t0#) 1000000)
                     {:status "error" :attrs (assoc ~attrs :error (ex-message e#))})
            (throw e#)))))

(defn- open-file [name] (str (state-dir) "/open/" (str/replace name #"[^A-Za-z0-9._-]" "_")))

(defn begin!
  "Mark span NAME open, for callers such as Make that cannot hold a value between
  steps. A begin over one never ended records that one as unfinished."
  [name]
  (let [f (open-file name)]
    (when (fs/exists? f)
      (let [start (parse-long (str/trim (slurp f)))]
        (record! name start (- (System/currentTimeMillis) start) {:status "unfinished"})))
    (fs/create-dirs (fs/parent f))
    (spit f (str (System/currentTimeMillis)))))

(defn end!
  "Close span NAME opened by begin!, with STATUS and ATTRS."
  [name status attrs]
  (let [f (open-file name)]
    (when (fs/exists? f)
      (let [start (parse-long (str/trim (slurp f)))]
        (fs/delete f)
        (record! name start (- (System/currentTimeMillis) start) {:status status :attrs attrs})))))
