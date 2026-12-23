(ns varv.merge-train-test
  "Property-based bisection test (with reach assertions) and real-jj-repo
  integration test for varv.super.merge-train."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]
            [varv.super.merge-train :as mt]
            [varv.super.workspace :as ws]))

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
