(ns varv.version
  "Which varv code a long-lived process runs, and following the checkout: the
  controller with its website, and the session host, record the source version
  they booted with and exit once it changed while they are idle, so
  Shepherd's respawn starts them on the new code. `varv super list` and the Inbox header show a process that
  still runs older code."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.sysenv :as sysenv]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.security MessageDigest]))

(def root
  "The varv directory this code was loaded from: the one holding bb.edn and src."
  (str (-> *file* fs/absolutize fs/parent fs/parent fs/parent)))

(defn- cache-file
  "Where the last fingerprint of each root is kept for the next process, so a
  new Tern or CLI does not hash the source again."
  []
  (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_CACHE_HOME") (fs/path (or (sysenv/getenv "HOME") (fs/home)) ".cache"))) "fingerprints.edn"))

(defn- read-cache []
  (try (edn/read-string (slurp (str (cache-file)))) (catch Exception _ {})))

(defn- write-cache! [m]
  (try (let [f (cache-file)
             tmp (str f "." (.pid (java.lang.ProcessHandle/current)))]
         (fs/create-dirs (fs/parent f))
         (spit tmp (pr-str m))
         (fs/move tmp f {:replace-existing true :atomic-move true}))
       (catch Exception _ nil)))

(defonce ^:private hashed
  ;; ROOT -> [stat fingerprint], the last hash and the file sizes and times it
  ;; read; loaded from cache-file on the first look.
  (atom nil))

(defn fingerprint
  "The version of the varv source under ROOT: sha256 over each file's path and
  bytes, for bb.edn and everything under src, in path order. Its first 12 hex
  digits. Hashing takes a few hundred ms, so it is redone only when a file's
  path, size or modification time changed since the last hash of ROOT."
  ([] (fingerprint root))
  ([root]
   (let [files (filter fs/exists? (sort-by str (cons (fs/path root "bb.edn")
                                                     (filter fs/regular-file? (fs/glob (fs/path root "src") "**")))))
         stat (mapv (fn [f] [(str f) (fs/size f) (.toMillis (fs/last-modified-time f))]) files)
         _ (when (nil? @hashed) (compare-and-set! hashed nil (read-cache)))
         [seen v] (get @hashed (str root))]
     (if (= seen stat)
       v
       (let [md (MessageDigest/getInstance "SHA-256")]
         (doseq [f files]
           (.update md (.getBytes (str (fs/relativize root f) "\n") "UTF-8"))
           (.update md (fs/read-all-bytes f)))
         (let [v (subs (apply str (map #(format "%02x" %) (.digest md))) 0 12)]
           (write-cache! (swap! hashed assoc (str root) [stat v]))
           v))))))

(defn- versions-dir [data-dir] (fs/path data-dir "versions"))

(defn record!
  "Write that process NAME, this one, runs VERSION, to <data-dir>/versions/<name>.edn."
  [data-dir name version]
  (fs/create-dirs (versions-dir data-dir))
  (spit (str (fs/path (versions-dir data-dir) (str name ".edn")))
        (pr-str {:name name :version version :pid (.pid (java.lang.ProcessHandle/current)) :started-at (System/currentTimeMillis)})))

(defn running
  "The recorded versions of the processes still alive, by name."
  [data-dir]
  (into (sorted-map)
        (for [f (when (fs/directory? (versions-dir data-dir)) (fs/glob (versions-dir data-dir) "*.edn"))
              :let [r (try (edn/read-string (slurp (str f))) (catch Exception _ nil))]
              :when (and r (some-> (java.lang.ProcessHandle/of (long (:pid r))) (.orElse nil) .isAlive))]
          [(:name r) r])))

(defn stale
  "The names of running processes whose version is not SOURCE's, the current one."
  ([data-dir] (stale data-dir (fingerprint)))
  ([data-dir source]
   (vec (for [[n r] (running data-dir) :when (not= source (:version r))] n))))

(defn status-line
  "One line for `varv super list`: the source version and each process's, stale ones marked."
  ([data-dir] (status-line data-dir (fingerprint)))
  ([data-dir source]
   (str "code " source
        (apply str (for [[n r] (running data-dir)]
                     (str ", " n " " (:version r) (when (not= source (:version r)) " (stale: restarts when idle)")))))))

(defn loads?
  "Whether the varv code under ROOT loads in a fresh bb, so a restart onto it
  would come up."
  [root]
  (let [{:keys [exit err]} (p/shell {:out :string :err :string :continue true}
                                    "snabb" "--config" (str (fs/path root "bb.edn")) "-e" "(require 'varv.main)")]
    (or (zero? exit)
        (do (binding [*out* *err*]
              (println "varv: the new code does not load, so this process keeps running:"
                       (or (not-empty (str/join " " (filter #(re-find #"^(Message|Location):" %) (str/split-lines err))))
                           (str/trim err))))
            false))))

(defn runtime
  "The snabb a restart would run, as a store path: a new Home generation moves
  it, and the old one is collected some day."
  []
  (some-> (fs/which "snabb") fs/real-path str))

(defn follow!
  "Start a daemon thread that calls EXIT! with a reason once this process
  should end: when GONE? says its state went away, or when the source under
  ROOT, or the RUNTIME, has a version other than at BOOT that held for two
  looks INTERVAL-MS apart, the process is IDLE?, and the new code LOADS?. A
  version that does not load is tried once and then waited out. Loading takes
  seconds, so it asks IDLE? again after it. Returns the thread."
  [{:keys [root boot interval-ms idle? exit! loads? gone? runtime]
    :or {root root interval-ms 10000 loads? loads? gone? (constantly false) runtime runtime}}]
  (let [boot (or boot (fingerprint root))
        boot-runtime (runtime)
        look #(let [r (runtime)]
                (cond-> (fingerprint root) (and r (not= r boot-runtime)) (str " on " r)))]
    (doto (Thread.
           (fn []
             (loop [seen nil tried {}]
               (Thread/sleep (long interval-ms))
               (let [v (try (look) (catch Exception _ boot))]
                 (cond (gone?) (exit! "its state directory is gone")
                       (= v boot) (recur nil tried)
                       (not= v seen) (recur v tried)
                       (not (idle?)) (recur v tried)
                       :else (let [ok (if (contains? tried v) (tried v) (loads? root))]
                               (if (and ok (idle?))
                                 (exit! (str "the code changed from " boot " to " v))
                                 (recur v (assoc tried v ok)))))))))
      (.setDaemon true)
      (.start))))
