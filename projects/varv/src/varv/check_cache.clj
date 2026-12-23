(ns varv.check-cache
  "Content-addressed per-namespace test cache with static Clojure require-closure
  analysis. Unchanged test namespaces (and their transitive source dependencies)
  are skipped across workspaces once a green verdict is recorded under
  ~/.cache/varv/cas/test-ns."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private cache-version "v1")

(defn cache-dir
  "Directory storing per-namespace green verdict stamps."
  []
  (str (fs/path (or (System/getenv "XDG_CACHE_HOME")
                    (fs/path (System/getProperty "user.home") ".cache"))
                "varv" "cas" "test-ns")))

(defn- which-real [cmd]
  (some-> (fs/which cmd) fs/real-path str))

(defn- file->ns-sym [base f]
  (let [rel (str (fs/relativize base f))]
    (when (or (str/ends-with? rel ".clj") (str/ends-with? rel ".cljc"))
      (-> rel
          (str/replace #"\.cljc?$" "")
          (str/replace "/" ".")
          (str/replace "_" "-")
          symbol))))

(defn- extract-requires
  "Return the set of namespace symbols required by the (ns ...) form in TEXT."
  [text]
  (try
    (let [form (edn/read-string {:default (fn [_ v] v)} text)]
      (if (and (seq? form) (= 'ns (first form)))
        (letfn [(walk-spec [prefix spec]
                  (cond
                    (symbol? spec)
                    #{(if prefix (symbol (str prefix "." spec)) spec)}

                    (and (sequential? spec) (symbol? (first spec)))
                    (let [[head & more] spec]
                      (if (and (seq more) (not (keyword? (first more))))
                        ;; Prefix list: [foo [bar :as b] baz]
                        (let [p (if prefix (str prefix "." head) (str head))]
                          (into #{} (mapcat #(walk-spec p %)) more))
                        #{(if prefix (symbol (str prefix "." head)) head)}))

                    :else #{}))]
          (into #{}
                (for [clause (drop 2 form)
                      :when (and (sequential? clause) (#{:require :require-macros :use} (first clause)))
                      spec (rest clause)
                      sym (walk-spec nil spec)]
                  sym)))
        #{}))
    (catch Exception _ #{})))

(defn- tool-sig []
  (str/join "|" (map which-real ["snabb" "jj" "git" "sqlite3"])))

(defn- file-sha256
  "SHA-256 hex digest of a file's raw bytes."
  [f]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (.update md (fs/read-all-bytes f))
    (format "%064x" (BigInteger. 1 (.digest md)))))

(defn scan-graph
  "Scan src/ and test/ under ROOT and return {:files {ns-sym path} :deps {ns-sym #{ns-sym}} :hashes (atom {path sha})}."
  [root]
  (let [bases (filter fs/directory? [(fs/path root "src") (fs/path root "test")])
        entries (for [base bases
                      f (fs/glob base "**/*.{clj,cljc}")
                      :when (fs/regular-file? f)
                      :let [sym (file->ns-sym base f)]
                      :when sym]
                  [sym (str f)])
        files (into {} entries)
        deps (into {}
                   (for [[sym path] files]
                     [sym (into #{} (filter files) (extract-requires (slurp path)))]))]
    {:files files :deps deps :hashes (atom {}) :tool-sig (tool-sig)}))

(defn transitive-deps
  "Transitive set of local namespaces reachable from NS-SYM in GRAPH (inclusive)."
  [{:keys [deps]} ns-sym]
  (loop [seen #{} queue [ns-sym]]
    (if-let [cur (first queue)]
      (if (seen cur)
        (recur seen (rest queue))
        (recur (conj seen cur) (into (vec (rest queue)) (remove seen (get deps cur)))))
      seen)))

(def ^:private extra-globs
  "Non-Clojure resource globs read by specific test namespaces so edits to those
  data/config files invalidate the right test namespaces."
  {"varv.sim-test" ["test/varv/sim/**" "dev/faults.edn"]
   "varv.workflow-test" ["src/varv/workflows/**" "principles/**"]
   "varv.web-test" ["src/varv/web/**" "config/**"]
   "varv.docs-test" ["docs/**"]
   "varv.super-test" ["config/**" "src/varv/workflows/**"]
   "varv.super-property-test" ["config/**"]
   "varv.session-test" ["config/**"]
   "varv.host-test" ["config/**"]
   "varv.eval-test" ["eval/**" "config/**"]
   "varv.prereview-test" ["src/varv/workflows/**"]
   "varv.comments-test" ["src/varv/workflows/**"]
   "varv.test-runner-test" ["bb.edn"]})

(defn- resolve-extra-files [root ns-sym]
  (let [globs (concat (get extra-globs (str ns-sym))
                      ;; Conservative: any *-mbt-test reads verify/quint/*.qnt
                      (when (str/ends-with? (str ns-sym) "-mbt-test")
                        ["verify/quint/**"]))]
    (sort (into #{}
                (for [g globs
                      f (fs/glob root g {:hidden true})
                      :when (fs/regular-file? f)]
                  (str f))))))

(defn- cached-file-hash [hashes f]
  (or (get @hashes f)
      (let [h (file-sha256 f)]
        (swap! hashes assoc f h)
        h)))

(defn ns-key
  "SHA-256 content key for test namespace NS-SYM under ROOT, hashing only its
  transitive Clojure closure, declared resource globs, tools and BUDGET.
  Memoizes per-file digests inside GRAPH so hashing 60+ namespaces reads each
  source file only once."
  [root graph ns-sym & {:keys [budget] :or {budget "default"}}]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")
        closure (transitive-deps graph ns-sym)
        code-files (keep (:files graph) closure)
        all-files (sort (distinct (concat code-files (resolve-extra-files root ns-sym))))
        root-path (fs/path root)
        hashes (or (:hashes graph) (atom {}))
        tsig (or (:tool-sig graph) (tool-sig))]
    (.update md (.getBytes (str cache-version "\u0000" ns-sym "\u0000" budget "\u0000" tsig) "UTF-8"))
    (doseq [f all-files
            :when (fs/regular-file? f)
            :let [rel (str (fs/relativize root-path f))
                  fh (cached-file-hash hashes f)]]
      (.update md (.getBytes (str "\u0000" rel "\u0000" fh) "UTF-8")))
    (format "%064x" (BigInteger. 1 (.digest md)))))

(defn stamp-path [ns-sym key]
  (str (fs/path (cache-dir) (str (str/replace (str ns-sym) #"[^a-zA-Z0-9._-]" "_") "-" key))))

(defn cached?
  "Whether NS-SYM has a recorded passing stamp for KEY."
  [ns-sym key]
  (fs/exists? (stamp-path ns-sym key)))

(defn record-pass!
  "Atomically record a green verdict for NS-SYM at KEY."
  [ns-sym key]
  (let [dst (stamp-path ns-sym key)
        tmp (str dst "." (random-uuid))]
    (fs/create-dirs (fs/parent dst))
    (spit tmp (str (java.time.Instant/now) "\n"))
    (fs/move tmp dst {:replace-existing true :atomic-move true})
    dst))

(defn affected-test-namespaces
  "Test namespaces in GRAPH whose transitive closure or extra globs touch any
  path in CHANGED-FILES (repo-relative paths)."
  [root graph test-nss changed-files]
  (let [changed (set (map str changed-files))
        root-path (fs/path root)]
    (vec (for [ns-sym test-nss
               :let [closure (transitive-deps graph ns-sym)
                     files (into #{}
                                 (map #(str (fs/relativize root-path %)))
                                 (concat (keep (:files graph) closure)
                                         (resolve-extra-files root ns-sym)))]
               :when (some files changed)]
           ns-sym))))
