#!/usr/bin/env snabb
(ns bazel-runner-test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(def repo-dir repo)
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[bazel-runner :as br])

(deftest property-sticky-affinity-and-path-rewriting
  (let [rng (java.util.Random. 20261225)
        reached (atom #{})]
    (dotimes [i 120]
      (let [slots (+ 1 (.nextInt rng 4))
            wdir (str "/tmp/workers/T" i "-1")
            rdir (str "/tmp/pool/guix-" (mod i slots))
            ord (br/slot-order wdir slots)]
        (is (= slots (count ord)))
        (is (= (set (range slots)) (set ord)))
        (is (= (first ord) (br/preferred-slot wdir slots)))
        (is (= ord (br/slot-order wdir slots)))
        (when (> slots 1) (swap! reached conj :multi-slot))
        (when (= 0 (first ord)) (swap! reached conj :slot-0))
        (when (= 1 (first ord)) (swap! reached conj :slot-1))
        (let [err-line (str rdir "/projects/segel/src/main.zig:42: error: oops")
              rewritten (br/rewrite-line err-line rdir wdir)]
          (is (= (str wdir "/projects/segel/src/main.zig:42: error: oops") rewritten))
          (is (not (str/includes? rewritten rdir))))))
    (testing "poolable command classification"
      (is (true? (br/poolable-bazel-cmd? ["test" "--config=fast" "//projects/varv/..."])))
      (is (true? (br/poolable-bazel-cmd? ["--max_idle_secs=180" "build" "//projects/segel:segel"])))
      (is (false? (br/poolable-bazel-cmd? ["run" "//projects/varv:bin"])))
      (is (false? (br/poolable-bazel-cmd? ["shutdown"])))
      (is (false? (br/poolable-bazel-cmd? ["info" "server_pid"]))))
    (testing "property sweep reached all affinity branches"
      (is (= #{:multi-slot :slot-0 :slot-1} @reached)))))

(deftest real-jj-runner-pool-invariants
  (let [tmp (str (fs/create-temp-dir {:prefix "bazel-runner-jj"}))
        repo-dir (str (fs/path tmp "repo"))
        w1 (str (fs/path tmp "w1"))
        w2 (str (fs/path tmp "w2"))
        pool-dir (str (fs/path tmp "pool"))
        fake-bazel (str (fs/path tmp "fake-bazel"))
        jj! (fn [dir & args]
              (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
                (when-not (zero? exit) (throw (ex-info (str "jj failed: " err out) {})))
                (str/trim out)))]
    (try
      (fs/create-dirs repo-dir)
      (jj! repo-dir "git" "init")
      (spit (str (fs/path repo-dir "MODULE.bazel")) "module(name = \"t\")\n")
      (spit (str (fs/path repo-dir "val.txt")) "initial\n")
      (jj! repo-dir "commit" "-m" "init")
      (jj! repo-dir "workspace" "add" "--name" "w1" "-r" "@-" w1)
      (jj! repo-dir "workspace" "add" "--name" "w2" "-r" "@-" w2)
      (spit fake-bazel
            (str "#!/usr/bin/env snabb\n"
                 "(println (str \"OUT: \" (babashka.fs/cwd) \"/src/a.zig:10: val=\" (clojure.string/trim (slurp \"val.txt\"))))\n"
                 "(binding [*out* *err*]\n"
                 "  (println (str \"ERR: \" (babashka.fs/cwd) \"/src/b.zig:20: warn\")))\n"))
      (fs/set-posix-file-permissions fake-bazel "rwxr-xr-x")

      (testing "1. uncommitted edit in w1 is snapshotted before runner switch, and paths are rewritten"
        (spit (str (fs/path w1 "val.txt")) "uncommitted-edit-1\n")
        (let [{:keys [exit out err]} (p/shell {:dir w1 :out :string :err :string :continue true
                                               :extra-env {"BAZEL" fake-bazel
                                                           "BAZEL_RUNNER_DIR" pool-dir}}
                                              "snabb" (str repo "/desktop/bin/bazel-runner")
                                              "test" "//...")]
          (is (zero? exit) (str out err))
          (is (str/includes? out "val=uncommitted-edit-1") out)
          (is (str/includes? out (str (br/canonical w1) "/src/a.zig:10:")) out)
          (is (not (str/includes? out pool-dir)) out)
          (is (str/includes? err (str (br/canonical w1) "/src/b.zig:20:")) err)
          (is (not (str/includes? err pool-dir)) err)))

      (testing "2. sticky slot fallback when preferred slot is flock-held"
        (let [slug (br/repo-slug repo-dir)
              pref (br/preferred-slot w2 2)
              other (mod (inc pref) 2)
              held (br/acquire-slot! pool-dir slug w2 2)]
          (try
            (is (= pref (:slot held)))
            (let [second-slot (br/acquire-slot! pool-dir slug w2 2)]
              (try
                (is (= other (:slot second-slot)) "falls back to secondary slot when preferred is locked")
                (finally
                  (br/release-slot! second-slot))))
            (finally
              (br/release-slot! held)))))
      (finally
        (fs/delete-tree tmp)))))

(defn- jj! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
    (when-not (zero? exit) (throw (ex-info (str "jj failed: " err out) {:args args})))
    (str/trim out)))

(defn- script! [path & lines]
  (spit path (str/join "\n" (cons "#!/bin/sh" lines)))
  (fs/set-posix-file-permissions path "rwxr-xr-x")
  path)

(defn- with-repo
  "Call F with a fresh repository on main, Worker workspaces :a and :b on it, and an empty pool dir."
  [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "bazel-runner-leak"}))
        at #(str (fs/path tmp %))]
    (try
      (fs/create-dirs (at "repo"))
      (jj! (at "repo") "git" "init")
      (spit (at "repo/MODULE.bazel") "module(name = \"t\")\n")
      (spit (at "repo/val.txt") "0\n")
      (jj! (at "repo") "commit" "-m" "init")
      (jj! (at "repo") "bookmark" "create" "main" "-r" "@-")
      (doseq [w ["a" "b"]] (jj! (at "repo") "workspace" "add" "--name" w "-r" "main" (at w)))
      (f {:tmp tmp :at at :repo (at "repo") :pool (at "pool")})
      (finally (fs/delete-tree tmp)))))

(defn- leaked
  "Commits nobody owns: a Worker describes what it keeps, so an undescribed
  commit is some workspace's working copy, and no change has two versions."
  [repo]
  (jj! repo "--ignore-working-copy" "log" "--no-graph"
       "-r" "(description(exact:'') ~ root() ~ working_copies()) | divergent()"
       "-T" "change_id.shortest(8) ++ if(empty, ' empty') ++ if(divergent, ' divergent') ++ '\n'"))

(def ^:private gen-steps
  "Steps of two Workers sharing the pool. :park moves a clean workspace back to
  main, as the merge train does between landings, and each case ends by running
  from a parked workspace that then moves on, the state a leak needs."
  (let [who (gen/elements ["a" "b"])
        step (gen/tuple (gen/elements [:edit :commit :park :run :run :run-writes]) who)]
    (gen/let [steps (gen/vector step 0 8) w who]
      (into steps [[:edit w] [:run w] [:commit w] [:park w] [:run-writes w] [:park w] [:run w]]))))

(deftest property-the-pool-leaves-no-commit-behind
  (let [reached (atom #{})
        run-case
        (fn [steps]
          (with-repo
            (fn [{:keys [at repo pool]}]
              (let [reads (script! (at "reads") (str "cat val.txt > " (at "seen")))
                    writes (script! (at "writes") (str "cat val.txt > " (at "seen")) "echo locked >> MODULE.bazel")
                    n (atom 0)
                    dirty? #(not= "true" (jj! (at %) "log" "--no-graph" "-r" "@" "-T" "empty"))]
                (every?
                 (fn [[op w]]
                   (let [val (at (str w "/val.txt"))
                         ran (case op
                               :edit (do (spit val (str (swap! n inc) "\n")) true)
                               :commit (do (when (dirty? w) (jj! (at w) "commit" "-m" (str "work " (swap! n inc)))) true)
                               :park (do (when-not (dirty? w) (jj! (at w) "new" "main")) true)
                               (do (swap! reached conj op (if (dirty? w) :on-edits :on-empty-copy))
                                   (br/run-in-pool! {:worker-dir (at w) :pool-dir pool :bazel-args ["test" "//..."]
                                                     :bazel-bin (if (= op :run) reads writes)})
                                   (= (slurp val) (slurp (at "seen")))))]
                     (and ran (str/blank? (leaked repo)))))
                 steps)))))
        res (tc/quick-check 40 (prop/for-all [steps gen-steps] (run-case steps))
                            :seed (or (some-> (System/getenv "BAZEL_RUNNER_SEED") parse-long) (System/currentTimeMillis)))]
    (is (:pass? res) (str "seed " (:seed res) " shrunk to " (pr-str (get-in res [:shrunk :smallest]))))
    (is (= #{:run :run-writes :on-edits :on-empty-copy} @reached))))

(defn- wait-for [what pred]
  (let [deadline (+ (System/currentTimeMillis) 60000)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) (throw (ex-info (str "timed out waiting for " what) {}))
            :else (do (p/shell "sleep" "0.05") (recur))))))

(deftest a-run-that-waited-for-its-slot-uses-the-workers-latest-commit
  (with-repo
    (fn [{:keys [at repo pool]}]
      (let [holds (script! (at "holds") (str "touch " (at "held")) (str "while [ ! -e " (at "go") " ]; do sleep 0.05; done"))
            reads (script! (at "reads") (str "cat val.txt > " (at "seen")))
            run (fn [w bazel]
                  (p/process {:dir (at w) :out :string :err :string
                              :extra-env {"BAZEL" bazel "BAZEL_RUNNER_DIR" pool}}
                             "snabb" (str repo-dir "/desktop/bin/bazel-runner") "--slots" "1" "test" "//..."))
            holder (run "a" holds)
            _ (wait-for "the holder" #(fs/exists? (at "held")))
            _ (spit (at "b/val.txt") "before\n")
            waiter (run "b" reads)
            lock (str (first (fs/glob pool "*.lock")))
            inode (str/trim (:out (p/shell {:out :string} "stat" "-c" "%i" lock)))]
        (wait-for "the second run to queue"
                  #(some (fn [l] (and (str/includes? l "->") (str/includes? l (str ":" inode " "))))
                         (str/split-lines (slurp "/proc/locks"))))
        (spit (at "b/val.txt") "after\n")
        (jj! (at "b") "status")
        (spit (at "go") "")
        (is (zero? (:exit @holder)) (:err @holder))
        (is (zero? (:exit @waiter)) (:err @waiter))
        (is (= "after\n" (slurp (at "seen"))))
        (is (= "" (leaked repo)))))))

(deftest bazel-shim-pools-secondary-workspaces-and-preserves-subdirs
  (with-repo
    (fn [{:keys [at repo pool]}]
      (let [real-dir (at "real-bin")
            shim-dir (at "shim-bin")
            _ (fs/create-dirs real-dir)
            _ (fs/create-dirs shim-dir)
            _ (fs/create-dirs (at "repo/sub/pkg"))
            _ (fs/create-dirs (at "repo/desktop/bin"))
            _ (fs/create-sym-link (at "repo/desktop/bin/bazel-runner") (str repo-dir "/desktop/bin/bazel-runner"))
            _ (fs/create-sym-link (str shim-dir "/bazel") (str repo-dir "/desktop/bin/bazel"))
            _ (spit (at "repo/sub/pkg/msg.txt") "from-sub\n")
            _ (jj! repo "commit" "-m" "add subdir and runner link")
            _ (jj! repo "bookmark" "set" "main" "-r" "@-")
            _ (fs/create-dirs (at "repo/.jj-workspaces"))
            agy-ws (at "repo/.jj-workspaces/agy-shim-test")
            _ (jj! repo "workspace" "add" "--name" "agy-shim-test" "-r" "main" agy-ws)
            _ (script! (str real-dir "/bazel")
                       "printf 'CWD=%s ARGS=%s\\n' \"$PWD\" \"$*\"")
            env-path (str shim-dir ":" real-dir ":" (System/getenv "PATH"))
            run-shim (fn [dir & args]
                       (apply p/shell {:dir dir :out :string :err :string :continue true
                                       :extra-env {"PATH" env-path "BAZEL_RUNNER_DIR" pool}}
                              (str shim-dir "/bazel") args))]
        (testing "primary checkout bypasses the runner pool"
          (let [{:keys [exit out err]} (run-shim repo "test" "//...")]
            (is (zero? exit) (str out err))
            (is (str/includes? out (str "CWD=" (br/canonical repo))) out)
            (is (not (fs/exists? pool)) "primary checkout must not touch the runner pool")))
        (testing "non-poolable subcommands and explicit --output_base bypass"
          (let [{:keys [exit out err]} (run-shim agy-ws "info" "server_pid")]
            (is (zero? exit) (str out err))
            (is (str/includes? out (str "CWD=" (br/canonical agy-ws))) out)
            (is (not (fs/exists? pool))))
          (let [{:keys [exit out err]} (run-shim agy-ws "--output_base=/tmp/custom" "test" "//...")]
            (is (zero? exit) (str out err))
            (is (str/includes? out "ARGS=--output_base=/tmp/custom test //...") out)
            (is (not (fs/exists? pool)))))
        (testing "secondary workspace root routes through the runner pool"
          (let [{:keys [exit out err]} (run-shim agy-ws "test" "//sub/pkg/...")]
            (is (zero? exit) (str out err))
            (is (str/includes? out (str "CWD=" (br/canonical agy-ws))) out)
            (is (not (str/includes? out pool)) out)
            (is (seq (fs/glob pool "*.lock")) "runner pool slot was actually used")))
        (testing "subdirectory inside secondary workspace runs in matching subdir of the slot"
          (let [{:keys [exit out err]} (run-shim (str agy-ws "/sub/pkg") "test" ":all")]
            (is (zero? exit) (str out err))
            (is (str/includes? out (str "CWD=" (br/canonical agy-ws) "/sub/pkg")) out)
            (is (str/includes? out "ARGS=test :all") out)))))))

(deftest property-lock-digest-slot-scoring-ordering
  (let [reached (atom #{})
        gen-case (gen/let [n (gen/choose 2 4)
                           want-lock (gen/elements ["lockA" "lockB"])
                           want-commit (gen/elements ["c1" "c2"])
                           want-worker (gen/elements ["/w/1" "/w/2"])
                           slots (gen/vector
                                  (gen/hash-map
                                   :warm? gen/boolean
                                   :lock-digest (gen/elements ["lockA" "lockB" nil])
                                   :last-commit (gen/elements ["c1" "c2" "c3"])
                                   :last-worker (gen/elements ["/w/1" "/w/2" "/w/3"]))
                                  n)]
                   {:want {:lock-digest want-lock :commit want-commit :worker-dir want-worker}
                    :slots slots})
        classify (fn [m w]
                   (cond
                     (not (:warm? m)) :cold
                     (and (:lock-digest w) (:lock-digest m) (not= (:lock-digest w) (:lock-digest m))) :lock-differs
                     (= (:commit w) (:last-commit m)) :same-commit
                     (= (:worker-dir w) (:last-worker m)) :same-worker
                     :else :warm))
        rank {:same-commit 4 :same-worker 3 :warm 2 :cold 1 :lock-differs 0}
        res (tc/quick-check
             100
             (prop/for-all [{:keys [want slots]} gen-case]
               (let [classes (mapv #(classify % want) slots)
                     scores (mapv #(br/score-slot % want) slots)]
                 (swap! reached into classes)
                 (every? true?
                         (for [i (range (count slots)) j (range (count slots))]
                           (let [ci (rank (classes i)) cj (rank (classes j))]
                             (cond
                               (> ci cj) (> (scores i) (scores j))
                               (< ci cj) (< (scores i) (scores j))
                               :else (= (scores i) (scores j))))))))
             :seed (or (some-> (System/getenv "BAZEL_RUNNER_SEED") parse-long) 20261229))]
    (is (:pass? res) (pr-str res))
    (is (= #{:same-commit :same-worker :warm :cold :lock-differs} @reached))))

(deftest real-jj-lock-digest-isolates-differing-locks-across-slots
  (with-repo
    (fn [{:keys [at repo pool]}]
      (let [record (script! (at "record")
                            (str "printf '%s\\n' \"$PWD\" >> " (at "runs")))
            slot-of (fn [] (last (str/split-lines (slurp (at "runs")))))]
        (spit (at "repo/MODULE.bazel.lock") "{\"v\":1}\n")
        (jj! repo "commit" "-m" "add lock v1")
        (jj! repo "bookmark" "set" "main" "-r" "@-")
        (jj! (at "a") "new" "main")
        (jj! (at "b") "new" "main")
        ;; Give b a distinct MODULE.bazel.lock so it should avoid trashing a's warm slot.
        (spit (at "b/MODULE.bazel.lock") "{\"v\":2}\n")
        ;; Also add workspace c on the same lock v1 as a.
        (jj! repo "workspace" "add" "--name" "c" "-r" "main" (at "c"))
        (is (not= (br/lock-digest (at "a")) (br/lock-digest (at "b"))))
        (is (= (br/lock-digest (at "a")) (br/lock-digest (at "c"))))
        (is (zero? (br/run-in-pool! {:worker-dir (at "a") :pool-dir pool :bazel-bin record :bazel-args ["test" "//..."]})))
        (let [slot-a (slot-of)]
          (is (zero? (br/run-in-pool! {:worker-dir (at "b") :pool-dir pool :bazel-bin record :bazel-args ["test" "//..."]})))
          (let [slot-b (slot-of)]
            (is (not= slot-a slot-b) "differing lock should take the cold slot instead of trashing lock v1's warm slot")
            (is (zero? (br/run-in-pool! {:worker-dir (at "c") :pool-dir pool :bazel-bin record :bazel-args ["test" "//..."]})))
            (is (= slot-a (slot-of)) "another workspace on lock v1 should land on lock v1's warm slot")
            (is (zero? (br/run-in-pool! {:worker-dir (at "b") :pool-dir pool :bazel-bin record :bazel-args ["test" "//..."]})))
            (is (= slot-b (slot-of)) "lock v2 workspace should stay on lock v2's warm slot")))
        (is (= "" (leaked repo)))))))

(deftest bazel-shim-does-not-loop-with-heavy-shims-and-reports-slot-wait
  (with-repo
    (fn [{:keys [at repo pool]}]
      (let [heavy-dir (at "heavy-shims")
            local-dir (at "local-bin")
            real-dir (at "real-bin")
            _ (doseq [d [heavy-dir local-dir real-dir]] (fs/create-dirs d))
            ;; Minimal replica of heavy-shims/bazel ahead of desktop/bin/bazel on PATH (v168).
            _ (script! (str heavy-dir "/bazel")
                       (str "shim_dir=" heavy-dir)
                       "real="
                       "old_ifs=$IFS; IFS=:"
                       "for d in $PATH; do"
                       "  [ \"$d\" = \"$shim_dir\" ] && continue"
                       "  if [ -x \"$d/bazel\" ] && [ ! -d \"$d/bazel\" ]; then real=\"$d/bazel\"; break; fi"
                       "done"
                       "IFS=$old_ifs"
                       "[ -n \"$real\" ] || { echo 'varv-heavy-shim: bazel not found on PATH' >&2; exit 127; }"
                       "if [ -n \"${VARV_HEAVY_SLOT:-}\" ]; then exec \"$real\" \"$@\"; fi"
                       "exec \"$real\" \"$@\"")
            _ (fs/create-sym-link (str local-dir "/bazel") (str repo-dir "/desktop/bin/bazel"))
            _ (script! (str real-dir "/bazel") "printf 'REAL-OK %s\\n' \"$*\"")
            env-path (str heavy-dir ":" local-dir ":" real-dir ":" (System/getenv "PATH"))]
        (testing "v168: desktop/bin/bazel skips heavy-shims/bazel when VARV_HEAVY_SLOT=1 BAZEL_NO_RUNNER=1"
          (let [{:keys [exit out err]}
                (p/shell {:dir (at "a") :out :string :err :string :continue true
                          :extra-env {"PATH" env-path
                                      "VARV_HEAVY_SLOT" "1"
                                      "BAZEL_NO_RUNNER" "1"
                                      "BAZEL" ""}}
                         (str heavy-dir "/bazel") "cquery" "//...")]
            (is (zero? exit) (str out err))
            (is (= "REAL-OK cquery //..." (str/trim out)))))
        (testing "v168: bazel-runner finds real bazel even with both wrappers ahead on PATH"
          (is (= (str real-dir "/bazel") (br/find-real-bazel nil env-path))))
        (testing "v167: slot contention reports holder on stderr and honors BAZEL_RUNNER_WAIT_S"
          (let [holds (script! (at "holds") (str "touch " (at "held")) (str "while [ ! -e " (at "go") " ]; do sleep 0.05; done"))
                holder (p/process {:dir (at "a") :out :string :err :string
                                   :extra-env {"BAZEL" holds "BAZEL_RUNNER_DIR" pool}}
                                  "snabb" (str repo-dir "/desktop/bin/bazel-runner") "--slots" "1" "test" "//...")]
            (try
              (wait-for "holder to acquire slot" #(fs/exists? (at "held")))
              (let [{:keys [exit err]}
                    (p/shell {:dir (at "b") :out :string :err :string :continue true
                              :extra-env {"BAZEL" (str real-dir "/bazel")
                                          "BAZEL_RUNNER_DIR" pool
                                          "BAZEL_RUNNER_WAIT_S" "1"}}
                             "snabb" (str repo-dir "/desktop/bin/bazel-runner") "--slots" "1" "test" "//...")]
                (is (= 75 exit) err)
                (is (str/includes? err "waiting for slot") err)
                (is (str/includes? err "held by pid") err)
                (is (str/includes? err "timed out after 1s") err))
              (finally
                (spit (at "go") "")
                @holder))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
