(ns varv.sim.vfs
  "Wrapper around sim/simvfs.c (fault-injecting in-memory SQLite3 WAL VFS).
  Static snabb builds only allow SQLite/libc in babashka.ffi, so this namespace:
  - builds .sim-cache/libsimvfs.so on demand (for dynamic FFI / Stage 3 snabb-sim),
  - exposes native-available? to detect dynamic FFI support cleanly, and
  - provides run-native-test! to compile and run sim/simvfs_test.c directly
    against system libsqlite3.so.0."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [varv.sqlite]))

(def ^:private this-file *file*)

(defn- repo-root []
  (let [here (fs/real-path this-file)]
    ;; test/varv/sim/vfs.clj -> repo root
    (str (fs/parent (fs/parent (fs/parent (fs/parent here)))))))

(defn- sqlite-dirs []
  (let [home (System/getProperty "user.home")]
    {:inc (str home "/.guix-home/profile/include")
     :lib (str home "/.guix-home/profile/lib")}))

(defn- find-cc []
  (or (some-> (fs/which "gcc") str)
      (some-> (fs/which "cc") str)))

(defn ensure-built!
  "Build .sim-cache/libsimvfs.so from sim/simvfs.c when missing or older than source.
  Returns the absolute path to libsimvfs.so."
  []
  (let [root (repo-root)
        src (fs/path root "sim" "simvfs.c")
        out-dir (fs/path root ".sim-cache")
        so (fs/path out-dir "libsimvfs.so")
        {:keys [inc lib]} (sqlite-dirs)]
    (fs/create-dirs out-dir)
    (when (or (not (fs/exists? so))
              (> (.toMillis (fs/last-modified-time src))
                 (.toMillis (fs/last-modified-time so))))
      (let [tmp (str so "." (.pid (java.lang.ProcessHandle/current)) ".tmp")
            cc (find-cc)
            {:keys [exit err]}
            (p/shell {:out :string :err :string :continue true}
                     cc "-shared" "-fPIC" "-O2" "-Wall" "-Wextra"
                     (str "-I" inc) (str "-L" lib) (str "-Wl,-rpath," lib)
                     (str src) "-lsqlite3" "-o" tmp)]
        (when-not (zero? exit)
          (fs/delete-if-exists tmp)
          (throw (ex-info (str "building libsimvfs.so failed: " err) {:src (str src)})))
        (fs/move tmp so {:replace-existing true})))
    (str so)))

(defn run-native-test!
  "Compile and run sim/simvfs_test.c + sim/simvfs.c directly against system
  libsqlite3.so.0, proving real SQLite WAL recovery, SQLITE_FULL, SQLITE_BUSY,
  and crash_before_fsync. Returns {:exit :out :err}."
  []
  (let [root (repo-root)
        src (fs/path root "sim" "simvfs.c")
        test-src (fs/path root "sim" "simvfs_test.c")
        out-dir (fs/path root ".sim-cache")
        bin (fs/path out-dir "simvfs_test")
        {:keys [inc lib]} (sqlite-dirs)]
    (fs/create-dirs out-dir)
    (when (or (not (fs/exists? bin))
              (> (.toMillis (fs/last-modified-time src)) (.toMillis (fs/last-modified-time bin)))
              (> (.toMillis (fs/last-modified-time test-src)) (.toMillis (fs/last-modified-time bin))))
      (let [tmp (str bin "." (.pid (java.lang.ProcessHandle/current)) ".tmp")
            cc (find-cc)
            {:keys [exit err]}
            (p/shell {:out :string :err :string :continue true}
                     cc "-O2" "-Wall" "-Wextra"
                     (str "-I" inc) (str "-L" lib) (str "-Wl,-rpath," lib)
                     (str test-src) (str src) "-lsqlite3" "-o" tmp)]
        (when-not (zero? exit)
          (fs/delete-if-exists tmp)
          (throw (ex-info (str "compiling simvfs_test failed: " err) {:src (str test-src)})))
        (fs/move tmp bin {:replace-existing true})))
    (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true} (str bin))]
      {:exit exit :out (str/trim (str out)) :err (str/trim (str err))})))

(defonce ^:private native-state
  (delay
    (varv.sqlite/version)
    (let [path (ensure-built!)]
      (try
        (ffi/load-library path)
        {:available? true
         :path path
         :init (ffi/cfn "simvfs_init" [] :int)
         :reset-all (ffi/cfn "simvfs_reset_all" [] :void)
         :configure (ffi/cfn "simvfs_configure" [:int64 :int32 :int32 :int32] :void)
         :clear-faults (ffi/cfn "simvfs_clear_faults" [] :void)
         :set-time-ms (ffi/cfn "simvfs_set_time_ms" [:int64] :void)
         :crash (ffi/cfn "simvfs_crash" [] :void)
         :stat (ffi/cfn "simvfs_stat" [:int] :int64)}
        (catch Exception e
          {:available? false :path path :reason (ex-message e)})))))

(defn native-available? []
  (boolean (:available? @native-state)))

(defn init! []
  (when (native-available?)
    (let [rc ((:init @native-state))]
      (when-not (zero? rc)
        (throw (ex-info (str "simvfs_init failed: " rc) {:rc rc}))))
    :ok))

(defn reset-all! []
  (when (native-available?)
    (init!)
    ((:reset-all @native-state))))

(defn configure!
  [{:keys [seed enospc-ppm busy-ppm crash-before-fsync-ppm]
    :or {seed 1 enospc-ppm 0 busy-ppm 0 crash-before-fsync-ppm 0}}]
  (when (native-available?)
    (init!)
    ((:configure @native-state) (long seed) (int enospc-ppm) (int busy-ppm) (int crash-before-fsync-ppm))))

(defn clear-faults! []
  (when (native-available?)
    ((:clear-faults @native-state))))

(defn set-time-ms! [ms]
  (when (native-available?)
    ((:set-time-ms @native-state) (long ms))))

(defn crash! []
  (when (native-available?)
    ((:crash @native-state))))

(defn stats []
  (if (native-available?)
    (let [s (:stat @native-state)]
      {:writes (s 0) :syncs (s 1) :enospc (s 2) :busy (s 3)
       :crashes (s 4) :dirty-bytes-dropped (s 5) :crashed? (not (zero? (s 6)))})
    {:native? false}))
