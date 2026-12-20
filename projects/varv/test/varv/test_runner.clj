(ns varv.test-runner
  "Run the varv tests in parallel worker processes. Most tests wait on child REPLs, jobs and sockets rather than the
  CPU, so the suite takes about as long as its slowest tests. Each worker runs one test var at a time, as the
  serial suite did, and takes the next from this process over stdin. The slowest tests of the last run go first."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]
            [varv.hermetic :as hermetic]))

(def ^:private result-prefix "\u0000varv-test-result ")

(defn- test-namespaces []
  (->> (fs/glob "test/varv" "*_test.clj")
       (map #(-> (fs/file-name %) (str/replace #"\.clj$" "") (str/replace "_" "-")))
       sort
       (mapv #(symbol (str "varv." %)))))

(defn- run-var
  "Run test var SYM with its namespace's fixtures. Returns its counters, time and report text."
  [sym]
  (require (symbol (namespace sym)))
  (let [out (java.io.StringWriter.)
        start (System/currentTimeMillis)
        counters (binding [t/*report-counters* (ref t/*initial-report-counters*)
                           t/*test-out* out
                           *out* out]
                   (try (t/test-vars [(resolve sym)])
                        (catch Throwable e
                          (t/do-report {:type :error :message "uncaught" :expected nil :actual e})))
                   @t/*report-counters*)]
    {:var sym :ms (- (System/currentTimeMillis) start) :counters counters :out (str out)}))

(defn worker
  "Read test var names from stdin, one per line, and print one result line for each."
  []
  (doseq [line (line-seq (io/reader *in*))]
    (let [r (run-var (symbol line))]
      (locking *out* (println (str result-prefix (pr-str r))) (flush)))))

(defn- times-file [] (str (fs/path (fs/temp-dir) "varv-test-times.edn")))

(defn- last-times []
  (try (edn/read-string (slurp (times-file))) (catch Exception _ {})))

(defn- prop-ns? [n]
  (let [s (name n)]
    (or (str/ends-with? s "property-test")
        (str/ends-with? s "mbt-test"))))

(defn- all-vars
  "The test vars to run. ^:perf tests hold timing budgets, which a machine
  loaded by other work fails (T436), so only PERF? runs them, and only them.
  PROPS? runs property-test and mbt-test namespaces plus ^:prop-tagged deftests.
  VARV_PROP_ONLY, when set, filters vars by substring match for single-property replay."
  [& {:keys [props? perf?]}]
  (let [nss (test-namespaces)
        only (not-empty (System/getenv "VARV_PROP_ONLY"))]
    (apply require nss)
    (for [n nss, v (sort-by (comp :line meta) (vals (ns-interns n)))
          :let [m (meta v)
                sym (symbol v)]
          :when (:test m)
          :when (= (boolean perf?) (boolean (:perf m)))
          :when (or (not props?) (prop-ns? n) (:prop m))
          :when (or (nil? only) (str/includes? (str sym) only))]
      sym)))

(def ^:private marker-var
  "Set on the test workers and inherited by everything they start, so what
  outlives the suite can be found. Not VARV_-prefixed: hermetic drops those."
  "BB_TEST_RUN")

(defn- read-proc [pid file]
  (try (str/replace (slurp (str "/proc/" pid "/" file)) "\u0000" " ") (catch Exception _ "")))

(def ^:private leftover-re
  "What no test may leave running: a controller (`varv super serve` or `varv.super/start!` in a bb), a session's nREPL
  server (T167: agent-shell-test's restart tests SIGKILL varv, and its REPLs lived on) or a browser."
  #"super serve|varv\.super.*start!|babashka\.nrepl\.server|chrome|bwrap")

(defn- leftovers-now [marker]
  (for [d (fs/list-dir "/proc")
        :let [pid (str (fs/file-name d))]
        :when (re-matches #"\d+" pid)
        :when (str/includes? (read-proc pid "environ") (str marker-var "=" marker " "))
        :let [cmd (str/trim (read-proc pid "cmdline"))]
        :when (re-find leftover-re cmd)]
    {:pid (parse-long pid) :cmd cmd}))

(defn leaked-controllers
  "The controllers, session REPLs and browsers still running from the test run MARKER, as {:pid :cmd}. Waits up to
  3 s first, since a REPL notices its parent's death within half a second."
  [marker]
  (loop [n 30]
    (let [found (doall (leftovers-now marker))]
      (if (and (seq found) (pos? n)) (do (Thread/sleep 100) (recur (dec n))) found))))

(defn- report-leaks!
  "Print and SIGKILL what MARKER's run left running. Returns them."
  [marker]
  (let [leaked (leaked-controllers marker)]
    (doseq [{:keys [pid cmd]} leaked]
      (println (str "\nERROR: a test left " pid " running: " (subs cmd 0 (min 200 (count cmd)))))
      (p/shell {:continue true :err :discard} "kill" "-KILL" (str pid)))
    leaked))

(defn- real-dirs
  "The person's varv dirs, as this process, outside the hermetic env, sees them."
  []
  (let [home (System/getProperty "user.home")
        xdg (fn [k fallback] (or (System/getenv k) (str (fs/path home fallback))))]
    (mapv #(str (fs/path % "varv"))
          [(xdg "XDG_STATE_HOME" ".local/state") (xdg "XDG_DATA_HOME" ".local/share")
           (xdg "XDG_CONFIG_HOME" ".config")])))

(defn- entries
  "Paths up to two levels under the real varv dirs, such as workflows/<run> and conversations/<id>."
  []
  (set (for [d (real-dirs) :when (fs/exists? d), p (fs/glob d "{*,*/*}" {:hidden true})] (str p))))

(defn- mentions? [path s]
  (some (fn [f] (and (fs/regular-file? f) (< (fs/size f) 4000000)
                     (try (str/includes? (slurp (str f)) s) (catch Exception _ false))))
        (if (fs/directory? path) (fs/glob path "**" {:hidden true}) [path])))

(defn leaks
  "Entries the suite added to the person's varv dirs. The person's own sessions
  may write there meanwhile, so an entry counts only if it names ROOT, the
  suite's temp home, which holds every test's temp dirs."
  [before root]
  (sort (filter #(mentions? % root) (remove before (entries)))))

(defn- default-jobs
  "Workers when VARV_TEST_JOBS is unset: one per core up to 8, but no more than
  MemAvailable allows at 512 MB each, and at least 2. Most tests wait on child
  processes, so 8 workers halve the suite's time against 4 (T621) while adding
  under 1 GB; the memory cap keeps the suite from freezing a laptop already
  short of memory, as more than 4 workers did beside running Workers (T108)."
  []
  (let [avail-mb (try (some->> (slurp "/proc/meminfo") (re-find #"MemAvailable:\s+(\d+) kB") second parse-long (#(quot % 1024)))
                      (catch Exception _ nil))]
    (max 2 (min 8 (.availableProcessors (Runtime/getRuntime)) (if avail-mb (quot avail-mb 512) 4)))))

(defn -main
  "Run every test var on VARV_TEST_JOBS workers (default-jobs: up to 8, as memory allows), print failures and the slowest tests,
  and exit nonzero on any failure or error. With --props, run only the property tests, each with
  PROPS_SCALE (default 20) times its default trials. With --perf, run only the ^:perf tests, the timing
  budgets left out of the rest."
  [& args]
  (let [props? (some #{"--props"} args)
        perf? (some #{"--perf"} args)
        vars (all-vars :props? props? :perf? perf?)
        start (System/currentTimeMillis)
        marker (str (random-uuid))
        times (last-times)
        queue (java.util.concurrent.LinkedBlockingQueue. (sort-by #(- (get times % 0)) vars))
        jobs (or (some-> (System/getenv "VARV_TEST_JOBS") parse-long) (default-jobs))
        results (atom [])
        root (str (fs/create-temp-dir {:prefix "varv-test-home"}))
        tmp (str (fs/create-dirs (fs/path root "tmp")))
        before (entries)
        sqlite (str (fs/path (System/getProperty "user.home") ".guix-home/profile/lib/libsqlite3.so.0"))
        worker-env (merge {marker-var marker
                           hermetic/root-var root
                           "TMPDIR" tmp
                           ;; No test reaches the person's Kaj: varv.kaj dials KAJ_SOCKET
                           ;; first, and nothing listens here (T589).
                           "KAJ_SOCKET" (str (fs/path root "kaj" "kaj.sock"))}
                          (when props? {"VARV_PROPS" "full"})
                          (hermetic/dirs root)
                          (when (and (not (System/getenv "VARV_SQLITE_LIB")) (fs/exists? sqlite))
                            {"VARV_SQLITE_LIB" sqlite}))
        run-worker (fn []
                     (let [proc (p/process {:in :pipe :out :pipe :err :inherit :extra-env worker-env}
                                           "snabb" (str "-Djava.io.tmpdir=" tmp) (str "-Duser.home=" root) "-e" "(require 'varv.test-runner) (varv.test-runner/worker)")
                           in (io/writer (:in proc))
                           send! #(if-let [v (.poll queue)]
                                    (do (.write in (str v "\n")) (.flush in) v)
                                    (do (.close in) nil))]
                       (loop [current (send!) lines (line-seq (io/reader (:out proc)))]
                         (cond
                           (nil? current) (doseq [l lines] (println l))
                           (empty? lines)
                           (let [msg (str "\nERROR: the worker died (exit " (:exit @proc) ") while running " current "\n")]
                             (locking results (print msg) (flush))
                             (swap! results conj {:var current :ms 0 :out msg :counters {:test 1 :error 1}}))
                           (str/starts-with? (first lines) result-prefix)
                           (let [r (edn/read-string (subs (first lines) (count result-prefix)))]
                             (when (seq (:out r)) (locking results (print (:out r)) (flush)))
                             (swap! results conj r)
                             (recur (send!) (rest lines)))
                           :else (do (println (first lines)) (recur current (rest lines)))))
                       @proc))
        _ (run! deref (doall (repeatedly jobs #(future (run-worker)))))
        leaked (report-leaks! marker)
        written (leaks before root)
        _ (doseq [w written] (println (str "\nERROR: a test wrote to the real varv dirs: " w)))
        _ (when (empty? written) (fs/delete-tree root))
        rs (cond-> @results
             (seq leaked) (conj {:var 'leaked-controllers :ms 0 :counters {:test 1 :error 1}})
             (seq written) (conj {:var 'real-dirs-written :ms 0 :counters {:test 1 :error 1}}))
        total (apply merge-with + (map :counters rs))
        bad (+ (:fail total 0) (:error total 0))]
    (when-not (or props? perf?) (spit (times-file) (pr-str (into times (map (juxt :var :ms)) rs))))
    (println "\nSlowest tests (ms):")
    (doseq [{:keys [var ms]} (take 10 (sort-by (comp - :ms) rs))] (println (format "%7d  %s" ms var)))
    (println (format "\nRan %d tests containing %d assertions on %d workers in %.1f s."
                     (:test total 0) (+ (:pass total 0) (:fail total 0) (:error total 0)) jobs
                     (/ (- (System/currentTimeMillis) start) 1000.0)))
    (println (str (:fail total 0) " failures, " (:error total 0) " errors."))
    (System/exit (if (and (zero? bad) (= (count rs) (count vars))) 0 1))))
