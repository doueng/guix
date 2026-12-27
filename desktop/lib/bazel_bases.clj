(ns bazel-bases
  "Bazel output bases whose workspace directory is gone, and their safe removal."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [disk-prune]))

(def shutdown-timeout-ms 30000)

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
