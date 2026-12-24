(ns varv.super.lock
  "The controller's lock: one varv super serve per directory. The lock is a
  POSIX lock on <dir>/lock, which dies with its holder, so a crash frees it by
  itself; what can block a start is a holder still alive but no longer
  answering, or still on its way out. So a start waits a little for a dying holder, refuses while a holder answers on its port, and
  takes over from one that stays silent: SIGTERM, then SIGKILL."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(defn- open-channel [f]
  (java.nio.channels.FileChannel/open (fs/path f)
                                      (into-array java.nio.file.OpenOption
                                                  [java.nio.file.StandardOpenOption/CREATE
                                                   java.nio.file.StandardOpenOption/WRITE])))

(defn- try-lock [ch] (try (.tryLock ch) (catch Exception _ nil)))

(defn holder-in-locks
  "The pid holding a POSIX lock on inode INO, from /proc/locks TEXT, or nil."
  [text ino]
  (some (fn [line]
          (when-let [[_ pid i] (re-find #"POSIX\s+ADVISORY\s+WRITE\s+(\d+)\s+[0-9a-f]+:[0-9a-f]+:(\d+)" line)]
            (when (= (str ino) i) (parse-long pid))))
        (str/split-lines (or text ""))))

(defn holder
  "The pid holding DIR's lock: from /proc/locks, else what lock.pid says."
  [dir]
  (let [f (str (fs/path dir "lock"))
        ino (try (str/trim (:out (p/sh "stat" "-c" "%i" f))) (catch Exception _ nil))]
    (or (when (seq ino) (holder-in-locks (try (slurp "/proc/locks") (catch Exception _ nil)) ino))
        (some-> (fs/path dir "lock.pid") str (#(when (fs/exists? %) (slurp %))) str/trim parse-long))))

(defn alive? [pid]
  (boolean (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) .isAlive)))

(defn controller?
  "Whether PID runs varv super serve, so a takeover never kills anything else."
  [pid]
  (let [argv (str/split (or (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ nil)) "") #"\x00")]
    (boolean (some #(= ["super" "serve"] %) (partition 2 1 argv)))))

(defn answers?
  "Whether the controller under DIR answers a request on its port within TIMEOUT-MS."
  [dir timeout-ms]
  (try
    (let [port (parse-long (str/trim (slurp (str (fs/path dir "port")))))]
      (with-open [s (java.net.Socket.)]
        (.connect s (java.net.InetSocketAddress. "127.0.0.1" (int port)) (int timeout-ms))
        (.setSoTimeout s (int timeout-ms))
        (let [out (.getOutputStream s)]
          (.write out (.getBytes "{}\n"))
          (.flush out)
          (some? (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream s))))))))
    (catch Exception _ false)))

(defn- stop! [pid grace-ms]
  (when-let [h (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil))]
    (.destroy h)
    (let [deadline (+ (System/currentTimeMillis) grace-ms)]
      (while (and (.isAlive h) (< (System/currentTimeMillis) deadline)) (Thread/sleep 200)))
    (when (.isAlive h) (.destroyForcibly h))))

(defn acquire!
  "DIR's lock as an open FileChannel, with this pid in <dir>/lock.pid. Waits up
  to WAIT-MS: a holder that has died or is dying lets go by itself; one that
  answers on its port means a controller runs, and this throws; one that stays
  silent for SILENT-MS is stopped. IO overrides :holder, :alive?, :controller?,
  :answers? and :stop!, for tests."
  [dir & [{:keys [wait-ms silent-ms grace-ms poll-ms log] :as io
           :or {wait-ms 30000 silent-ms 10000 grace-ms 10000 poll-ms 500}}]]
  (fs/create-dirs dir)
  (let [{:keys [holder alive? controller? answers? stop!]}
        (merge {:holder holder :alive? alive? :controller? controller? :answers? #(answers? % 3000) :stop! stop!} io)
        log (or log #(binding [*out* *err*] (println "varv super:" %)))
        ch (open-channel (str (fs/path dir "lock")))
        deadline (+ (System/currentTimeMillis) wait-ms)
        refuse! (fn [why]
                  (.close ch)
                  (throw (ex-info (str "varv super is already running on " dir " (" why ")") {:dir dir})))]
    (loop [silent-since nil]
      (if (try-lock ch)
        (do (spit (str (fs/path dir "lock.pid")) (str (.pid (java.lang.ProcessHandle/current))))
            ch)
        (let [pid (holder dir)
              now (System/currentTimeMillis)]
          (cond
            (> now deadline) (refuse! (str "pid " (or pid "unknown") " holds the lock"))
            ;; Gone or going: the kernel frees the lock when it exits.
            (or (nil? pid) (not (alive? pid))) (do (Thread/sleep poll-ms) (recur nil))
            (answers? dir) (refuse! (str "pid " pid " answers"))
            (and silent-since (>= (- now silent-since) silent-ms) (controller? pid))
            (do (log (str "pid " pid " holds the lock but has not answered for " (quot (- now silent-since) 1000) " s; stopping it"))
                (stop! pid grace-ms)
                (recur nil))
            :else (do (Thread/sleep poll-ms) (recur (or silent-since now)))))))))
