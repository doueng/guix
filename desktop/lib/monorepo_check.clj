(ns monorepo-check
  "Pure affected-target planning for Tier 1 fast pre-land checks across the
  ~/guix monorepo.

  Scans BUILD.bazel files directly (~10 ms) to build the exact cross-package
  dependency graph, maps changed paths to affected Bazel packages (plus
  transitive reverse dependents), and decides whether `make lint` is needed
  (only when non-projects/ files changed)."
  (:require [babashka.fs :as fs]
            [clojure.set :as set]
            [clojure.string :as str]))

(def root-build-files
  #{"MODULE.bazel" "MODULE.bazel.lock" ".bazelrc" ".bazelignore" "BUILD.bazel" "guix-tools.lock.json"})

(def root-build-prefixes
  ["platforms/" "tools/"])

(defn root-build-path?
  "True when PATH changes global Bazel rules, toolchains, or lock state."
  [path]
  (or (contains? root-build-files path)
      (boolean (some #(str/starts-with? path %) root-build-prefixes))))

(defn parse-build-deps
  "Extract referenced package paths (e.g. \"projects/virke\", \"desktop/build/j313-sched\")
  from a BUILD.bazel file's TEXT, excluding SELF-PKG."
  [self-pkg text]
  (let [refs (for [[_ pkg] (re-seq #"\"//((?:projects|desktop/build)/[^\":]+):" (str text))]
               pkg)
        uses-malm? (boolean (re-find #"\"//tools/malm:defs\.bzl\"" (str text)))]
    (disj (cond-> (set refs)
            uses-malm? (conj "projects/malm"))
          self-pkg)))

(defn- build-texts
  "The text of each BUILD.bazel under ROOT's projects/ and desktop/build/, by package."
  [root]
  (into {} (map (fn [f] [(str (fs/relativize root (fs/parent f))) (slurp (str f))]))
        (concat (when (fs/directory? (fs/path root "projects"))
                  (fs/glob (fs/path root "projects") "*/BUILD.bazel"))
                (when (fs/directory? (fs/path root "desktop" "build"))
                  (fs/glob (fs/path root "desktop" "build") "**/BUILD.bazel")))))

(defn- only-files?
  "True when BUILD.bazel TEXT calls nothing but rules that list files. Any other
  name may be a macro that makes tests, so it counts as having some."
  [text]
  (every? #{"load" "package" "exports_files" "filegroup" "glob"}
          (map second (re-seq #"(\w+)\s*\(" text))))

(defn- testless
  "The packages of TEXTS under ROOT with no tests in them or in a package below."
  [root texts]
  (set (for [[pkg text] texts
             :when (and (only-files? text)
                        (every? #(only-files? (slurp (str %))) (fs/glob (fs/path root pkg) "**/BUILD.bazel")))]
         pkg)))

(defn discover-graph
  "Scan ROOT for BUILD.bazel files under projects/ and desktop/build/.
  Returns {:packages #{pkg ...} :testless #{pkg ...} :forward {pkg #{dep-pkg ...}}}."
  [root]
  (let [texts (build-texts root)]
    {:packages (set (keys texts))
     :testless (testless root texts)
     :forward (into {} (map (fn [[pkg text]] [pkg (parse-build-deps pkg text)])) texts)}))

(defn- excluded-tags
  "The test tags that .bazelrc text BAZELRC leaves out under --config=CONFIG."
  [bazelrc config]
  (->> (re-seq (re-pattern (str "(?m)^test:" config " .*--test_tag_filters=(\\S+)")) bazelrc)
       last second str
       (#(str/split % #","))
       (keep #(second (re-matches #"-(.+)" %)))
       set))

(defn builder-skips
  "The packages under TARGETS with tests that --config=CONFIG runs on the laptop
  and guix-builder leaves out, sorted. A pass there says nothing about them.
  Bazel does not mention them, and a package counts when its BUILD.bazel names
  such a tag anywhere, so this may name one too many."
  [root config targets]
  (let [rc (slurp (str (fs/path root ".bazelrc")))
        tags (set/difference (excluded-tags rc (str "builder-" config)) (excluded-tags rc config))
        covers? (fn [target pkg]
                  (let [[_ dir deep?] (re-matches #"//(.*?)(/?\.\.\.)?(?::.*)?" target)]
                    (or (= dir pkg) (and deep? (or (= "" dir) (str/starts-with? pkg (str dir "/")))))))]
    (vec (sort (for [[pkg text] (build-texts root)
                     :when (and (some #(str/includes? text (str "\"" % "\"")) tags)
                                (some #(covers? % pkg) targets))]
                 pkg)))))

(defn reverse-deps
  "Invert FORWARD {pkg #{dep ...}} into {dep #{dependent ...}}."
  [forward]
  (reduce-kv (fn [acc pkg deps]
               (reduce (fn [m d] (update m d (fnil conj #{}) pkg)) acc deps))
             {}
             forward))

(defn reverse-closure
  "Transitive closure of SEEDS following REVERSE-MAP {dep #{dependent ...}}."
  [reverse-map seeds]
  (loop [seen (set seeds)
         frontier (vec seeds)]
    (if (empty? frontier)
      seen
      (let [cur (peek frontier)
            nexts (remove seen (get reverse-map cur #{}))]
        (recur (into seen nexts) (into (pop frontier) nexts))))))

(defn doc-only-path?
  "True when PATH is pure documentation/metadata that cannot affect Bazel builds or tests."
  [path]
  (boolean (re-find #"(?i)(?:^|/)(?:README[^/]*|LICENSE[^/]*|CHANGELOG[^/]*|AGENTS\.md|CLAUDE\.md)$|\.md$" (str path))))

(defn path->package
  "Return the most specific Bazel package in PACKAGES containing PATH, or nil.
  Pure documentation files inside a package return nil so doc edits do not
  trigger builds of the package and its reverse dependents."
  [packages path]
  (when-not (doc-only-path? path)
    (let [matches (filter #(or (= path %) (str/starts-with? path (str % "/"))) packages)]
      (when (seq matches)
        (apply max-key count matches)))))

(defn lint-domain
  "Coarse lint domain for a non-projects/ path, used for cone disjointness."
  [path]
  (cond
    (or (str/ends-with? path ".scm") (str/starts-with? path "modules/")) :lint/scheme
    (str/starts-with? path "desktop/configs/") :lint/configs
    (str/starts-with? path "desktop/build/checks/") :lint/checks
    (str/starts-with? path "desktop/build/chrome/") :lint/chrome
    (str/starts-with? path "docs/") :lint/docs
    (#{"Makefile" "AGENTS.md"} path) :lint/root
    :else :lint/desktop))

(defn needs-lint?
  "True when PATH lives outside projects/ and should trigger `make lint`."
  [path]
  (and (not (str/blank? path))
       (not (str/starts-with? path "projects/"))))

(defn plan
  "Compute the Tier 1 check plan from GRAPH (discover-graph), CHANGED file
  paths, and options {:project :verify? :no-lint? :all?}.
  Returns {:bazel-targets [...] :bazel-config \"fast\"|\"verify\" :run-lint? bool
           :lint-files [...] :cone #{...} :noop? bool
           :direct-packages [...] :affected-packages [...]}."
  [{:keys [packages testless forward]} changed {:keys [project verify? no-lint? all?]}]
  (let [changed (->> changed (remove str/blank?) distinct vec)
        rev-map (reverse-deps forward)
        proj-pkg (when (and project (not (str/blank? project)))
                   (let [p (if (str/includes? project "/") project (str "projects/" project))]
                     (when (contains? packages p) p)))
        all-bazel? (or all? (boolean (some root-build-path? changed)))
        direct (->> (concat (keep #(path->package packages %) changed)
                            (when proj-pkg [proj-pkg]))
                    set)
        affected (if all-bazel?
                   packages
                   (reverse-closure rev-map direct))
        ;; `bazel test` exits 4 when its targets hold no test at all.
        targets (if all-bazel?
                  ["//..."]
                  (mapv #(str "//" % "/...") (sort (remove (or testless #{}) affected))))
        lint-files (if (or no-lint? all?)
                     []
                     (vec (filter needs-lint? changed)))
        run-lint? (and (not no-lint?)
                       (or all? (boolean (seq lint-files))))
        cone (cond-> (if all-bazel? #{:all} (set affected))
               all? (conj :all)
               (seq lint-files) (into (map lint-domain lint-files)))]
    {:bazel-targets targets
     :bazel-config (if verify? "verify" "fast")
     :run-lint? run-lint?
     :lint-files lint-files
     :cone cone
     :noop? (and (empty? targets) (not run-lint?))
     :direct-packages (vec (sort direct))
     :affected-packages (vec (sort affected))}))

(def grpc-cache {:host "guix-builder.tailbf68ad.ts.net" :port 9092})
(def probe-timeout-ms 200)

(defn reachable?
  "True when HOST:PORT accepts a TCP connection within TIMEOUT-MS in all. The
  connect runs in a future because its own timeout does not cover name lookup,
  which can hang for seconds offline."
  [{:keys [host port]} timeout-ms]
  (deref (future
           (try
             (with-open [s (java.net.Socket.)]
               (.connect s (java.net.InetSocketAddress. ^String host (int port)) (int timeout-ms))
               true)
             (catch Exception _ false)))
         timeout-ms false))

(defn cache-config
  "The Bazel --config that picks the cache. Bazel's gRPC client fails the build
  when the server is absent, so remote is chosen only after a probe answers."
  [{:keys [local?]} probe]
  (if (and (not local?) (probe)) "remote" "local"))

(defn pass-file
  "The file whose presence says that guix-builder passed TARGETS under CONFIG at
  jj commit COMMIT. A commit id covers every tracked file, so nothing can have
  changed under a pass."
  [commit config targets]
  (str (fs/path (or (System/getenv "XDG_CACHE_HOME") (str (System/getProperty "user.home") "/.cache"))
                "monorepo-check"
                (str commit "-" config "-" (format "%08x" (hash (vec (sort targets))))))))

(def ^:private keep-passes-ms (* 7 24 3600 1000))

(defn record-pass!
  "Create pass FILE and drop the ones too old to be asked for again."
  [file]
  (let [dir (fs/create-dirs (fs/parent file))
        cutoff (- (System/currentTimeMillis) keep-passes-ms)]
    (doseq [old (fs/list-dir dir)
            :when (< (try (.toMillis (fs/last-modified-time old)) (catch Exception _ cutoff)) cutoff)]
      (fs/delete-if-exists old))
    (spit file "")))

(defn parse-args
  "Parse CLI arguments for desktop/bin/monorepo-check."
  [args]
  (loop [[a & more :as all] args acc {:targets []}]
    (cond
      (empty? all) acc
      (= a "--verify") (recur more (assoc acc :verify? true))
      (= a "--fast") (recur more (assoc acc :verify? false))
      (= a "--no-lint") (recur more (assoc acc :no-lint? true))
      (= a "--all") (recur more (assoc acc :all? true))
      (= a "--dry-run") (recur more (assoc acc :dry-run? true))
      (= a "--local") (recur more (assoc acc :local? true))
      (= a "--builder") (recur more (assoc acc :builder? true))
      (= a "--builder-first") (recur more (assoc acc :builder-first? true))
      (= a "--no-runner") (recur more (assoc acc :no-runner? true))
      (= a "--rev") (recur (rest more) (assoc acc :rev (first more)))
      (= a "--base") (recur (rest more) (assoc acc :base (first more)))
      (= a "--project") (recur (rest more) (assoc acc :project (first more)))
      (= a "--repo") (recur (rest more) (assoc acc :repo (first more)))
      (str/starts-with? a "--rev=") (recur more (assoc acc :rev (subs a 6)))
      (str/starts-with? a "--base=") (recur more (assoc acc :base (subs a 7)))
      (str/starts-with? a "--project=") (recur more (assoc acc :project (subs a 10)))
      (str/starts-with? a "--repo=") (recur more (assoc acc :repo (subs a 7)))
      (str/starts-with? a "//") (recur more (update acc :targets conj a))
      :else (recur more (assoc acc :unknown a)))))
