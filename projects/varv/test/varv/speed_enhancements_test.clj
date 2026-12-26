(ns varv.speed-enhancements-test
  "Real-boundary integration checks for SJF+aging heavy queue ordering,
  rolling warm .zig-cache promotion, and async job-exit log tails."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.super.model :as model]
            [varv.super.workspace :as ws]
            [varv.workflow :as wf]))

(deftest sjf-orders-short-jobs-ahead-of-long-soaks-and-respects-move
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-sjf"}))
        lock (str (fs/path tmp "heavy.lock"))
        meminfo (str (fs/path tmp "meminfo"))
        order-log (str (fs/path tmp "order.log"))
        _ (spit meminfo "MemAvailable: 0 kB\n")
        blocker (p/process {:out :discard :err :discard :extra-env {"OBS_DIR" (str (fs/path tmp "obs"))}}
                           "bash" "-c"
                           (heavy/wrap "cat" :who "HOLD" :lock lock :timeout-s 60 :meminfo meminfo
                                       :second-min-mb 1 :requests (str (fs/path tmp "none"))))]
    (try
      (let [deadline (+ (System/currentTimeMillis) 10000)]
        (while (and (empty? (heavy/running lock)) (< (System/currentTimeMillis) deadline))
          (Thread/sleep 50))) ; test-hygiene: ok, poll real flock holder startup
      (is (= 1 (count (heavy/running lock))))
      (let [soak (p/process {:out :discard :err :discard :extra-env {"OBS_DIR" (str (fs/path tmp "obs"))}}
                            "bash" "-c"
                            (heavy/wrap (str "echo soak >> " order-log) :who "SOAK" :lock lock :timeout-s 60
                                        :meminfo meminfo :second-min-mb 1 :requests (str (fs/path tmp "none"))
                                        :est-s 1200))
            _ (let [deadline (+ (System/currentTimeMillis) 10000)]
                (while (and (< (count (heavy/waiting lock)) 1) (< (System/currentTimeMillis) deadline))
                  (Thread/sleep 50))) ; test-hygiene: ok, poll real waiter registration
            lint (p/process {:out :discard :err :discard :extra-env {"OBS_DIR" (str (fs/path tmp "obs"))}}
                            "bash" "-c"
                            (heavy/wrap (str "echo lint >> " order-log) :who "LINT" :lock lock :timeout-s 60
                                        :meminfo meminfo :second-min-mb 1 :requests (str (fs/path tmp "none"))
                                        :est-s 15))
            _ (let [deadline (+ (System/currentTimeMillis) 10000)]
                (while (and (< (count (heavy/waiting lock)) 2) (< (System/currentTimeMillis) deadline))
                  (Thread/sleep 50))) ; test-hygiene: ok, poll real waiter registration
            listed (heavy/waiting lock)]
        (testing "waiting list puts short lint ahead of long soak"
          (is (= 2 (count listed)))
          (is (str/starts-with? (:text (first listed)) "LINT:")))
        (.close (:in blocker))
        @blocker @lint @soak
        (testing "actual execution order runs lint before soak"
          (is (= ["lint" "soak"] (str/split-lines (str/trim (slurp order-log)))))))
      (finally
        (p/destroy-tree blocker)
        (fs/delete-tree tmp)))))

(deftest rolling-warm-zig-cache-seeds-fresh-workspace-over-stale-repo-cache
  (let [tmp (str (fs/create-temp-dir {:prefix "warm-zig"}))
        repo (str (fs/path tmp "repo"))
        ws1 (str (fs/path tmp "ws1"))
        ws2 (str (fs/path tmp "ws2"))]
    (try
      (fs/create-dirs (fs/path repo ".zig-cache"))
      (spit (str (fs/path repo ".zig-cache" "stamp")) "stale-repo\n")
      (fs/create-dirs (fs/path ws1 ".zig-cache"))
      (spit (str (fs/path ws1 ".zig-cache" "stamp")) "fresh-from-ws1\n")
      (fs/create-dirs ws2)
      (ws/save-warm-cache! repo ws1)
      (ws/seed-caches! repo ws2)
      (is (= "fresh-from-ws1\n" (slurp (str (fs/path ws2 ".zig-cache" "stamp")))))
      (finally
        (fs/delete-tree (ws/warm-cache-dir repo))
        (fs/delete-tree tmp)))))

(deftest job-exited-includes-compact-log-tail-in-mailbox
  (let [s (-> model/empty-state
              (assoc-in [:threads "T1"] {:id "T1" :title "t"})
              (assoc-in [:workers "W1"] {:id "W1" :thread "T1" :state :working :conversation "super-W1" :jobs {}}))
        {:keys [events]} (model/decide s :controller {:command :job-exited!
                                                      :args {:worker "W1" :job "j1" :exit 1 :log "/tmp/j1.log"
                                                             :seen false :tail "FAIL: expected 2 got 3"}})
        text (get-in (first events) [:data :text])]
    (is (str/includes? text "exited with status 1"))
    (is (str/includes? text "FAIL: expected 2 got 3"))))

(deftest estimate-cmd-s-matches-slow-and-release-flags
  (testing "--slow matches standalone, after whitespace, and quoted"
    (is (= 1200 (heavy/estimate-cmd-s "./check.sh --slow")))
    (is (= 1200 (heavy/estimate-cmd-s "./check.sh --slow --fresh")))
    (is (= 1200 (heavy/estimate-cmd-s "--slow")))
    (is (= 1200 (heavy/estimate-cmd-s "'/repo/check.sh' '--slow'")))
    (is (not= 1200 (heavy/estimate-cmd-s "./check.sh --slowly"))))
  (testing "--release matches standalone, after whitespace, and quoted"
    (is (= 300 (heavy/estimate-cmd-s "cargo build --release")))
    (is (= 300 (heavy/estimate-cmd-s "cargo test --release --all")))
    (is (= 300 (heavy/estimate-cmd-s "--release")))
    (is (not= 300 (heavy/estimate-cmd-s "cargo build --release-notes"))))
  (testing "Bazel and monorepo-check classify heavy slots and SJF estimates by tier"
    (is (= :heavy (heavy/slot-kind "bazel test --config=fast //projects/virke/...")))
    (is (= :heavy (heavy/slot-kind "desktop/bin/monorepo-check")))
    (is (nil? (heavy/slot-kind "bazel query //projects/virke/...")))
    (is (nil? (heavy/slot-kind "bazel shutdown")))
    (is (nil? (heavy/slot-kind "desktop/bin/monorepo-check --dry-run")))
    (is (= 20 (heavy/estimate-cmd-s "bazel test --config=fast //projects/virke/...")))
    (is (= 20 (heavy/estimate-cmd-s "desktop/bin/monorepo-check")))
    (is (= 600 (heavy/estimate-cmd-s "bazel test --config=verify //...")))
    (is (= 600 (heavy/estimate-cmd-s "desktop/bin/monorepo-check --verify"))))
  (testing "shell functions and xargs wrappers cannot hide heavy commands"
    (is (= :heavy (heavy/slot-kind "run() { \"$@\"; }; run bazel test //projects/virke/...")))
    (is (= :heavy (heavy/slot-kind "function go { \"$@\"; }; go zig build")))
    (is (= :heavy (heavy/slot-kind "echo //a | xargs -n 1 bazel test")))
    (is (nil? (heavy/slot-kind "run() { \"$@\"; }; run bazel query //projects/virke/...")))))

(deftest heavy-shim-enforces-flock-for-hidden-subprocesses
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-shim-"}))
        lock (str (fs/path tmp "heavy.lock"))
        fake-bin (str (fs/path tmp "real-bin"))
        log-file (str (fs/path tmp "ran.log"))
        shim-dir (heavy/ensure-shim-dir! lock)
        path (str shim-dir ":" fake-bin ":" (or (System/getenv "PATH") "/bin:/usr/bin"))]
    (try
      (fs/create-dirs fake-bin)
      (let [fake-bazel (str (fs/path fake-bin "bazel"))]
        (spit fake-bazel (str "#!/bin/sh\nprintf '%s:%s\\n' \"$1\" \"${VARV_HEAVY_SLOT:-0}\" >> " log-file "\n"))
        (fs/set-posix-file-permissions fake-bazel "rwxr-xr-x"))
      (let [holder (p/process {:err :string} "flock" lock "cat")]
        (try
          (hermetic/wait-for #(let [{:keys [exit]} (p/shell {:continue true :out :discard :err :discard} "flock" "-n" lock "true")]
                                (not (zero? exit))))
          (let [q (p/shell {:continue true :out :string :err :string
                            :extra-env {"PATH" path "VARV_HEAVY_LOCK" lock "VARV_HEAVY_SLOT" ""}}
                           "bash" "-c" "bazel query //...")]
            (is (zero? (:exit q)) "non-heavy bazel query must not block on the lock"))
          (let [hidden (p/process {:out :string :err :string
                                   :extra-env {"PATH" path "VARV_HEAVY_LOCK" lock "VARV_HEAVY_SLOT" ""}}
                                  "bash" "-c" "run() { \"$@\"; }; run bazel test //...")]
            (Thread/sleep 150) ; test-hygiene: ok, confirm shim stays blocked while real flock is held
            (is (p/alive? hidden) "hidden subprocess bazel test must stay blocked while heavy lock is held")
            (is (= ["query:0"] (str/split-lines (slurp log-file)))
                "hidden bazel test must not run before heavy lock is released")
            (.close ^java.io.OutputStream (:in holder))
            @holder
            (let [r (deref hidden 5000 nil)]
              (is (some? r) "hidden bazel test should finish once heavy lock releases")
              (is (zero? (:exit r)) (str "hidden bazel test failed: " (:err r)))
              (is (= ["query:0" "test:1"] (str/split-lines (slurp log-file))))))
          (finally
            (try (.close ^java.io.OutputStream (:in holder)) (catch Exception _ nil))
            (p/destroy-tree holder))))
      (finally
        (fs/delete-tree tmp)))))

(deftest describe-gate-shows-fast-fail-skip-detail
  (is (= "skipped: earlier fast gate failed"
         (wf/describe-gate {:kind :command :cmd "./check.sh" :skipped? true :pass? true
                            :detail "skipped: earlier fast gate failed"})))
  (is (= "optional check skipped, none given at start"
         (wf/describe-gate {:kind :command :skipped? true :pass? true}))))

(deftest concurrent-save-warm-cache-leaves-no-tmp-or-old-dirs
  (let [tmp (str (fs/create-temp-dir {:prefix "warm-zig-race"}))
        repo (str (fs/path tmp "repo"))
        wss (vec (for [i (range 8)] (str (fs/path tmp (str "ws" i)))))]
    (try
      (fs/create-dirs repo)
      (doseq [[i w] (map-indexed vector wss)]
        (fs/create-dirs (fs/path w ".zig-cache"))
        (spit (str (fs/path w ".zig-cache" "stamp")) (str "ws-" i "\n")))
      (let [futs (mapv #(future (ws/save-warm-cache! repo %)) wss)]
        (run! deref futs))
      (let [pool (ws/warm-cache-dir repo)
            names (mapv #(str (fs/file-name %)) (fs/list-dir pool))]
        (is (= [".zig-cache"] names))
        (is (re-matches #"ws-\d+\n" (slurp (str (fs/path pool ".zig-cache" "stamp"))))))
      (finally
        (fs/delete-tree (ws/warm-cache-dir repo))
        (fs/delete-tree tmp)))))
