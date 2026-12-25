#!/usr/bin/env snabb
;; Tests for desktop/lib/monorepo_check.clj and desktop/bin/monorepo-check:
;;   1. Static graph invariant against the real monorepo BUILD.bazel files
;;   2. Property-based tests (with reach assertions) on reverse-closure and planning
;;   3. Thin real-boundary integration test against a temporary jj repository
(ns monorepo-check-test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]))

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[monorepo-check :as mc])

(deftest real-monorepo-graph-invariants
  (let [{:keys [packages forward]} (mc/discover-graph repo)
        rev (mc/reverse-deps forward)]
    (testing "discovers core monorepo projects and desktop Zig helpers"
      (is (contains? packages "projects/virke"))
      (is (contains? packages "projects/malm"))
      (is (contains? packages "projects/segel"))
      (is (contains? packages "projects/varv"))
      (is (contains? packages "desktop/build/roder")))
    (testing "every discovered dependency edge points to an existing package"
      (doseq [[pkg deps] forward
              dep deps]
        (is (contains? packages dep) (str pkg " references unknown package " dep))))
    (testing "editing virke transitively affects snabb, segel, kaj, tern, skal, and roder"
      (let [aff (mc/reverse-closure rev #{"projects/virke"})]
        (doseq [p ["projects/virke" "projects/snabb" "projects/segel"
                   "projects/kaj" "projects/tern" "projects/skal" "desktop/build/roder"]]
          (is (contains? aff p) (str "missing reverse dep " p)))))
    (testing "editing malm transitively affects Malm consumers"
      (let [aff (mc/reverse-closure rev #{"projects/malm"})]
        (doseq [p ["projects/malm" "projects/kaj" "projects/segel"
                   "projects/utkik" "projects/spejare" "desktop/build/roder"]]
          (is (contains? aff p) (str "missing malm consumer " p)))))))

(deftest property-plan-soundness-and-tier1-isolation
  ;; Deterministic pseudo-random property sweep with reach assertions.
  (let [graph (mc/discover-graph repo)
        pkgs (vec (sort (:packages graph)))
        rev (mc/reverse-deps (:forward graph))
        rng (java.util.Random. 20261224)
        reached (atom #{})]
    (dotimes [_ 200]
      (let [mode (.nextInt rng 5)
            changed (case mode
                      0 []
                      1 [(str (nth pkgs (.nextInt rng (count pkgs))) "/src/foo.zig")]
                      2 ["modules/engstrand/system/builder.scm"]
                      3 ["MODULE.bazel"]
                      4 [(str (nth pkgs (.nextInt rng (count pkgs))) "/src/a.zig")
                         "desktop/bin/doctor"])
            p (mc/plan graph changed {})]
        (when (:noop? p) (swap! reached conj :noop))
        (when (and (seq (:bazel-targets p)) (not (:run-lint? p)))
          (swap! reached conj :projects-only-skips-lint))
        (when (and (empty? (:bazel-targets p)) (:run-lint? p))
          (swap! reached conj :guix-only-skips-bazel))
        (when (= ["//..."] (:bazel-targets p))
          (swap! reached conj :root-build-runs-all))
        (when (and (seq (:bazel-targets p)) (:run-lint? p))
          (swap! reached conj :mixed-runs-both))
        ;; Invariant 1: default config is always fast (Tier 1).
        (is (= "fast" (:bazel-config p)))
        ;; Invariant 2: every directly touched package and its reverse dependents are included.
        (doseq [d (:direct-packages p)
                r (mc/reverse-closure rev #{d})]
          (is (or (= ["//..."] (:bazel-targets p))
                  (some #{(str "//" r "/...")} (:bazel-targets p)))))
        ;; Invariant 3: pure projects/ edits NEVER run make lint.
        (when (and (seq changed) (every? #(str/starts-with? % "projects/") changed))
          (is (false? (:run-lint? p))))))
    (testing "property sweep reached every planning branch"
      (is (= #{:noop :projects-only-skips-lint :guix-only-skips-bazel
               :root-build-runs-all :mixed-runs-both}
             @reached)))))

(deftest property-builder-skips-names-each-laptop-only-package-a-target-covers
  ;; Oracle: the tags and target shapes are generated, and a target covers a
  ;; package by whole path segments.
  (let [rng (java.util.Random. 20261225)
        pick #(nth % (.nextInt rng (count %)))
        dirs ["projects/a" "projects/ab" "projects/b" "desktop/build/a" "desktop/build/a/n"]
        reached (atom #{})]
    (dotimes [_ 150]
      (let [tmp (str (fs/create-temp-dir {:prefix "builder-skips"}))
            tags (into {} (map (fn [d] [d (pick ["m1-only" "slow" "other" nil])])) dirs)
            config (pick ["fast" "verify"])
            targets (vec (repeatedly (inc (.nextInt rng 2))
                                     #(let [d (pick (conj dirs "projects" "desktop" ""))
                                            shape (if (contains? tags d) (pick [:deep :pkg :label]) :deep)]
                                        {:dir d :shape shape
                                         :text (case shape
                                                 :deep (if (= "" d) "//..." (str "//" d "/..."))
                                                 :pkg (str "//" d)
                                                 :label (str "//" d ":t"))})))
            segs #(remove str/blank? (str/split % #"/"))
            covered? (fn [pkg] (some (fn [{:keys [dir shape]}]
                                       (if (= :deep shape)
                                         (= (segs dir) (take (count (segs dir)) (segs pkg)))
                                         (= dir pkg)))
                                     targets))
            expected (vec (sort (filter #(and (= "m1-only" (tags %)) (covered? %)) dirs)))]
        (try
          (spit (str tmp "/.bazelrc")
                (str "test:fast --test_tag_filters=-slow\ntest:verify --test_tag_filters=-perf\n"
                     "test:builder-fast --config=fast --test_tag_filters=-slow,-m1-only\n"
                     "test:builder-verify --config=verify --test_tag_filters=-perf,-m1-only\n"))
          (doseq [[d tag] tags]
            (fs/create-dirs (fs/path tmp d))
            (spit (str tmp "/" d "/BUILD.bazel") (str "t(name = \"t\", tags = [" (when tag (pr-str tag)) "])\n")))
          (is (= expected (mc/builder-skips tmp config (mapv :text targets))) (pr-str tags targets))
          (swap! reached conj (if (seq expected) :skips :none))
          (when (some #(and (= "m1-only" (tags %)) (not (covered? %))) dirs)
            (swap! reached conj :tagged-but-not-asked))
          (finally (fs/delete-tree tmp)))))
    (is (= #{:skips :none :tagged-but-not-asked} @reached))))

(deftest every-laptop-only-test-in-the-monorepo-is-found
  ;; .bazelrc's builder filters add apple-m1. A tagged package outside the scanned
  ;; places would let a builder pass hide its tests.
  (let [files (str/split-lines (:out (p/shell {:dir repo :out :string} "jj" "--ignore-working-copy" "file" "list" "glob:**/BUILD.bazel")))
        tagged (sort (for [f files :when (and (fs/exists? (fs/path repo f)) (str/includes? (slurp (str repo "/" f)) "\"apple-m1\""))]
                       (str (fs/parent f))))]
    (is (seq tagged))
    (doseq [config ["fast" "verify"]]
      (is (= tagged (mc/builder-skips repo config ["//..."]))))))

(deftest cache-choice-follows-a-real-tcp-probe
  (with-open [server (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))]
    (let [up {:host "127.0.0.1" :port (.getLocalPort server)}
          choose #(mc/cache-config (mc/parse-args %) (fn [] (mc/reachable? up 5000)))]
      (is (= "remote" (choose ["--no-lint"])))
      (is (= "local" (choose ["--local"])) "--local wins over a reachable cache")
      (.close server)
      (is (= "local" (choose ["--no-lint"]))))))

(deftest real-jj-repo-dry-run-boundary
  (let [tmp (str (fs/create-temp-dir {:prefix "monorepo-check-jj"}))
        jj! (fn [& args]
              (let [{:keys [exit out err]} (apply p/shell {:dir tmp :out :string :err :string :continue true} "jj" args)]
                (when-not (zero? exit) (throw (ex-info (str "jj failed: " err out) {})))
                out))]
    (try
      (jj! "git" "init")
      (spit (str tmp "/MODULE.bazel") "module(name = \"t\")\n")
      (fs/copy (str repo "/.bazelrc") (str tmp "/.bazelrc"))
      (fs/create-dirs (str tmp "/projects/a"))
      (fs/create-dirs (str tmp "/projects/b"))
      (spit (str tmp "/projects/a/BUILD.bazel") "# pkg a\n")
      (spit (str tmp "/projects/b/BUILD.bazel") "deps = [\"//projects/a:lib\"]\n")
      (jj! "commit" "-m" "init")
      (jj! "bookmark" "create" "master" "-r" "@-")
      ;; Edit only projects/a: dry-run should target both //projects/a/... and //projects/b/..., lint=false.
      (spit (str tmp "/projects/a/x.zig") "pub const x = 1;\n")
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp "--dry-run")]
        (is (zero? exit) (str out err))
        (is (str/includes? out "config=fast"))
        (is (str/includes? out "lint=false"))
        (is (str/includes? out "//projects/a/..."))
        (is (str/includes? out "//projects/b/...")))
      ;; builder-ci reads @ without a snapshot, so the commit it is handed must already hold
      ;; the last edit, which nothing else has snapshotted when targets are given.
      (fs/create-dirs (str tmp "/desktop/bin"))
      (spit (str tmp "/desktop/bin/builder-ci")
            "#!/bin/sh\nexec jj --ignore-working-copy file show -r \"$2\" projects/a/x.zig\n")
      (fs/set-posix-file-permissions (str tmp "/desktop/bin/builder-ci") "rwxr-xr-x")
      (spit (str tmp "/projects/a/x.zig") "pub const x = 2;\n")
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp
                                            "--builder" "--rev" "@-" "//projects/a/...")]
        (is (zero? exit) (str out err))
        (is (str/includes? out "x = 2") (str out err)))
      ;; The same pass is not one when it left out a test that only the laptop runs.
      (fs/create-dirs (str tmp "/projects/m"))
      (spit (str tmp "/projects/m/BUILD.bazel") "tags = [\"apple-m1\"]\n")
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp
                                            "--builder" "//projects/a/..." "//projects/m/...")]
        (is (= 75 exit) (str out err))
        (is (str/includes? out "projects/m") (str out err)))
      (fs/delete-tree (str tmp "/projects/m"))
      ;; Master moves past the fork point while the edit sits committed below an empty @.
      (jj! "commit" "-m" "edit a")
      (jj! "new" "master" "-m" "landed meanwhile")
      (spit (str tmp "/projects/b/y.zig") "pub const y = 1;\n")
      (jj! "bookmark" "set" "master" "-r" "@")
      (jj! "new" "description(substring:\"edit a\")")
      (let [{:keys [out]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                   "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp "--dry-run")]
        (is (str/includes? out "//projects/a/...") out))
      ;; A jj diff that fails must fail the gate, not read as 'no affected targets'.
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check")
                                            "--repo" tmp "--rev" "nosuchrev" "--dry-run")]
        (is (pos? exit) (str out err))
        (is (not (str/includes? out "no affected targets")) out)
        (is (str/includes? err "nosuchrev") err))
      ;; An empty but successful diff stays a no-op.
      (jj! "new" "-m" "empty")
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check")
                                            "--repo" tmp "--rev" "@" "--dry-run")]
        (is (zero? exit) (str out err))
        (is (str/includes? out "no affected targets") out))
      (finally
        (fs/delete-tree tmp)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
