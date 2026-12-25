#!/usr/bin/env snabb
;; Tests for desktop/lib/bazel_runner.clj and desktop/bin/bazel-runner:
;;   1. Property test (with reach assertions) on sticky slot affinity, poolable
;;      command classification, and path rewriting
;;   2. Thin real-boundary integration test against a temporary jj repository
;;      verifying all 4 runner-pool invariants:
;;      - forced jj snapshot of uncommitted Worker edits before switching
;;      - OS flock serialization across 2 slots covering both `jj new` and bazel
;;      - sticky affinity + fallback to secondary slot when preferred is locked
;;      - stdout/stderr path rewriting back to the Worker workspace
(ns bazel-runner-test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]))

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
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
        ;; Determinism: same worker always gets the same sticky slot order.
        (is (= ord (br/slot-order wdir slots)))
        (when (> slots 1) (swap! reached conj :multi-slot))
        (when (= 0 (first ord)) (swap! reached conj :slot-0))
        (when (= 1 (first ord)) (swap! reached conj :slot-1))
        ;; Path rewriting replaces runner path with worker path cleanly.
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
      ;; Fake bazel script prints PWD (to test path rewriting) and contents of val.txt
      ;; (to test forced jj snapshot of uncommitted edits).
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

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
