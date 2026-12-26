#!/usr/bin/env snabb
(ns monorepo-check-test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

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
        (is (= "fast" (:bazel-config p)))
        (doseq [d (:direct-packages p)
                r (mc/reverse-closure rev #{d})]
          (is (or (= ["//..."] (:bazel-targets p))
                  (not (re-find #"_test|test_suite" (slurp (str repo "/" r "/BUILD.bazel"))))
                  (some #{(str "//" r "/...")} (:bazel-targets p)))))
        (when (and (seq changed) (every? #(str/starts-with? % "projects/") changed))
          (is (false? (:run-lint? p))))))
    (testing "property sweep reached every planning branch"
      (is (= #{:noop :projects-only-skips-lint :guix-only-skips-bazel
               :root-build-runs-all :mixed-runs-both}
             @reached)))))

(def gen-tree
  "Package dir -> the BUILD.bazel rules in it, and which package a change touches."
  (let [dirs ["desktop/build/a" "desktop/build/a/n" "desktop/build/a/n/m" "desktop/build/ab" "projects/b"]
        rules {:files "filegroup(\n    name = \"f\",\n    srcs = glob([\"*.clj\"]),\n)\n"
               :test "sh_test(name = \"t\", srcs = [\"t.sh\"])\n"
               :macro "[malm_checks(name = n) for n in [\"x\"]]\n"}]
    (gen/let [used (gen/not-empty (gen/set (gen/elements dirs)))
              kinds (gen/vector (gen/frequency [[3 (gen/return [])] [4 (gen/return [:files])] [1 (gen/return [:test])]
                                                [1 (gen/return [:files :macro])]])
                                (count used))
              at (gen/choose 0 (dec (count used)))]
      {:tree (zipmap (sort used) kinds) :rules rules :changed (nth (vec (sort used)) at)})))

(deftest property-a-change-is-tested-unless-its-packages-hold-no-tests
  (let [reached (atom #{})
        holds? (fn [{:keys [tree rules changed]}]
                 (let [tmp (str (fs/create-temp-dir {:prefix "testless"}))
                       tests? (boolean (some (fn [[d kinds]] (and (some #{:test :macro} kinds)
                                                                  (or (= d changed) (str/starts-with? d (str changed "/")))))
                                             tree))]
                   (try
                     (doseq [[d kinds] tree]
                       (fs/create-dirs (fs/path tmp d))
                       (spit (str tmp "/" d "/BUILD.bazel") (apply str "package(default_visibility = [])\n" (map rules kinds))))
                     (let [p (mc/plan (mc/discover-graph tmp) [(str changed "/x.clj")] {})]
                       (swap! reached conj (cond (not tests?) :no-tests
                                                 (some #{:test :macro} (tree changed)) :own-tests
                                                 :else :tests-only-below))
                       (and (= (if tests? [(str "//" changed "/...")] []) (:bazel-targets p))
                            (= (str/starts-with? changed "desktop/") (:run-lint? p))
                            (= [changed] (:affected-packages p))))
                     (finally (fs/delete-tree tmp)))))
        r (tc/quick-check 200 (prop/for-all [c gen-tree] (holds? c))
                          :seed (some-> (System/getenv "PROP_SEED") parse-long))]
    (is (true? (:result r)) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:no-tests :own-tests :tests-only-below} @reached) (str "seed " (:seed r)))))

(deftest property-builder-skips-names-each-laptop-only-package-a-target-covers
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

(deftest property-the-laptop-tests-only-what-the-builder-did-not-pass-and-does-all-the-lint
  (let [seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/nanoTime))
        rng (java.util.Random. seed)
        pick #(nth % (.nextInt rng (count %)))
        reached (atom #{})
        tmp (str (fs/create-temp-dir {:prefix "monorepo-check-lanes"}))
        log (str tmp "/.jj/ran")
        jj! (fn [& args] (apply p/shell {:dir tmp :out :string :err :string} "jj" args))
        script! (fn [path text]
                  (fs/create-dirs (fs/parent (str tmp "/" path)))
                  (spit (str tmp "/" path) text)
                  (fs/set-posix-file-permissions (str tmp "/" path) "rwxr-xr-x"))
        check (fn [slot builder-exit laptop-exit & args]
                (spit log "")
                (let [{:keys [exit]} (apply p/shell {:dir tmp :out :string :err :string :continue true
                                                     :extra-env {"XDG_CACHE_HOME" (str tmp "/.jj/cache")
                                                                 "VARV_HEAVY_SLOT" slot
                                                                 "RAN" log "BUILDER_EXIT" builder-exit "LAPTOP_EXIT" laptop-exit}}
                                            "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp args)]
                  {:exit exit :ran (vec (fs/read-all-lines log))}))]
    (try
      (jj! "git" "init")
      (spit (str tmp "/MODULE.bazel") "module(name = \"t\")\n")
      (fs/copy (str repo "/.bazelrc") (str tmp "/.bazelrc"))
      (fs/create-dirs (str tmp "/projects/a"))
      (spit (str tmp "/projects/a/BUILD.bazel") "sh_test(name = \"t\")\n")
      (script! "desktop/bin/builder-ci" "#!/bin/sh\necho builder >> $RAN\nexit $BUILDER_EXIT\n")
      (script! "desktop/bin/bazel-runner" "#!/bin/sh\necho laptop >> $RAN\nexit $LAPTOP_EXIT\n")
      (script! "desktop/build/checks/lint.bb" "(spit (System/getenv \"RAN\") \"lint\\n\" :append true)\n")
      (jj! "commit" "-m" "init")
      (jj! "bookmark" "create" "master" "-r" "@-")
      ;; The script visits every lane state once, whatever the seed; random steps follow.
      (loop [n 0 code 0 docs 0 passed #{} trace []]
        (when (< n 40)
          (let [[scripted scripted-exit] (get [[:code] [:there 0] [:here] [:there] [:docs] [:here] [:there 75] [:there 0] [:here]
                                               [:local] [:first] [:first-in-slot] [:code] [:first-in-slot] [:first 75] [:first 1] [:first 0]]
                                              n)
                op (or scripted (pick [:code :docs :there :there :here :here :local :first :first :first-in-slot]))
                builder-exit (or scripted-exit (pick [0 0 1 75]))
                laptop-exit (pick [0 0 1])
                code (if (= :code op) (inc n) code)
                docs (if (= :docs op) (inc n) docs)
                state [code docs]
                lint? (pos? docs)
                trace (conj trace [op builder-exit laptop-exit])
                known? (contains? passed state)
                want (case op
                       :there (cond (not (or known? (zero? builder-exit))) {:exit builder-exit :ran ["builder"]}
                                    :else {:exit (if lint? 75 0) :ran (if known? [] ["builder"])})
                       :first (cond
                                known? {:exit 0 :ran (if lint? ["lint"] [])}
                                (zero? builder-exit) {:exit 0 :ran (cond-> ["builder"] lint? (conj "lint"))}
                                (not= 75 builder-exit) {:exit builder-exit :ran ["builder"]}
                                :else {:exit laptop-exit :ran (cond-> ["builder" "laptop"] (and lint? (zero? laptop-exit)) (conj "lint"))})
                       (:here :local :first-in-slot) (let [tests? (or (= :local op) (not known?))
                                                           ok? (or (not tests?) (zero? laptop-exit))]
                                                      {:exit (if ok? 0 laptop-exit)
                                                       :ran (cond-> [] tests? (conj "laptop") (and ok? lint?) (conj "lint"))})
                       nil)]
            (case op
              :code (spit (str tmp "/projects/a/x.zig") (str "pub const x = " code ";\n"))
              :docs (spit (str tmp "/desktop/notes.txt") (str docs "\n"))
              (is (= want (apply check (if (= :first-in-slot op) "1" "") builder-exit laptop-exit
                                  (case op :there ["--builder"] :local ["--local"] (:first :first-in-slot) ["--builder-first"] nil)))
                  (str "PBT_SEED=" seed " " trace)))
            (swap! reached conj (cond (and known? (= :here op)) (if lint? :only-lint-here :nothing-here)
                                      (and known? (= :there op)) :already-passed
                                      (and (= :here op) (seq passed)) :edited-since
                                      (and known? (#{:first :first-in-slot} op)) (if lint? [op :only-lint] [op :nothing])
                                      (= :first op) [op (case builder-exit 0 :passes-there 75 :falls-back :fails-there)]
                                      :else op))
            (recur (inc n) code docs
                   (cond-> passed (and (#{:there :first} op) (zero? builder-exit)) (conj state))
                   trace))))
      (is (set/subset? #{:nothing-here :only-lint-here :already-passed :edited-since :there :local :first-in-slot
                         [:first :only-lint] [:first-in-slot :only-lint] [:first :passes-there] [:first :falls-back] [:first :fails-there]}
                       @reached)
          (str "PBT_SEED=" seed))
      (println "lanes reached" (sort-by str @reached) "seed" seed)
      (finally (fs/delete-tree tmp)))))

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
      (spit (str tmp "/projects/a/BUILD.bazel") "sh_test(name = \"t\")\n")
      (spit (str tmp "/projects/b/BUILD.bazel") "sh_test(name = \"t\", deps = [\"//projects/a:lib\"])\n")
      (jj! "commit" "-m" "init")
      (jj! "bookmark" "create" "master" "-r" "@-")
      (spit (str tmp "/projects/a/x.zig") "pub const x = 1;\n")
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp "--dry-run")]
        (is (zero? exit) (str out err))
        (is (str/includes? out "config=fast"))
        (is (str/includes? out "lint=false"))
        (is (str/includes? out "//projects/a/..."))
        (is (str/includes? out "//projects/b/...")))
      (fs/create-dirs (str tmp "/desktop/bin"))
      (spit (str tmp "/desktop/bin/builder-ci")
            "#!/bin/sh\nexec jj --ignore-working-copy file show -r \"$2\" projects/a/x.zig\n")
      (fs/set-posix-file-permissions (str tmp "/desktop/bin/builder-ci") "rwxr-xr-x")
      (spit (str tmp "/projects/a/x.zig") "pub const x = 2;\n")
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true
                                             :extra-env {"XDG_CACHE_HOME" (str tmp "/.jj/cache")}}
                                            "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp
                                            "--builder" "--rev" "@-" "//projects/a/...")]
        (is (zero? exit) (str out err))
        (is (str/includes? out "x = 2") (str out err)))
      (fs/create-dirs (str tmp "/projects/m"))
      (spit (str tmp "/projects/m/BUILD.bazel") "tags = [\"apple-m1\"]\n")
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp
                                            "--builder" "//projects/a/..." "//projects/m/...")]
        (is (= 75 exit) (str out err))
        (is (str/includes? out "projects/m") (str out err)))
      (fs/delete-tree (str tmp "/projects/m"))
      (jj! "commit" "-m" "edit a")
      (jj! "new" "master" "-m" "landed meanwhile")
      (spit (str tmp "/projects/b/y.zig") "pub const y = 1;\n")
      (jj! "bookmark" "set" "master" "-r" "@")
      (jj! "new" "description(substring:\"edit a\")")
      (let [{:keys [out]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                   "snabb" (str repo "/desktop/bin/monorepo-check") "--repo" tmp "--dry-run")]
        (is (str/includes? out "//projects/a/...") out))
      (let [{:keys [exit out err]} (p/shell {:dir tmp :out :string :err :string :continue true}
                                            "snabb" (str repo "/desktop/bin/monorepo-check")
                                            "--repo" tmp "--rev" "nosuchrev" "--dry-run")]
        (is (pos? exit) (str out err))
        (is (not (str/includes? out "no affected targets")) out)
        (is (str/includes? err "nosuchrev") err))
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
