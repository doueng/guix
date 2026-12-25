(ns utkik.sim.vfs
  "Vendored from varv.sim.vfs (projects/varv/test/varv/sim/vfs.clj), as
  utkik.sqlite is from varv.sqlite; cut-power! is the only addition.

  simvfs: a fault-injecting SQLite VFS for the deterministic simulation,
  written against babashka.ffi so it runs inside snabb, which is static and
  links only SQLite and libc (it cannot load a C VFS such as a libsimvfs.so).

  It wraps SQLite's own unix VFS: files are real files under a world's
  directory and SQLite's locking, WAL, wal-index and recovery code all run.
  What it adds is a model of the disk cache. Every write or truncate first
  saves the bytes it replaces in an undo log for its file, and a successful
  xSync is what makes them durable: it empties that file's log instead of
  calling fsync, which the model does not need and which would make every
  commit wait on the real disk. `recover!` leaves what a power cut does: all
  that reached xSync, and any subset of the 512-byte sectors written since.

  A world registers its directory with a `draw` function (lo, hi-excl) -> long
  that decides every fault, so a seeded draw replays the same faults:
  - :crash-ppm       an xWrite (torn: only a prefix lands), xTruncate or xSync
                     where the process dies; every later write fails
  - :short-write-ppm an xWrite that lands a prefix and reports SQLITE_FULL,
                     as unix's own short write does
  - :enospc-ppm      an xWrite that lands nothing and reports SQLITE_FULL
  - :fsync-ppm       an xSync that fails, leaving its file's bytes undurable
  - :busy-ppm        the WAL write lock refused with SQLITE_BUSY"
  (:require [babashka.ffi :as ffi]
            [utkik.sqlite :as sq]))

(def vfs-name "simvfs")

(def ^:private OK 0)
(def ^:private BUSY 5)
(def ^:private IOERR 10)
(def ^:private FULL 13)
(def ^:private IOERR-WRITE 778)
(def ^:private IOERR-FSYNC 1034)
(def ^:private IOERR-TRUNCATE 1546)
(def ^:private IOERR-DELETE 2570)
(def ^:private SHM-LOCK 2)
(def ^:private SHM-EXCLUSIVE 8)

;; Byte offsets in sqlite3_vfs (168 bytes, iVersion 3) and sqlite3_io_methods
;; (152 bytes) on a 64-bit target.
(def ^:private vfs-size 168)
(def ^:private methods-size 152)
(def ^:private io {:close 8 :read 16 :write 24 :truncate 32 :sync 40 :file-size 48
                   :shm-lock 112 :shm-unmap 128})

(defonce ^:private worlds (atom {}))
(defonce ^:private files (atom {}))
(defonce ^:private next-id (atom 0))
;; Our sqlite3_file is unix's own, so unix's functions take it as it is, with
;; our file id after it, at this offset.
(defonce ^:private id-offset (atom nil))

(defn- view [p n] (ffi/reinterpret p n))

(def ^:private sig
  {:close [[:pointer] :int]
   :read [[:pointer :pointer :int :int64] :int]
   :write [[:pointer :pointer :int :int64] :int]
   :truncate [[:pointer :int64] :int]
   :sync [[:pointer :int] :int]
   :file-size [[:pointer :pointer] :int]
   :shm-lock [[:pointer :int :int :int] :int]
   :shm-unmap [[:pointer :int] :int]})

(def ^:private unix-fns
  "The unix methods at native address ADDR we call into, by name."
  (memoize (fn [addr]
             (let [m (view (ffi/segment addr) methods-size)]
               (into {} (for [[k off] io :let [[argtypes ret] (sig k)]]
                          [k (ffi/cfn (ffi/read m :pointer off) argtypes ret)]))))))

(defn- file-id [file] (ffi/read (view file (+ @id-offset 8)) :int64 @id-offset))

(defn- file-of [file] (get @files (file-id file)))

(defn- call-inner [file method & args]
  (apply (get (:unix (file-of file)) method) file args))

(defn- world-of [{:keys [root]}] (when root (get @worlds root)))

(defn- root-of [path]
  (some (fn [r] (when (.startsWith ^String path (str r "/")) r)) (keys @worlds)))

(defn- draw? [root ppm]
  (let [{:keys [draw armed? crashed?]} (get @worlds root)]
    (and draw armed? (not crashed?) (pos? ppm) (< (draw 0 1000000) ppm))))

(defn- count-fault! [root kind]
  (swap! worlds update-in [root :stats kind] (fnil inc 0)))

(defn- crash! [root]
  (count-fault! root :crash)
  (swap! worlds assoc-in [root :crashed?] true))

(defn- file-size [file]
  (with-open [a (ffi/confined-arena)]
    (let [p (ffi/alloc a :int64)]
      (call-inner file :file-size p)
      (ffi/read p :int64))))

(defn- save-undo!
  "Log the bytes FILE holds in [OFF, OFF+N) and its size, so `recover!` can put
  them back if no xSync makes what replaces them durable."
  [{:keys [root path]} file off n]
  (let [size (file-size file)
        keep (int (max 0 (min n (- size off))))
        old (if (pos? keep)
              (with-open [a (ffi/confined-arena)]
                (let [buf (ffi/alloc a keep)]
                  (call-inner file :read buf keep (long off))
                  (ffi/read-array buf :byte keep)))
              (byte-array 0))]
    (swap! worlds update-in [root :undo path] (fnil conj []) {:off off :n n :old old :size size})))

(defn- x-write [file buf amt off]
  (let [{:keys [root] :as f} (file-of file)
        w (world-of f)
        ppm (fn [k] (get w k 0))]
    (cond
      (nil? w) (call-inner file :write buf amt off)
      (:crashed? w) IOERR-WRITE
      (draw? root (ppm :crash-ppm))
      (let [torn ((:draw w) 0 (max 1 amt))]
        (save-undo! f file off amt)
        (when (pos? torn) (call-inner file :write buf (int torn) off))
        (crash! root)
        IOERR-WRITE)
      (draw? root (ppm :enospc-ppm)) (do (count-fault! root :enospc) FULL)
      (and (> amt 1) (draw? root (ppm :short-write-ppm)))
      (let [part ((:draw w) 1 amt)]
        (save-undo! f file off amt)
        (call-inner file :write buf (int part) off)
        (count-fault! root :short-write)
        FULL)
      :else (do (save-undo! f file off amt)
                (call-inner file :write buf amt off)))))

(defn- x-truncate [file size]
  (let [{:keys [root] :as f} (file-of file)
        w (world-of f)]
    (cond
      (nil? w) (call-inner file :truncate size)
      (:crashed? w) IOERR-TRUNCATE
      (draw? root (get w :crash-ppm 0)) (do (crash! root) IOERR-TRUNCATE)
      :else (let [cur (file-size file)]
              (when (< size cur) (save-undo! f file size (- cur size)))
              (call-inner file :truncate size)))))

(defn- x-sync [file flags]
  (let [{:keys [root path] :as f} (file-of file)
        w (world-of f)]
    (cond
      (nil? w) (call-inner file :sync flags)
      (:crashed? w) IOERR-FSYNC
      (draw? root (get w :crash-ppm 0)) (do (crash! root) IOERR-FSYNC)
      (draw? root (get w :fsync-ppm 0)) (do (count-fault! root :fsync) IOERR-FSYNC)
      :else (do (swap! worlds update-in [root :undo] dissoc path) OK))))

(defn- x-shm-lock [file offset n flags]
  (let [{:keys [root] :as f} (file-of file)
        w (world-of f)]
    ;; Offset 0 is WAL_WRITE_LOCK, the lock `begin immediate` takes in WAL mode.
    (if (and w (zero? offset) (= (bit-or SHM-LOCK SHM-EXCLUSIVE) (bit-and flags (bit-or SHM-LOCK SHM-EXCLUSIVE)))
             (draw? root (get w :busy-ppm 0)))
      (do (count-fault! root :busy) BUSY)
      (call-inner file :shm-lock offset n flags))))

(defn- x-shm-unmap [file delete]
  ;; A dead process deletes nothing: the next open must find the old wal-index.
  (call-inner file :shm-unmap (if (:crashed? (world-of (file-of file))) 0 delete)))

(defn- x-close [file]
  (let [id (file-id file)
        rc (call-inner file :close)]
    (swap! files dissoc id)
    rc))

(defn- guarded
  "F as a callback body: an exception that escaped into SQLite would return 0,
  which SQLite reads as success, so it becomes SQLITE_IOERR and is kept."
  [f]
  (fn [& args]
    (try (apply f args)
         (catch Throwable e
           (swap! worlds assoc ::last-error e)
           IOERR))))

(def ^:private methods-for
  "Our io methods over the unix methods at native address ADDR: unix's own
  function pointers for every call the model leaves alone, so those cost no
  callback, and ours for the ones it changes."
  (memoize
   (fn [addr]
     (let [arena (ffi/global-arena)
           m (ffi/alloc arena methods-size 8)]
       (ffi/write-array m :byte (ffi/read-array (view (ffi/segment addr) methods-size) :byte methods-size))
       ;; iVersion 2: the WAL methods, without xFetch, so SQLite never maps a
       ;; file and every page goes through xRead and xWrite.
       (ffi/write m :int 2 0)
       (ffi/write m :pointer ffi/null 136)
       (ffi/write m :pointer ffi/null 144)
       (doseq [[k f] {:close x-close :write x-write :truncate x-truncate :sync x-sync
                      :shm-lock x-shm-lock :shm-unmap x-shm-unmap}
               :let [[argtypes ret] (sig k)]]
         (ffi/write m :pointer (ffi/callback arena (guarded f) argtypes ret) (io k)))
       m))))

(def ^:private installed
  (delay
    (sq/version)
    (let [arena (ffi/global-arena)
          find-vfs (ffi/cfn "sqlite3_vfs_find" [:pointer] :pointer)
          register (ffi/cfn "sqlite3_vfs_register" [:pointer :int] :int)
          unix (view (find-vfs ffi/null) vfs-size)
          unix-open (ffi/cfn (ffi/read unix :pointer 40) [:pointer :pointer :pointer :int :pointer] :int)
          unix-delete (ffi/cfn (ffi/read unix :pointer 48) [:pointer :pointer :int] :int)
          off (* 8 (quot (+ (ffi/read unix :int 4) 7) 8))
          vfs (ffi/alloc arena vfs-size 8)
          x-open (fn [_ zname file flags out-flags]
                   (let [rc (unix-open unix zname file flags out-flags)
                         methods (ffi/read (view file 8) :pointer)]
                     (when-not (ffi/null? methods)
                       (let [path (when-not (ffi/null? zname) (ffi/ptr->string zname))
                             id (swap! next-id inc)]
                         (ffi/write (view file (+ off 8)) :int64 id off)
                         (swap! files assoc id {:path path :root (some-> path root-of)
                                                :unix (unix-fns (ffi/address methods))})
                         (ffi/write (view file 8) :pointer (methods-for (ffi/address methods)) 0)))
                     rc))
          x-delete (fn [_ zname sync-dir]
                     (let [path (ffi/ptr->string zname)
                           root (root-of path)]
                       (if (and root (get-in @worlds [root :crashed?]))
                         IOERR-DELETE
                         (do (when root (swap! worlds update-in [root :undo] dissoc path))
                             (unix-delete unix zname sync-dir)))))
          ;; SQLite's WAL salts and temp names come from xRandomness; a counter
          ;; keeps them, and so the bytes on disk, the same in every run.
          rand-state (atom 0)
          x-random (fn [_ n out]
                     (let [o (view out n)]
                       (dotimes [i n] (ffi/write o :byte (unchecked-byte (swap! rand-state inc)) i))
                       n))]
      (reset! id-offset off)
      (ffi/write-array vfs :byte (ffi/read-array unix :byte vfs-size))
      (ffi/write vfs :int (+ off 8) 4)
      (ffi/write vfs :pointer ffi/null 16)
      (ffi/write vfs :pointer (ffi/string->ptr arena vfs-name) 24)
      (ffi/write vfs :pointer (ffi/callback arena (guarded x-open) [:pointer :pointer :pointer :int :pointer] :int) 40)
      (ffi/write vfs :pointer (ffi/callback arena (guarded x-delete) [:pointer :pointer :int] :int) 48)
      (ffi/write vfs :pointer (ffi/callback arena (guarded x-random) [:pointer :int :pointer] :int) 104)
      (ffi/write vfs :pointer (ffi/callback arena (fn [_ us] us) [:pointer :int] :int) 112)
      (let [rc (register vfs 0)]
        (when-not (zero? rc) (throw (ex-info "sqlite3_vfs_register failed" {:rc rc}))))
      vfs-name)))

(defn register!
  "Put the files under ROOT (a directory path) under fault injection, every
  fault decided by DRAW and the ppm in OPTS (see the namespace doc). Faults
  start disarmed. Returns the VFS name to open the world's databases with."
  [root draw opts]
  @installed
  (swap! worlds assoc (str root) (merge {:draw draw :armed? false :crashed? false :stats {} :undo {}}
                                        (select-keys opts [:crash-ppm :short-write-ppm :enospc-ppm :fsync-ppm :busy-ppm])))
  vfs-name)

(defn unregister! [root] (swap! worlds dissoc (str root)) nil)

(defn arm!
  "Whether ROOT's faults fire from now on."
  [root on?]
  (swap! worlds assoc-in [(str root) :armed?] (boolean on?))
  nil)

(defn cut-power!
  "The process under ROOT dies now, between two of its writes."
  [root]
  (crash! (str root))
  nil)

(defn crashed? [root] (boolean (get-in @worlds [(str root) :crashed?])))

(defn stats
  "ROOT's injected faults so far by kind (:crash :short-write :enospc :fsync :busy)."
  [root]
  (get-in @worlds [(str root) :stats] {}))

(defn last-error
  "The last exception a callback turned into SQLITE_IOERR, if any."
  []
  (::last-error @worlds))

(defn- crash-image
  "What a power cut leaves of a file whose bytes are now NOW and whose undo
  ENTRIES lead back to what xSync made durable: the durable bytes, except that
  each 512-byte sector a logged write touched may have reached the disk anyway,
  in any order, as KEEP? decides for each."
  ^bytes [^bytes now entries keep?]
  (let [cap (reduce (fn [c {:keys [off ^bytes old size]}] (max c (+ off (alength old)) size)) (alength now) entries)
        durable (java.util.Arrays/copyOf now (int cap))
        dlen (reduce (fn [_ {:keys [off ^bytes old size]}]
                       (System/arraycopy old 0 durable (int off) (alength old))
                       size)
                     (alength now) (rseq entries))
        nlen (alength now)
        dirty (into (sorted-set) (mapcat (fn [{:keys [off n]}] (range (* 512 (quot off 512)) (+ off n) 512))) entries)
        kept (filterv (fn [s] (and (< s nlen) (keep?))) dirty)
        len (reduce (fn [len s] (max len (min nlen (+ s 512)))) dlen kept)
        out (java.util.Arrays/copyOf durable (int len))]
    (when (> len dlen) (java.util.Arrays/fill out (int dlen) (int len) (byte 0)))
    (doseq [s kept
            :let [end (min nlen (+ s 512))]]
      (System/arraycopy now s out s (- end s)))
    out))

(defn recover!
  "After a crash and once ROOT's connections are closed, put each file in the
  state a power cut leaves (see `crash-image`) and let ROOT write again."
  [root]
  (let [root (str root)
        {:keys [draw undo]} (get @worlds root)
        ;; A coin per sector almost never keeps a whole commit, so a quarter of
        ;; the cuts keep every sector and a quarter none.
        keep? (case (int (draw 0 4))
                0 (constantly true)
                1 (constantly false)
                #(pos? (draw 0 2)))]
    (doseq [[path entries] (sort-by key undo)
            :let [f (java.io.File. ^String path)]
            :when (.exists f)]
      (let [img (crash-image (java.nio.file.Files/readAllBytes (.toPath f)) entries keep?)]
        (with-open [raf (java.io.RandomAccessFile. f "rw")]
          (.setLength raf 0)
          (.write raf img))))
    (swap! worlds update root assoc :undo {} :crashed? false)
    nil))
