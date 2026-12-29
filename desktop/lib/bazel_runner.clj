(ns bazel-runner
  "Fixed-path 2-slot Bazel runner pool for jj workspaces.

  Bazel binds one JVM server 1:1 to each --workspace_directory path, so running
  Bazel directly inside N concurrent Worker jj workspaces spawns N x 500-750 MB
  JVMs. Running builds and tests inside a fixed 2-slot pool of persistent jj
  workspaces keeps at most 2 warm Bazel JVMs in RAM with hot Skyframe graphs
  and --watchfs state across all threads.

  Handles the four runner-pool invariants:
  1. Forces a jj snapshot in the Worker workspace before reading @'s commit_id,
     once it holds the slot: a commit read before the wait may be rewritten by
     then, and `jj new` on the old version brings it back as a divergent change.
  2. Holds an OS flock per slot across BOTH `jj new <commit_id>` and `bazel`.
  3. Uses sticky slot affinity per Worker workspace to avoid checkout thrashing.
  4. Rewrites runner workspace paths back to the Worker workspace path in output."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io BufferedReader InputStreamReader PrintStream]
           [java.nio.channels FileChannel OverlappingFileLockException]
           [java.nio.file Files OpenOption StandardOpenOption]
           [java.security MessageDigest]))

(def default-slots 2)

(def poolable-subcommands
  #{"build" "test" "query" "cquery" "aquery" "coverage"})

(defn bazel-subcommand
  "First non-flag Bazel subcommand in ARGS, skipping leading startup options."
  [args]
  (first (remove #(str/starts-with? (str %) "-") args)))

(defn poolable-bazel-cmd?
  "True when Bazel ARGS are safe to execute in a shared fixed-path runner
  workspace (read-only/build/test commands; excludes `run`, `shutdown`, `clean`,
  `info`, etc.)."
  [args]
  (boolean (contains? poolable-subcommands (bazel-subcommand args))))

(defn- sha256-bytes [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.update md (.getBytes s "UTF-8"))
    (.digest md)))

(defn- sha8 [s]
  (subs (format "%064x" (BigInteger. 1 (sha256-bytes (str s)))) 0 8))

(defn canonical [path]
  (try (str (fs/canonicalize path))
       (catch Exception _ (str (fs/normalize (fs/absolutize path))))))

(defn preferred-slot
  "Sticky preferred slot index in [0, NUM-SLOTS) for WORKER-DIR."
  [worker-dir num-slots]
  (let [n (max 1 (long (or num-slots default-slots)))
        b (sha256-bytes (canonical worker-dir))
        v (bit-and (long (BigInteger. 1 (byte-array (take 4 b)))) 0x7fffffff)]
    (int (mod v n))))

(def lock-files
  "Files whose change invalidates Bazel's external/ repository cache."
  ["MODULE.bazel.lock" "guix-tools.lock.json"])

(defn lock-digest
  "Short SHA-256 over the Bazel/Guix lock files present in DIR, or nil when none
  exist. Used to keep workspaces on differing locks from trashing a warm slot's
  external/ tree."
  [dir]
  (let [paths (mapv #(fs/path dir %) lock-files)]
    (when (some fs/regular-file? paths)
      (let [md (MessageDigest/getInstance "SHA-256")]
        (doseq [[name p] (map vector lock-files paths)]
          (.update md (.getBytes (str name "\0") "UTF-8"))
          (if (fs/regular-file? p)
            (try
              (.update md (Files/readAllBytes p))
              (catch Exception _
                (.update md (.getBytes "<unreadable>" "UTF-8"))))
            (.update md (.getBytes "<absent>" "UTF-8")))
          (.update md (.getBytes "\0" "UTF-8")))
        (subs (format "%064x" (BigInteger. 1 (.digest md))) 0 16)))))

(def ^:private score-same-commit 100)
(def ^:private score-same-worker 95)
(def ^:private score-warm 90)
(def ^:private score-cold 20)
(def ^:private score-lock-differs 10)

(defn score-slot
  "Score a candidate slot's META against WANT ({:commit :lock-digest :worker-dir}).
  Higher wins: a warm slot with matching lock beats a cold slot (avoiding an extra
  JVM), while a cold slot beats trashing a warm slot on a differing lock."
  [meta want]
  (let [want-lock (:lock-digest want)
        slot-lock (:lock-digest meta)]
    (cond
      (not (:warm? meta)) score-cold
      (and want-lock slot-lock (not= want-lock slot-lock)) score-lock-differs
      (and (:commit want) (= (:commit want) (:last-commit meta))) score-same-commit
      (and (:worker-dir want) (= (:worker-dir want) (:last-worker meta))) score-same-worker
      :else score-warm)))

(defn slot-meta-path [pool-dir slug i]
  (fs/path pool-dir (str slug "-" i ".edn")))

(defn read-slot-meta [path]
  (when (fs/regular-file? path)
    (try
      (let [m (edn/read-string (slurp (str path)))]
        (when (map? m) m))
      (catch Exception _ nil))))

(defn write-slot-meta! [path meta]
  (fs/create-dirs (fs/parent path))
  (let [tmp (fs/path (fs/parent path) (str (fs/file-name path) "." (System/nanoTime) ".tmp"))]
    (spit (str tmp) (str (pr-str meta) "\n"))
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn slot-order
  "Ordered vector of slot indices to try for WORKER-DIR, starting with its
  sticky preferred slot."
  [worker-dir num-slots]
  (let [n (max 1 (long (or num-slots default-slots)))
        pref (preferred-slot worker-dir num-slots)]
    (mapv #(int (mod (+ pref %) n)) (range n))))

(defn ranked-slot-order
  "Ordered vector of slot indices for WORKER-DIR ranked by lock-digest, commit,
  and worker affinity against each slot's recorded metadata, breaking ties by
  sticky slot order."
  [pool-dir slug worker-dir num-slots want]
  (let [n (max 1 (long (or num-slots default-slots)))
        pref (preferred-slot worker-dir num-slots)]
    (->> (range n)
         (sort-by (fn [i]
                    (let [slot-dir (fs/path pool-dir (str slug "-" i))
                          raw (read-slot-meta (slot-meta-path pool-dir slug i))
                          meta (assoc (or raw {}) :warm? (boolean (and raw (fs/directory? slot-dir))))]
                      [(- (score-slot meta want))
                       (if (= i pref) 0 1)
                       (mod (- i pref) n)])))
         (mapv int))))

(defn rewrite-line
  "Rewrite occurrences of RUNNER-DIR (and its canonical form) in LINE to
  WORKER-DIR so compiler errors and test logs point back to the Worker's files."
  [line runner-dir worker-dir]
  (let [r1 (str runner-dir)
        r2 (canonical runner-dir)
        w (str worker-dir)]
    (cond-> (str line)
      (and (seq r2) (not= r2 w)) (str/replace r2 w)
      (and (seq r1) (not= r1 r2) (not= r1 w)) (str/replace r1 w))))

(defn workspace-root-of
  "Walk up from DIR to find the nearest jj workspace root, or nil."
  [dir]
  (loop [cur (fs/path (canonical dir))]
    (when cur
      (if (fs/exists? (fs/path cur ".jj" "repo"))
        (canonical cur)
        (recur (fs/parent cur))))))

(defn repo-root-of
  "Backing jj repository root for WORKER-DIR, or nil if not a jj workspace."
  [worker-dir]
  (when-let [ws-root (workspace-root-of worker-dir)]
    (let [ptr (fs/path ws-root ".jj" "repo")]
      (cond
        (fs/regular-file? ptr)
        (let [target (str/trim (slurp (str ptr)))
              resolved (if (fs/absolute? target) target (str (fs/path (fs/parent ptr) target)))]
          (canonical (fs/parent (fs/parent resolved))))

        (fs/directory? ptr)
        ws-root

        :else nil))))

(defn repo-slug [repo-root]
  (let [real (canonical repo-root)]
    (str (fs/file-name real) "-" (sha8 real))))

(defn default-pool-dir []
  (or (not-empty (System/getenv "BAZEL_RUNNER_DIR"))
      (str (fs/path (or (System/getenv "XDG_DATA_HOME") (fs/path (fs/home) ".local" "share"))
                    "bbh" "super" "bazel-runners"))))

(defn- jj-lock-error? [err]
  (let [s (str err)]
    (or (str/includes? s "Failed to lock")
        (str/includes? s "lock file")
        (str/includes? s "Resource temporarily unavailable"))))

(defn jj-shell
  "Run `jj ARGS` in DIR with transient lock retry."
  [dir & args]
  (loop [attempt 0]
    (let [{:keys [exit err] :as res} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} "jj" args)]
      (if (and (not (zero? exit)) (< attempt 5) (jj-lock-error? err))
        (do (Thread/sleep (+ 50 (* attempt 80) (rand-int 50)))
            (recur (inc attempt)))
        res))))

(defn jj-out [dir & args]
  (let [{:keys [exit out err]} (apply jj-shell dir args)]
    (if (zero? exit)
      (str/trim out)
      (throw (ex-info (str "jj " (str/join " " args) ": " (str/trim err)) {:error :jj :exit exit})))))

(defn snapshot-worker!
  "Force a jj snapshot of WORKER-DIR and return the commit_id with its tree: @,
  or its parent when @ is empty. jj drops an empty working copy its workspace
  leaves only while nothing is on top of it, so a runner there would leak it."
  [worker-dir]
  (let [cid (jj-out worker-dir "log" "--no-graph" "-r" "@" "-T"
                    "if(empty && parents.len() == 1, parents.map(|p| p.commit_id()).join(''), commit_id)")]
    (when (str/blank? cid)
      (throw (ex-info (str "bazel-runner: empty commit_id in " worker-dir) {:error :jj})))
    cid))

(defn- stale-wc-error? [err]
  (str/includes? (str/lower-case (str err)) "stale"))

(defn ensure-runner-at!
  "Ensure runner workspace RUNNER-DIR (named WS-NAME in REPO-ROOT) exists and
  points at an empty working copy on top of COMMIT-ID."
  [repo-root ws-name runner-dir commit-id]
  (if (fs/exists? (fs/path runner-dir ".jj"))
    (let [left (jj-out runner-dir "--ignore-working-copy" "log" "--no-graph" "-r" "@" "-T" "change_id")
          {:keys [exit err]} (jj-shell runner-dir "new" commit-id)]
      (when-not (zero? exit)
        (if (stale-wc-error? err)
          (do (jj-out runner-dir "workspace" "update-stale")
              (jj-out runner-dir "new" commit-id))
          (throw (ex-info (str "jj new " commit-id ": " (str/trim err)) {:error :jj}))))
      ;; jj keeps a working copy with changes, such as a MODULE.bazel.lock Bazel updated, and nobody wants that one.
      (jj-shell runner-dir "--ignore-working-copy" "abandon" "-r" (str "change_id(" left ") ~ working_copies()")))
    (do
      (fs/create-dirs (fs/parent runner-dir))
      (jj-shell repo-root "--ignore-working-copy" "workspace" "forget" ws-name)
      (jj-out repo-root "workspace" "add" "--name" ws-name "-r" commit-id (str runner-dir)))))

(defn- bazel-wrapper? [cand]
  (let [c (canonical cand)]
    (or (= "heavy-shims" (some-> (fs/parent cand) fs/file-name str))
        (= "heavy-shims" (some-> (fs/parent c) fs/file-name str))
        (try
          (let [bytes (with-open [in (java.io.FileInputStream. (str c))]
                        (let [buf (byte-array 512)
                              n (.read in buf)]
                          (when (pos? n) (String. buf 0 n "UTF-8"))))]
            (boolean (and bytes
                          (str/starts-with? bytes "#!")
                          (or (str/includes? bytes "varv-heavy-shim:")
                              (str/includes? bytes "(ns bazel-shim")))))
          (catch Exception _ false)))))

(defn find-real-bazel
  "Find the real Bazel executable, skipping varv heavy-shims and desktop/bin/bazel
  wrappers so bazel-runner never enters a wrapper exec loop (v168)."
  ([] (find-real-bazel (System/getenv "BAZEL") (System/getenv "PATH")))
  ([env-b path-str]
   (let [valid? (fn [cand]
                  (and cand (fs/executable? cand) (not (fs/directory? cand))
                       (not (bazel-wrapper? cand))))]
     (or (when (valid? (not-empty env-b)) env-b)
         (some (fn [d]
                 (when (seq d)
                   (let [cand (str (fs/path d "bazel"))]
                     (when (valid? cand) cand))))
               (str/split (or path-str "") #":"))))))

(def default-wait-s 600)

(defn- holder-path [pool-dir slug i]
  (fs/path pool-dir (str slug "-" i ".holder.edn")))

(defn- write-holder! [path worker-dir]
  (try
    (write-slot-meta! path {:pid (.pid (java.lang.ProcessHandle/current))
                            :worker (str worker-dir)
                            :since-ms (System/currentTimeMillis)})
    (catch Exception _ nil)))

(defn- format-holder [path]
  (if-let [{:keys [pid worker since-ms]} (read-slot-meta path)]
    (let [secs (when since-ms (quot (max 0 (- (System/currentTimeMillis) (long since-ms))) 1000))]
      (str "pid " pid
           (when worker (str ", worker " worker))
           (when secs (str ", " secs "s"))))
    "unknown holder"))

(defn acquire-slot!
  "Acquire an OS flock on a runner slot in POOL-DIR for WORKER-DIR + REPO-SLUG,
  trying ranked (or sticky-affinity) slots non-blocking first and blocking on the
  top-ranked slot if all are busy (reporting the waiter/holder to stderr and
  honoring BAZEL_RUNNER_WAIT_S, default 600s). Returns {:slot i :channel ch :lock fl :dir runner-dir :ws-name ws-name :meta-path p :holder-path h}."
  ([pool-dir slug worker-dir num-slots]
   (acquire-slot! pool-dir slug worker-dir num-slots nil))
  ([pool-dir slug worker-dir num-slots want]
   (fs/create-dirs pool-dir)
   (let [order (if want
                 (ranked-slot-order pool-dir slug worker-dir num-slots want)
                 (slot-order worker-dir num-slots))
         wait-s (or (:wait-s want)
                    (some-> (not-empty (System/getenv "BAZEL_RUNNER_WAIT_S")) parse-long)
                    default-wait-s)
         slot-info (fn [i]
                     (let [ws-name (str "bazel-runner-" slug "-" i)]
                       {:slot i
                        :ws-name ws-name
                        :lock-path (fs/path pool-dir (str slug "-" i ".lock"))
                        :meta-path (slot-meta-path pool-dir slug i)
                        :holder-path (holder-path pool-dir slug i)
                        :dir (str (fs/path pool-dir (str slug "-" i)))}))
         try-one (fn [i]
                   (let [{:keys [lock-path holder-path] :as info} (slot-info i)
                         ch (FileChannel/open lock-path (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
                     (try
                       (if-let [fl (.tryLock ch)]
                         (do (write-holder! holder-path worker-dir)
                             (assoc info :channel ch :lock fl))
                         (do (.close ch) nil))
                       (catch OverlappingFileLockException _
                         (.close ch) nil)
                       (catch Throwable t
                         (.close ch) (throw t)))))]
     (or (some try-one order)
         (let [{:keys [lock-path holder-path ws-name] :as info} (slot-info (first order))
               _ (binding [*out* *err*]
                   (println (str "bazel-runner: waiting for slot " ws-name
                                 " (held by " (format-holder holder-path)
                                 (when (and wait-s (pos? wait-s)) (str ", timeout " wait-s "s"))
                                 ")")))
               deadline (when (and wait-s (pos? wait-s))
                          (+ (System/currentTimeMillis) (* (long wait-s) 1000)))]
           (loop []
             (if-let [got (some try-one order)]
               got
               (let [rem-ms (if deadline (- deadline (System/currentTimeMillis)) 60000)]
                 (if (and deadline (<= rem-ms 0))
                   (throw (ex-info (str "bazel-runner: timed out after " wait-s "s waiting for slot " ws-name
                                        " (held by " (format-holder holder-path) ")")
                                   {:error :slot-timeout :slot ws-name :wait-s wait-s}))
                   (let [rem-s (max 1 (quot (+ rem-ms 999) 1000))
                         wait-cmd (if deadline
                                    ["timeout" (str rem-s) "snabb" "-e"
                                     "(import (java.nio.channels FileChannel) (java.nio.file OpenOption StandardOpenOption)) (with-open [c (FileChannel/open (babashka.fs/path (first *command-line-args*)) (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))] (.lock c))"
                                     (str lock-path)]
                                    nil)]
                     (if wait-cmd
                       (let [{:keys [exit]} (apply p/shell {:continue true :out :discard :err :discard} wait-cmd)]
                         (when (= 124 exit)
                           (throw (ex-info (str "bazel-runner: timed out after " wait-s "s waiting for slot " ws-name
                                                " (held by " (format-holder holder-path) ")")
                                           {:error :slot-timeout :slot ws-name :wait-s wait-s})))
                         (recur))
                       (let [ch (FileChannel/open lock-path (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
                         (try
                           (let [fl (.lock ch)]
                             (write-holder! holder-path worker-dir)
                             (assoc info :channel ch :lock fl))
                           (catch Throwable t
                             (try (.close ch) (catch Exception _ nil))
                             (throw t)))))))))))))))

(defn release-slot! [{:keys [channel lock holder-path]}]
  (when holder-path (try (fs/delete-if-exists holder-path) (catch Exception _ nil)))
  (try (when lock (.release ^java.nio.channels.FileLock lock)) (catch Exception _ nil))
  (try (when channel (.close ^FileChannel channel)) (catch Exception _ nil)))

(defn- pump-rewritten!
  "Stream lines from IN to OUT rewriting RUNNER-DIR -> WORKER-DIR."
  [in ^PrintStream out runner-dir worker-dir]
  (future
    (with-open [r (BufferedReader. (InputStreamReader. in))]
      (loop []
        (when-let [line (.readLine r)]
          (.println out (rewrite-line line runner-dir worker-dir))
          (.flush out)
          (recur))))))

(defn run-in-pool!
  "Acquire a sticky runner slot under flock, snapshot WORKER-DIR, switch the
  slot's jj workspace to the snapshotted commit_id, run BAZEL-BIN with
  BAZEL-ARGS while rewriting output paths back to WORKER-DIR, and return the
  process exit code."
  [{:keys [worker-dir bazel-bin bazel-args pool-dir num-slots]
    :or {num-slots default-slots}}]
  (let [worker-dir (canonical worker-dir)
        ws-root (or (workspace-root-of worker-dir) worker-dir)
        rel-subdir (let [r (str (fs/relativize ws-root worker-dir))]
                     (when-not (str/blank? r) r))
        pool-dir (canonical (or pool-dir (default-pool-dir)))
        repo-root (repo-root-of ws-root)
        bazel-bin (or bazel-bin (find-real-bazel) "bazel")
        bypass? (or (= "1" (System/getenv "BAZEL_NO_RUNNER"))
                    (nil? repo-root)
                    (not (poolable-bazel-cmd? bazel-args))
                    (str/starts-with? ws-root (str pool-dir "/"))
                    (not (fs/exists? (fs/path ws-root "MODULE.bazel"))))]
    (if bypass?
      (:exit (apply p/shell {:dir worker-dir :continue true :out :inherit :err :inherit
                             :extra-env {"BAZEL_NO_RUNNER" "1"}}
                    bazel-bin bazel-args))
      (let [hint-commit (let [{:keys [exit out]}
                              (jj-shell ws-root "--ignore-working-copy" "log" "--no-graph" "-r" "@" "-T"
                                        "if(empty && parents.len() == 1, parents.map(|p| p.commit_id()).join(''), commit_id)")]
                          (when (zero? exit) (not-empty (str/trim out))))
            want {:worker-dir ws-root
                  :lock-digest (lock-digest ws-root)
                  :commit hint-commit}
            slot (try
                   (acquire-slot! pool-dir (repo-slug repo-root) ws-root num-slots want)
                   (catch clojure.lang.ExceptionInfo e
                     (if (= :slot-timeout (:error (ex-data e)))
                       (do (binding [*out* *err*] (println (ex-message e)))
                           ::timeout)
                       (throw e))))]
        (if (= ::timeout slot)
          75
          (try
            (let [cid (snapshot-worker! ws-root)]
              (ensure-runner-at! repo-root (:ws-name slot) (:dir slot) cid)
              (write-slot-meta! (:meta-path slot)
                                {:last-commit cid
                                 :lock-digest (lock-digest (:dir slot))
                                 :last-worker ws-root
                                 :updated-ms (System/currentTimeMillis)}))
            (let [sub-path (when rel-subdir (fs/path (:dir slot) rel-subdir))
                  run-dir (if (and sub-path (fs/directory? sub-path)) (str sub-path) (:dir slot))
                  proc (apply p/process {:dir run-dir :in :inherit
                                         :extra-env {"BAZEL_NO_RUNNER" "1"}}
                              bazel-bin bazel-args)
                  out-f (pump-rewritten! (:out proc) System/out (:dir slot) ws-root)
                  err-f (pump-rewritten! (:err proc) System/err (:dir slot) ws-root)
                  {:keys [exit]} @proc]
              @out-f
              @err-f
              exit)
            (finally
              (release-slot! slot))))))))
