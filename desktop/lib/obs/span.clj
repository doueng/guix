;; Spans for our own code paths, one JSON line each in the spans file, with
;; OpenTelemetry's field names so an export later is a mapping. Writers only
;; append; desktop/lib/obs/trace.clj reads them back.
(ns obs.span
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn]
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
  "Append one span: NAME, START-MS, MS (nil when unknown, as for an incomplete
  run), and optional :status (ok or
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
  steps. A begin over one never ended records that one as incomplete, with no
  duration: when it really stopped is unknown."
  [name]
  (let [f (open-file name)]
    (when (fs/exists? f)
      (let [start (parse-long (str/trim (slurp f)))]
        (record! name start nil {:status "incomplete"})))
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

;; A run that holds its process from start to end, such as make switch, marks
;; itself open with its pid, so a run that dies without recording its span (a
;; kill, a lost terminal) is found later and recorded as incomplete.

(defn- run-file [name pid] (str (open-file name) "." pid ".edn"))

(defn- alive? [pid]
  (boolean (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) .isAlive)))

(defn- read-run [f] (try (clojure.edn/read-string (slurp (str f))) (catch Exception _ nil)))

(defn sweep!
  "Record each open run whose process has died as an incomplete span: no
  duration, the last step it started in :attrs. Returns how many."
  []
  (let [dir (str (state-dir) "/open")]
    (count (for [f (when (fs/exists? dir) (fs/glob dir "*.edn"))
                 :let [{:keys [name start pid trace id step] :as r} (read-run f)]
                 :when (or (nil? r) (not (alive? pid)))]
             (do (fs/delete-if-exists f)
                 (when r
                   (record! name start nil {:status "incomplete" :trace trace :id id
                                            :attrs (cond-> {:pid pid} step (assoc :last-step step))})))))))

(defn open!
  "Mark run NAME of this process open, with its TRACE and ID; sweep! first."
  [name {:keys [trace id start]}]
  (try
    (sweep!)
    (let [pid (.pid (java.lang.ProcessHandle/current))
          f (run-file name pid)]
      (fs/create-dirs (fs/parent f))
      (spit f (pr-str {:name name :start (or start (System/currentTimeMillis)) :pid pid :trace trace :id id})))
    (catch Exception _ nil)))

(defn step!
  "Note that run NAME of this process started STEP."
  [name step]
  (try
    (let [f (run-file name (.pid (java.lang.ProcessHandle/current)))]
      (when-let [r (and (fs/exists? f) (read-run f))]
        (spit f (pr-str (assoc r :step step)))))
    (catch Exception _ nil)))

(defn close!
  "Record run NAME of this process with STATUS and ATTRS, and drop its mark."
  [name status attrs]
  (let [f (run-file name (.pid (java.lang.ProcessHandle/current)))
        {:keys [start trace id]} (when (fs/exists? f) (read-run f))]
    (fs/delete-if-exists f)
    (when start
      (record! name start (- (System/currentTimeMillis) start) {:status status :trace trace :id id :attrs attrs}))))
