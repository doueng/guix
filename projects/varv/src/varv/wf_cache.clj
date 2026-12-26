(ns varv.wf-cache
  "Workflow check-cache fingerprinting and storage, placed in :varv_base so both
  varv.workflow, varv.tools, and varv.super.merge-train can require it statically
  without layer inversions."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [varv.sysenv :as sysenv]))

(defn state-root []
  (str (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_STATE_HOME") (fs/expand-home "~/.local/state")))
                "workflows")))

(defn- sha256 [s]
  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(def check-cache-ttl-ms
  "How long a verified passing :check result for an unchanged jj tree stays
  reusable, avoiding back-to-back duplicate heavy runs between implement and wf attest."
  (* 30 60 1000))

(defn- check-cache-dir []
  (str (fs/path (state-root) "check-cache")))

(defn- jj-tree-id [dir ignore-wc?]
  (when (and dir (fs/exists? (fs/path dir ".jj")))
    (try
      (let [args (cond-> ["jj"] ignore-wc? (conj "--ignore-working-copy")
                         true (into ["log" "--no-graph" "-r" "@" "-T" "commit_id"]))
            {:keys [exit out]} (apply p/shell {:dir dir :out :string :err :discard :continue true} args)]
        (when (zero? exit) (not-empty (str/trim out))))
      (catch Exception _ nil))))

(defn tree-fingerprint
  "Content identity of the jj working tree at DIR plus any jj repo linked under
  DIR/deps. Returns nil outside a jj repo so non-jj temp dirs never reuse cache."
  [dir]
  (when-let [tid (jj-tree-id dir false)]
    (let [deps-dir (fs/path dir "deps")
          deps (when (fs/directory? deps-dir)
                 (into (sorted-map)
                       (for [entry (sort-by #(str (fs/file-name %)) (fs/list-dir deps-dir))
                             :let [real (try (str (fs/real-path entry)) (catch Exception _ nil))
                                   dtid (when real (jj-tree-id real true))]
                             :when dtid]
                         [(str (fs/file-name entry)) dtid])))]
      {:tree-id tid :deps (or deps {})})))

(defn- repo-identity
  [dir]
  (let [jj-repo (fs/path dir ".jj" "repo")]
    (try
      (cond
        (fs/regular-file? jj-repo)
        (let [target (str/trim (slurp (str jj-repo)))]
          (str (fs/canonicalize (if (fs/absolute? target) target (fs/path (fs/parent jj-repo) target)))))
        (fs/directory? jj-repo)
        (str (fs/canonicalize jj-repo))
        :else
        (str (fs/normalize (str dir))))
      (catch Exception _ (str (fs/normalize (str dir)))))))

(defn check-cache-key
  "Cache key for passing command CMD in DIR at tree fingerprint FP. Keys on the
  shared jj repository identity rather than workspace path so sibling Workers on
  the same tree share green check results."
  [dir cmd fp]
  (let [env-sig (str/join "|" (map #(or (sysenv/getenv %) "") ["PATH" "ZIG" "MALM" "GUIX_ENVIRONMENT"]))]
    (sha256 (pr-str [(repo-identity dir) cmd fp env-sig]))))

(defn check-cache-lookup
  "Cached passing output {:out :err :at :tree-id} for CMD in DIR at FP, or nil
  when absent, expired, or bypassed via WF_FRESH=1."
  [dir cmd fp]
  (when (and fp (not= "1" (sysenv/getenv "WF_FRESH")))
    (let [f (fs/path (check-cache-dir) (str (check-cache-key dir cmd fp) ".edn"))]
      (when (fs/regular-file? f)
        (try
          (let [m (edn/read-string (slurp (str f)))
                age (- (System/currentTimeMillis) (long (or (:at m) 0)))]
            (when (and (= 0 (:exit m)) (<= 0 age check-cache-ttl-ms))
              m))
          (catch Exception _ nil))))))

(defn check-cache-store!
  "Record a passing run of CMD in DIR at unchanged tree fingerprint FP."
  [dir cmd out err fp]
  (when fp
    (try
      (let [d (check-cache-dir)
            f (str (fs/path d (str (check-cache-key dir cmd fp) ".edn")))
            tmp (str f "." (System/nanoTime) ".tmp")]
        (fs/create-dirs d)
        (spit tmp (pr-str {:at (System/currentTimeMillis) :exit 0 :cmd cmd :tree-id (:tree-id fp)
                           :out (str out) :err (str err)}))
        (fs/move tmp f {:replace-existing true}))
      (catch Exception _ nil))))
