(ns varv.speed-enhancements-test
  "Real-boundary integration checks for SJF+aging heavy queue ordering,
  rolling warm .zig-cache promotion, and async job-exit log tails."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [varv.heavy :as heavy]
            [varv.super.model :as model]
            [varv.super.workspace :as ws]))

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
      ;; Wait for blocker to hold lane 1.
      (let [deadline (+ (System/currentTimeMillis) 10000)]
        (while (and (empty? (heavy/running lock)) (< (System/currentTimeMillis) deadline))
          (Thread/sleep 50))) ; test-hygiene: ok, poll real flock holder startup
      (is (= 1 (count (heavy/running lock))))
      ;; Enqueue a long soak first, then a fast lint second.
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
        ;; Release blocker and verify lint runs before soak.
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
      ;; Promote ws1's warm cache and verify ws2 receives fresh-from-ws1 rather than stale-repo.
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
        {:keys [events]} (model/decide s {:command :job-exited!
                                          :principal :controller
                                          :args {:worker "W1" :job "j1" :exit 1 :log "/tmp/j1.log"
                                                 :seen false :tail "FAIL: expected 2 got 3"}})
        text (get-in (first events) [:data :text])]
    (is (str/includes? text "exited with status 1"))
    (is (str/includes? text "FAIL: expected 2 got 3"))))
