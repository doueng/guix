(ns skal.ipc
  (:require [clojure.string :as str]))

(defonce ^:private flat-memfd
  (delay (when (find-ns 'snabb.flat) (resolve 'snabb.flat/memfd))))

(defonce ^:private flat-read-fd
  (delay (when (find-ns 'snabb.flat) (resolve 'snabb.flat/read-fd))))

(defonce ^:private flat-write-fd
  (delay (when (find-ns 'snabb.flat) (resolve 'snabb.flat/write-fd))))

(defn flat-available?
  []
  (boolean @flat-memfd))

(defn flat-capable-cmd?
  [argv env]
  (or (= "1" (get env "SKAL_FLAT_IPC"))
      (when-let [cmd (first argv)]
        (let [base (last (str/split (str cmd) #"/"))]
          (boolean (#{"snabb" "skal" "bb"} base))))))

(defn- sanitize-flat
  [v]
  (cond
    (instance? java.time.Instant v) (str v)
    (map? v) (into {} (map (fn [[k val]] [k (sanitize-flat val)])) v)
    (vector? v) (mapv sanitize-flat v)
    (set? v) (into #{} (map sanitize-flat) v)
    (seq? v) (mapv sanitize-flat (take 100000 v))
    :else v))

(defn encode-memfd
  "Encodes value v into an anonymous Linux memfd using snabb.flat/memfd.
  Returns the integer fd, or nil if v cannot be encoded as flat data."
  [v]
  (when-let [f @flat-memfd]
    (try
      (f (sanitize-flat v))
      (catch Throwable _ nil))))

(defn read-fd
  "Reads a snabb.flat value from integer fd (zero-copy mmap for memfd/file,
  framed read for pipe). Returns nil on EOF or if snabb.flat is unavailable."
  [fd]
  (when-let [f @flat-read-fd]
    (try
      (f (long fd))
      (catch Throwable _ nil))))

(defn write-fd!
  [fd v]
  (when-let [f @flat-write-fd]
    (f (long fd) (sanitize-flat v))))

(defn read-input
  "In a child script spawned by skal, zero-copy maps the structured value
  passed via SKAL_DATA_FD, or returns nil when not present."
  []
  (when-let [fd (some-> (System/getenv "SKAL_DATA_FD") parse-long)]
    (read-fd fd)))

(defn write-output!
  "In a child script spawned by skal, writes a structured value to
  SKAL_OUT_FD for zero-copy consumption by the next pipeline stage."
  [v]
  (when-let [fd (some-> (System/getenv "SKAL_OUT_FD") parse-long)]
    (write-fd! fd v)))
