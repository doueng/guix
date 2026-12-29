(ns bazel-bases
  "Bazel output bases whose workspace directory is gone, stale repository
  download-cache entries, and their safe removal."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [disk-prune])
  (:import [java.nio.file Files LinkOption]
           [java.nio.file.attribute BasicFileAttributes]))

(def shutdown-timeout-ms 30000)
(def default-download-max-idle-days 30)
(def ^:private download-algos #{"sha256" "sha1" "sha384" "sha512"})
(def ^:private hex-digest-re #"^[0-9a-f]{40,128}$")

(defn default-root []
  (str (or (System/getenv "XDG_CACHE_HOME") (str (fs/home) "/.cache"))
       "/bazel/_bazel_" (System/getProperty "user.name")))

(defn- md5-hex [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "MD5") (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn readme-workspace [text]
  (some->> (first (str/split-lines (str text)))
           (re-matches #"WORKSPACE: (/.+)")
           second))

(defn workspace-of
  "The workspace BASE belongs to, or nil when BASE is not provably Bazel's own
  output base for it. Bazel names a base after the MD5 of its workspace path, so
  install/, cache/, custom --output_base directories and damaged READMEs all
  fail this test and are never candidates for removal."
  [base]
  (let [readme (fs/path base "README")]
    (when (and (fs/directory? base {:nofollow-links true}) (fs/regular-file? readme))
      (let [ws (readme-workspace (slurp (str readme)))]
        (when (and ws (= (str (fs/file-name base)) (md5-hex ws)))
          ws)))))

(defn orphan? [base]
  (boolean (when-let [ws (workspace-of base)]
             (not (fs/exists? ws {:nofollow-links true})))))

(defn orphans
  "[{:path :workspace :bytes}] for each orphaned base directly under ROOT."
  [root]
  (->> (when (fs/directory? root) (sort (map str (fs/list-dir root))))
       (filter orphan?)
       (pmap (fn [base]
               {:path base :workspace (workspace-of base) :bytes (disk-prune/bytes-on-disk base)}))
       vec))

(defn- shutdown!
  "Stop BASE's server. False when it is busy: --noblock_for_lock makes Bazel exit
  nonzero instead of waiting for a running command."
  [bazel base]
  (let [proc (p/process [bazel (str "--output_base=" base) "--noblock_for_lock" "shutdown"]
                        {:dir (str (fs/parent base)) :in "" :out :discard :err :discard})
        res (deref proc shutdown-timeout-ms nil)]
    (when-not res (p/destroy-tree proc))
    (and (some? res) (zero? (:exit res)))))

(defn remove!
  "Shut down BASE's server and delete BASE. Returns {:path} or {:path :error}."
  [bazel base]
  (try
    (cond
      (not (orphan? base)) {:path base :error "it is not an orphaned output base"}
      (not (shutdown! bazel base)) {:path base :error "its Bazel server is busy or did not stop"}
      (not (orphan? base)) {:path base :error "its workspace exists again"}
      :else
      (do
        ;; Bazel makes output directories read-only. Only directories change mode:
        ;; files may be hard links shared with the disk cache.
        (p/sh "find" (str base) "-xdev" "-type" "d" "!" "-perm" "-u+rwx" "-exec" "chmod" "u+rwx" "{}" "+")
        (let [{:keys [exit err]} (p/sh "rm" "-rf" "--one-file-system" "--" (str base))]
          (if (zero? exit) {:path base} {:path base :error (str/trim err)}))))
    (catch Exception e {:path base :error (ex-message e)})))

(defn download-cache-dir
  "Bazel's content-addressable repository download cache under output_user_root ROOT.
  Bazel has no built-in GC for this directory (unlike cache/repos/v1/contents)."
  [root]
  (str (fs/path root "cache" "repos" "v1" "content_addressable")))

(defn- path-last-used-ms [p]
  (let [attrs (Files/readAttributes (fs/path p) BasicFileAttributes
                                    (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))]
    (max (.toMillis (.lastModifiedTime attrs))
         (.toMillis (.lastAccessTime attrs)))))

(defn- entry-last-used-ms
  "Newest of mtime and atime across ENTRY-DIR and its direct children.
  Bazel touches mtime on every download-cache hit; taking max(mtime, atime)
  covers both hit-touches and reads under Linux relatime."
  [entry-dir]
  (let [children (try (vec (fs/list-dir entry-dir)) (catch Exception _ []))
        times (keep #(try (path-last-used-ms %) (catch Exception _ nil))
                    (cons entry-dir children))]
    (if (seq times) (apply max times) Long/MAX_VALUE)))

(defn download-entry?
  "True when PATH is a real <algo>/<hex> directory directly inside ROOT's
  content_addressable download cache (never following symlinks)."
  [root path]
  (let [cas (fs/normalize (fs/absolutize (fs/path (download-cache-dir root))))
        p (fs/normalize (fs/absolutize (fs/path path)))
        algo-dir (fs/parent p)]
    (boolean
     (and algo-dir
          (= cas (fs/parent algo-dir))
          (contains? download-algos (str (fs/file-name algo-dir)))
          (re-matches hex-digest-re (str (fs/file-name p)))
          (fs/directory? p {:nofollow-links true})))))

(defn stale-downloads
  "[{:path :bytes :last-used-ms}] for each download-cache entry under ROOT
  unused for at least :max-idle-days (default 30) relative to :now-ms."
  ([root] (stale-downloads root {}))
  ([root {:keys [max-idle-days now-ms]
          :or {max-idle-days default-download-max-idle-days}}]
   (if (<= (long max-idle-days) 0)
     []
     (let [cas (download-cache-dir root)
           now (long (or now-ms (System/currentTimeMillis)))
           cutoff (- now (* (long max-idle-days) 86400000))]
       (if-not (fs/directory? cas {:nofollow-links true})
         []
         (->> (sort (map str (fs/list-dir cas)))
              (filter #(and (contains? download-algos (str (fs/file-name %)))
                            (fs/directory? % {:nofollow-links true})))
              (mapcat #(sort (map str (fs/list-dir %))))
              (filter #(download-entry? root %))
              (keep (fn [entry]
                      (let [used (entry-last-used-ms entry)]
                        (when (< used cutoff)
                          {:path entry
                           :bytes (disk-prune/bytes-on-disk entry)
                           :last-used-ms used}))))
              vec))))))

(defn remove-download!
  "Safely delete a single content_addressable/<algo>/<hex> entry under ROOT.
  Returns {:path} or {:path :error}."
  [root entry]
  (try
    (if-not (download-entry? root entry)
      {:path entry :error "it is not a Bazel download-cache entry"}
      (do
        (p/sh "find" (str entry) "-xdev" "-type" "d" "!" "-perm" "-u+rwx" "-exec" "chmod" "u+rwx" "{}" "+")
        (let [{:keys [exit err]} (p/sh "rm" "-rf" "--one-file-system" "--" (str entry))]
          (if (zero? exit) {:path entry} {:path entry :error (str/trim err)}))))
    (catch Exception e {:path entry :error (ex-message e)})))

(defn prune-downloads!
  "Remove all stale download-cache entries under ROOT. Returns {:removed :bytes :errors}."
  ([root] (prune-downloads! root {}))
  ([root opts]
   (let [stale (stale-downloads root opts)
         results (mapv (fn [{:keys [path bytes]}]
                         (assoc (remove-download! root path) :bytes bytes))
                       stale)
         ok (remove :error results)
         errs (filterv :error results)]
     {:removed (count ok)
      :bytes (reduce + 0 (map :bytes ok))
      :errors errs})))
