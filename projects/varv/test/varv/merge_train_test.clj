(ns varv.merge-train-test
  "Property-based bisection test (with reach assertions) and real-jj-repo
  integration test for varv.super.merge-train."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.super.merge-train :as mt]
            [varv.super.workspace :as ws]))

(use-fixtures :once hermetic/fixture)

(deftest ^:prop property-merge-train-bisect-lands-every-good-item-and-rejects-every-bad-one
  (props/check
   "merge train bisection" 120
   (prop/for-all [bad-pct (gen/elements [0 25 50 100])
                  n (gen/choose 1 8)
                  rolls (gen/vector (gen/choose 0 99) 8)]
     (let [items (vec (map-indexed (fn [i r] {:id (str "W" i) :bad? (< r bad-pct)}) (take n rolls)))
           {:keys [landed failed runs]}
           (mt/run-batch! items
                          (fn [subset]
                            (if (some :bad? subset)
                              {:ok? false :exit 1 :tail "failed"}
                              {:ok? true :results (into {} (for [it subset] [(:id it) {:landed (:id it)}]))})))
           good-ids (set (map :id (remove :bad? items)))
           bad-ids (set (map :id (filter :bad? items)))]
       (props/reached! :all-good-single-run (and (empty? bad-ids) (> (count items) 1) (= 1 runs)))
       (props/reached! :mixed-batch-bisected (and (seq good-ids) (seq bad-ids)))
       (props/reached! :all-bad-isolated (and (empty? good-ids) (> (count items) 1)))
       (props/reached! :single-item (= 1 (count items)))
       (and (= good-ids (set (keys landed)))
            (= bad-ids (set (keys failed)))
            ;; All-good batch runs check exactly once regardless of batch size.
            (or (seq bad-ids) (= 1 runs)))))
   :reach #{:all-good-single-run :mixed-batch-bisected :all-bad-isolated :single-item}))

(defn- hold! [lock]
  (let [proc (p/process {:err :string} "flock" lock "cat")]
    (hermetic/wait-for #(:holder (heavy/queue-now lock)))
    proc))

(defn- release! [proc]
  (.close ^java.io.OutputStream (:in proc))
  @proc)

(defn- run-merge-case
  "Run a merge check that exits LAPTOP here and BUILDER on the builder (nil: no
  builder command), over real locks. The laptop's slots, held when FULL, free up
  once the check waits for them. Returns {:ok? :ran}, RAN the places in order."
  [{:keys [full busy laptop builder]}]
  (let [tmp (str (fs/create-temp-dir {:prefix "mt-builder"}))
        lock (str (fs/path tmp "heavy.lock"))
        ran (str (fs/path tmp "ran"))
        script (fn [place exit] (str "echo " place " >> " ran "; exit " exit))
        lanes (fn [l] [l (heavy/second-lock-file l)])]
    (try
      ;; Its name makes the laptop's command a heavy one.
      (spit (str (fs/path tmp "check.sh")) (script "laptop" laptop))
      (spit ran "")
      (let [held (when full (mapv hold! (lanes lock)))
            others (when busy (mapv hold! (lanes (heavy/builder-lock-file lock))))
            r (future (mt/run-merge-check! tmp {:cmd "bash ./check.sh" :lock lock
                                                :builder (when builder (script "builder" builder))}))]
        (loop [n 0]
          (when-not (or (hermetic/wait-for #(or (realized? r) (seq (heavy/heavy-waiters lock)))) (= n 15))
            (recur (inc n))))
        (run! release! held)
        (let [ok? (:ok? (deref r 60000 {:ok? :hung}))]
          (run! release! others)
          {:ok? ok? :ran (mapv keyword (str/split-lines (str/trim (slurp ran))))}))
      (finally (fs/delete-tree tmp)))))

(def ^:private gen-merge-case
  "Any case, or one aimed at each reach claim in turn, so 40 trials meet them
  all. A builder exits 1 for a failed check, 75 for no room, 124 when timeout
  killed it, and nil is a policy that names no builder command."
  (let [failing (gen/elements [1 75 124])
        any {:full gen/boolean :busy gen/boolean :laptop (gen/elements [0 1])
             :builder (gen/one-of [(gen/return 0) failing (gen/return nil)])}
        aim (fn [m] (apply gen/hash-map (mapcat identity (merge any m))))
        [yes no pass fail] (map gen/return [true false 0 1])]
    (gen/one-of [(aim {})
                 (aim {:full yes :busy no :builder pass})
                 (aim {:full yes :busy no :builder failing :laptop pass})
                 (aim {:full yes :busy no :builder failing :laptop fail})
                 (aim {:full yes :busy yes :builder pass})
                 (aim {:full no :builder pass})])))

(deftest property-the-builder-runs-the-merge-check-only-past-a-full-laptop-and-never-fails-it
  (props/check
   "merge check on the builder" 40
   (prop/for-all [c gen-merge-case]
     (let [{:keys [full busy laptop builder]} c
           {:keys [ok? ran]} (run-merge-case c)]
       (props/reached! :passed-on-builder (= [:builder] ran))
       (props/reached! :laptop-overruled-builder (and (= [:builder :laptop] ran) ok?))
       (props/reached! :failed-on-both (and (= [:builder :laptop] ran) (not ok?)))
       (props/reached! :builder-queue-busy (and full busy builder (= [:laptop] ran)))
       (props/reached! :laptop-free (and (not full) builder (= [:laptop] ran)))
       (and (= ran (cond (or (not full) busy (nil? builder)) [:laptop]
                         (zero? builder) [:builder]
                         :else [:builder :laptop]))
            (= ok? (or (= [:builder] ran) (zero? laptop))))))
   :fast 40
   :reach #{:passed-on-builder :laptop-overruled-builder :failed-on-both :builder-queue-busy :laptop-free}
   :explain run-merge-case))

(defn- jj! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
    (when-not (zero? exit) (throw (ex-info (str "jj failed: " err out) {:args args})))
    out))

(deftest real-jj-merge-train-batches-two-workers-and-bisects-failing-one
  (let [tmp (str (fs/create-temp-dir {:prefix "mt-jj"}))
        repo (str (fs/path tmp "repo"))
        super-dir (str (fs/path tmp "super"))
        runs-log (str (fs/path tmp "check-runs.log"))]
    (try
      (fs/create-dirs repo)
      (jj! repo "git" "init")
      (spit (str (fs/path repo "base.txt")) "ok\n")
      (jj! repo "commit" "-m" "init")
      (jj! repo "bookmark" "create" "main" "-r" "@-")
      ;; Create two Worker workspaces: W1 adds a good file, W2 adds a bad sentinel file.
      (let [ws1 (ws/workspace! super-dir {:repo repo :thread "T1" :generation 1 :id "W1" :title "good"})
            ws2 (ws/workspace! super-dir {:repo repo :thread "T2" :generation 1 :id "W2" :title "bad"})
            ;; Check fails whenever bad.flag exists in the combined tree; also writes a .zig-cache file.
            merge-check (str "echo run >> " runs-log "; mkdir -p .zig-cache && echo warm > .zig-cache/ok; test ! -f bad.flag")]
        (spit (str (fs/path ws1 "good.txt")) "hello\n")
        (jj! ws1 "commit" "-m" "add good")
        (spit (str (fs/path ws2 "bad.flag")) "boom\n")
        (jj! ws2 "commit" "-m" "add bad")
        ;; Enqueue both concurrently so they coalesce into one batch, fail together, and bisect.
        (let [f1 (future (try {:ok (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws1
                                                          :landed [] :thread "T1" :merge-check merge-check :coalesce-ms 150})}
                              (catch Exception e {:err (ex-data e)})))
              f2 (future (try {:ok (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws2
                                                          :landed [] :thread "T2" :merge-check merge-check :coalesce-ms 150})}
                              (catch Exception e {:err (ex-data e)})))
              r1 @f1
              r2 @f2]
          (testing "good Worker lands and bad Worker is bounced with :merge-check-failed"
            (is (some? (get-in r1 [:ok :landed])))
            (is (= :merge-check-failed (get-in r2 [:err :error]))))
          (testing "warm .zig-cache was promoted from the passing train run"
            (is (fs/exists? (fs/path (ws/warm-cache-dir repo) ".zig-cache" "ok"))))))
      (finally
        (fs/delete-tree (ws/warm-cache-dir repo))
        (fs/delete-tree tmp)))))

(defn- all-described-commits [repo]
  (->> (jj! repo "--ignore-working-copy" "log" "--no-graph" "-r" "all() ~ root()"
            "-T" "description.first_line() ++ \"\\n\"")
       str/split-lines
       (remove str/blank?)
       frequencies))

(deftest merge-train-cleans-up-partial-dups-on-conflict-and-handles-multi-commit-stacks
  (let [tmp (str (fs/create-temp-dir {:prefix "mt-dup-clean"}))
        repo (str (fs/path tmp "repo"))
        super-dir (str (fs/path tmp "super"))
        count-desc (fn [freqs suffix]
                     (reduce + 0 (for [[k v] freqs :when (or (= k suffix) (str/ends-with? k (str "] " suffix)))] v)))]
    (try
      (fs/create-dirs repo)
      (jj! repo "git" "init")
      (spit (str (fs/path repo "shared.txt")) "base\n")
      (jj! repo "commit" "-m" "init")
      (jj! repo "bookmark" "create" "main" "-r" "@-")
      ;; Part 1: 2-commit stack (W1) coalesced with a non-conflicting Worker (W2) lands cleanly via heads(...) dup-head.
      (let [ws1 (ws/workspace! super-dir {:repo repo :thread "T1" :generation 1 :id "W1" :title "stack"})
            ws2 (ws/workspace! super-dir {:repo repo :thread "T2" :generation 1 :id "W2" :title "peer"})]
        (spit (str (fs/path ws1 "step1.txt")) "one\n")
        (jj! ws1 "commit" "-m" "w1 step 1")
        (spit (str (fs/path ws1 "step2.txt")) "two\n")
        (jj! ws1 "commit" "-m" "w1 step 2")
        (spit (str (fs/path ws2 "peer.txt")) "peer\n")
        (jj! ws2 "commit" "-m" "w2 peer")
        (let [f1 (future (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws1
                                                :landed [] :thread "T1" :merge-check "true" :coalesce-ms 150}))
              f2 (future (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws2
                                                :landed [] :thread "T2" :merge-check "true" :coalesce-ms 150}))
              r1 @f1
              r2 @f2
              freqs (all-described-commits repo)]
          (testing "multi-commit stack and peer both land cleanly with zero leaked duplicates"
            (is (some? (:landed r1)))
            (is (some? (:landed r2)))
            (is (= "one\n" (jj! repo "--ignore-working-copy" "file" "show" "-r" "main" "step1.txt")))
            (is (= "two\n" (jj! repo "--ignore-working-copy" "file" "show" "-r" "main" "step2.txt")))
            (is (= "peer\n" (jj! repo "--ignore-working-copy" "file" "show" "-r" "main" "peer.txt")))
            (is (= 1 (count-desc freqs "w1 step 1")))
            (is (= 1 (count-desc freqs "w1 step 2")))
            (is (= 1 (count-desc freqs "w2 peer"))))))
      ;; Part 2: conflicting batch (W3 2-commit stack vs W4 editing shared.txt) abandons ALL partial dups.
      (let [ws3 (ws/workspace! super-dir {:repo repo :thread "T3" :generation 1 :id "W3" :title "c1"})
            ws4 (ws/workspace! super-dir {:repo repo :thread "T4" :generation 1 :id "W4" :title "c2"})]
        (spit (str (fs/path ws3 "w3-pre.txt")) "pre\n")
        (jj! ws3 "commit" "-m" "w3 pre")
        (spit (str (fs/path ws3 "shared.txt")) "from-w3\n")
        (jj! ws3 "commit" "-m" "w3 shared")
        (spit (str (fs/path ws4 "shared.txt")) "from-w4\n")
        (jj! ws4 "commit" "-m" "w4 shared")
        (let [f3 (future (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws3
                                                :landed [] :thread "T3" :merge-check "true" :coalesce-ms 150}))
              f4 (future (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws4
                                                :landed [] :thread "T4" :merge-check "true" :coalesce-ms 150}))
              results [@f3 @f4]
              freqs (all-described-commits repo)]
          (testing "exactly one conflicting Worker lands, the other reports conflicts, and zero dups leak"
            (is (= 1 (count (filter :landed results))))
            (is (= 1 (count (filter (comp seq :conflicts) results))))
            (is (= 1 (count-desc freqs "w3 pre")))
            (is (= 1 (count-desc freqs "w3 shared")))
            (is (= 1 (count-desc freqs "w4 shared"))))))
      (finally
        (fs/delete-tree (ws/warm-cache-dir repo))
        (fs/delete-tree tmp)))))

(defn- killed-landing!
  "Land WORKSPACE from a hub process of its own that dies while its merge check runs, as a restart of varv-super does."
  [{:keys [super-dir repo workspace thread tmp]}]
  (let [started (str (fs/path tmp (str "started-" (random-uuid))))
        hub (p/process {:out :string :err :string}
                       "snabb" "-cp" (str (fs/path hermetic/varv-dir "src")) "-e"
                       (str "(require 'varv.super.merge-train) (varv.super.merge-train/enqueue-and-land! "
                            (pr-str {:super-dir super-dir :repo repo :workspace workspace :landed [] :thread thread :coalesce-ms 0
                                     :merge-check (str "echo $$ > " started ".tmp; mv " started ".tmp " started "; exec sleep 300")}) ")"))]
    (is (some true? (repeatedly 15 #(hermetic/wait-for (fn [] (fs/exists? started))))) "the merge check started")
    (p/shell "kill" "-9" (str (.pid ^Process (:proc hub))) (str/trim (slurp started)))
    @hub))

(deftest ^:prop property-a-hub-killed-while-it-checks-leaves-no-copies-once-the-train-runs-again
  (props/check
   "merge train restart" 3
   (prop/for-all [stack (gen/choose 1 3) kills (gen/choose 1 2)]
     (let [tmp (str (fs/create-temp-dir {:prefix "mt-killed"}))
           repo (str (fs/path tmp "repo"))
           super-dir (str (fs/path tmp "super"))]
       (try
         (fs/create-dirs repo)
         (jj! repo "git" "init")
         (spit (str (fs/path repo "base.txt")) "base\n")
         (jj! repo "commit" "-m" "init")
         (jj! repo "bookmark" "create" "main" "-r" "@-")
         (let [workspace (ws/workspace! super-dir {:repo repo :thread "T1" :generation 1 :id "W1" :title "killed"})
               landing {:super-dir super-dir :repo repo :workspace workspace :thread "T1" :tmp tmp}
               names (mapv #(str "[T1] step " %) (range stack))]
           (doseq [n names]
             (spit (str (fs/path workspace (str (last n) ".txt"))) n)
             (jj! workspace "commit" "-m" n))
           (dotimes [_ kills] (killed-landing! landing))
           (props/reached! :copies-left-behind (= 2 (get (all-described-commits repo) (first names))))
           (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace workspace :landed [] :thread "T1"
                                  :merge-check "true" :coalesce-ms 0})
           (= (zipmap names (repeat 1))
              (select-keys (all-described-commits repo) names)))
         (finally
           (fs/delete-tree (ws/warm-cache-dir repo))
           (fs/delete-tree tmp)))))
   :reach #{:copies-left-behind}))

(deftest merge-train-recertifies-when-trunk-moves-and-recovers-stale-train-workspace
  (let [tmp (str (fs/create-temp-dir {:prefix "mt-trunk-move"}))
        repo (str (fs/path tmp "repo"))
        super-dir (str (fs/path tmp "super"))
        land-lock (Object.)
        started-flag (str (fs/path tmp "check-started"))
        proceed-flag (str (fs/path tmp "check-proceed"))
        runs-log (str (fs/path tmp "runs.log"))]
    (try
      (fs/create-dirs repo)
      (jj! repo "git" "init")
      (spit (str (fs/path repo "base.txt")) "base\n")
      (jj! repo "commit" "-m" "init")
      (jj! repo "bookmark" "create" "main" "-r" "@-")
      (let [ws1 (ws/workspace! super-dir {:repo repo :thread "T1" :generation 1 :id "W1" :title "train"})
            ws-override (ws/workspace! super-dir {:repo repo :thread "T2" :generation 1 :id "W2" :title "override"})
            ;; First run pauses until override lands on main; second run checks that override.txt is present too!
            merge-check (str "echo run >> " runs-log "; "
                             "if [ ! -f " started-flag " ]; then "
                             "touch " started-flag "; "
                             "while [ ! -f " proceed-flag " ]; do sleep 0.05; done; "
                             "else test -f override.txt && test -f w1.txt; fi")]
        (spit (str (fs/path ws1 "w1.txt")) "w1\n")
        (jj! ws1 "commit" "-m" "w1 change")
        (spit (str (fs/path ws-override "override.txt")) "override\n")
        (jj! ws-override "commit" "-m" "override change")
        (let [f1 (future (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws1
                                                :landed [] :thread "T1" :land-lock land-lock
                                                :merge-check merge-check :coalesce-ms 50}))]
          ;; Wait for W1's merge-check to start on old trunk.
          (let [deadline (+ (System/currentTimeMillis) 15000)]
            (while (and (not (fs/exists? started-flag)) (< (System/currentTimeMillis) deadline))
              (Thread/sleep 50))) ; test-hygiene: ok, poll real merge-check start flag
          (is (fs/exists? started-flag))
          ;; Simulate an :override landing advancing trunk under the shared land-lock while merge-check runs.
          (locking land-lock
            (ws/land! {:workspace ws-override :thread "T2" :landed []}))
          (spit proceed-flag "go\n")
          (let [r1 @f1]
            (testing "W1 detected trunk movement, re-certified on new trunk with override.txt, and landed"
              (is (some? (:landed r1)))
              (is (= 2 (count (str/split-lines (str/trim (slurp runs-log)))))))))
        ;; Now test stale train workspace recovery: abandon the train workspace's working copy commit from repo,
        ;; making the persistent train workspace stale, then enqueue W3 and verify it recovers and lands.
        (let [train-ws (first (map str (fs/list-dir (fs/path super-dir "train"))))
              train-wc-id (str/trim (jj! train-ws "--ignore-working-copy" "log" "--no-graph" "-r" "@" "-T" "change_id"))]
          (jj! repo "--ignore-working-copy" "abandon" train-wc-id)
          (let [ws3 (ws/workspace! super-dir {:repo repo :thread "T3" :generation 1 :id "W3" :title "after-stale"})]
            (spit (str (fs/path ws3 "w3.txt")) "w3\n")
            (jj! ws3 "commit" "-m" "w3 change")
            (let [r3 (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws3
                                            :landed [] :thread "T3" :land-lock land-lock
                                            :merge-check "test -f w3.txt" :coalesce-ms 50})]
              (testing "persistent train workspace recovered from stale state via update-stale"
                (is (some? (:landed r3))))))))
      (finally
        (fs/delete-tree (ws/warm-cache-dir repo))
        (fs/delete-tree tmp)))))

(deftest ^:prop property-cone-disjointness-and-fast-path-soundness
  (props/check
   "cone disjointness and lane routing" 100
   (prop/for-all [a (gen/set (gen/elements ["projects/varv" "projects/segel" "projects/tern" :lint/docs :all]) {:max-elements 3})
                  b (gen/set (gen/elements ["projects/varv" "projects/segel" "projects/tern" :lint/docs :all]) {:max-elements 3})]
     (let [disj? (mt/cones-disjoint? a b)
           has-all? (or (contains? a :all) (contains? b :all))
           overlap? (boolean (seq (clojure.set/intersection a b)))]
       (props/reached! :disjoint disj?)
       (props/reached! :overlap (and (not has-all?) overlap?))
       (props/reached! :global-all has-all?)
       (and (= disj? (and (not has-all?) (not overlap?)))
            (= :wide (mt/lane-for-plan {:cone #{:all} :affected-packages []}))
            (= :normal (mt/lane-for-plan {:cone #{"projects/varv"} :affected-packages ["projects/varv"]})))))
   :reach #{:disjoint :overlap :global-all}))

(deftest real-jj-optimistic-cone-disjoint-fast-path-skips-merge-check
  (let [tmp (str (fs/create-temp-dir {:prefix "mt-fast-path"}))
        repo (str (fs/path tmp "repo"))
        super-dir (str (fs/path tmp "super"))
        runs-log (str (fs/path tmp "check-runs.log"))
        planner (fn [files]
                  (let [pkgs (set (keep #(second (re-find #"^(projects/[^/]+)/" %)) files))]
                    {:bazel-targets (mapv #(str "//" % "/...") (sort pkgs))
                     :run-lint? false
                     :noop? (empty? pkgs)
                     :cone pkgs
                     :affected-packages (vec (sort pkgs))}))]
    (try
      (fs/create-dirs repo)
      (jj! repo "git" "init")
      (fs/create-dirs (str (fs/path repo "projects" "a")))
      (fs/create-dirs (str (fs/path repo "projects" "b")))
      (spit (str (fs/path repo "projects" "a" "init.txt")) "a\n")
      (spit (str (fs/path repo "projects" "b" "init.txt")) "b\n")
      (jj! repo "commit" "-m" "init")
      (jj! repo "bookmark" "create" "main" "-r" "@-")
      (let [ws1 (ws/workspace! super-dir {:repo repo :thread "T1" :generation 1 :id "W1" :title "a"})
            ws2 (ws/workspace! super-dir {:repo repo :thread "T2" :generation 1 :id "W2" :title "b"})]
        ;; W1 lands a change in projects/a.
        (spit (str (fs/path ws1 "projects" "a" "x.txt")) "x\n")
        (jj! ws1 "commit" "-m" "edit a")
        (ws/land! {:workspace ws1 :thread "T1" :landed []})
        ;; W2 branched before W1, edits disjoint projects/b, and has a cached passing worker check.
        (spit (str (fs/path ws2 "projects" "b" "y.txt")) "y\n")
        (jj! ws2 "commit" "-m" "edit b")
        (let [r (mt/enqueue-and-land! {:super-dir super-dir :repo repo :workspace ws2
                                       :landed [] :thread "T2"
                                       :merge-check (str "echo ran >> " runs-log "; exit 1")
                                       :worker-check "bazel test --config=fast //projects/b/..."
                                       :plan-fn planner
                                       :check-cached-fn (constantly true)
                                       :coalesce-ms 10})]
          (testing "disjoint pre-certified Worker landed without running merge-check"
            (is (some? (:landed r)))
            (is (not (fs/exists? runs-log))))))
      (finally
        (fs/delete-tree (ws/warm-cache-dir repo))
        (fs/delete-tree tmp)))))
