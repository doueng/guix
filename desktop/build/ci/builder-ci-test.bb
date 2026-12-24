#!/usr/bin/env snabb
;; Tests for desktop/lib/builder_ci.clj:
;;   1. Bazel test summary parsing (passed, cached, failed, timeout, elapsed)
;;   2. Skip-if-unchanged invariant, alert-line, ok-line, doctor-item, cache formatting
(ns builder-ci-test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]])
  (:import [java.time Instant]))

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[builder-ci :as ci])

(deftest parse-bazel-summary-handles-pass-cached-fail-and-timeout
  (let [log (str "INFO: Elapsed time: 42.750s, Critical Path: 12.10s\n"
                 "//projects/alpha:sys_test                                       (cached) PASSED in 0.1s\n"
                 "//projects/beta:malm_verify_test                                         PASSED in 3.2s\n"
                 "//projects/gamma:heavy_test                                              FAILED in 1.4s\n"
                 "//projects/delta:slow_test                                               TIMEOUT in 60.0s\n"
                 "Executed 3 out of 4 tests: 2 tests pass and 2 fail locally.\n")
        s (ci/parse-bazel-summary log)]
    (is (= 2 (:passed s)))
    (is (= 3 (:executed s)))
    (is (= 4 (:total s)))
    (is (= 1 (:cached s)))
    (is (= 2 (:failed s)))
    (is (= ["//projects/gamma:heavy_test" "//projects/delta:slow_test"] (:failed-targets s)))
    (is (= 42.75 (:elapsed-s s)))))

(deftest skip-unchanged-and-alert-verdicts
  (let [now (Instant/parse "2026-12-24T12:00:00Z")
        ok-rec {:rev "aaaa111122223333444455556666777788889999"
                :state :ok :ok? true :config "verify" :targets ["//..."]
                :passed 196 :duration-s 125.0
                :started "2026-12-24T10:00:00Z" :finished "2026-12-24T10:02:05Z"
                :log "/var/lib/prebuild/logs/bazel-ci-aaaa11112222.log"}
        fail-rec (assoc ok-rec :state :failed :ok? false :failed 2
                        :failed-targets ["//projects/segel:a" "//projects/varv:b"])
        stale-rec (assoc ok-rec :finished "2026-12-20T01:00:00Z")
        stuck-rec {:rev (:rev ok-rec) :state :running :started "2026-12-24T05:00:00Z"
                   :log "/var/lib/prebuild/logs/bazel-ci-aaaa11112222.log"}]
    (testing "skip-unchanged? only skips identical passing runs when flag is set"
      (is (true? (ci/skip-unchanged? ok-rec {:rev (:rev ok-rec) :config "verify" :targets ["//..."] :only-if-changed? true})))
      (is (false? (ci/skip-unchanged? ok-rec {:rev (:rev ok-rec) :config "verify" :targets ["//..."] :only-if-changed? false})))
      (is (false? (ci/skip-unchanged? fail-rec {:rev (:rev ok-rec) :config "verify" :targets ["//..."] :only-if-changed? true})))
      (is (false? (ci/skip-unchanged? ok-rec {:rev "bbbb111122223333444455556666777788889999" :config "verify" :targets ["//..."] :only-if-changed? true}))))
    (testing "alert-line returns nil on fresh pass, descriptive message on fail/stale/stuck"
      (is (nil? (ci/alert-line ok-rec now)))
      (is (str/includes? (ci/ok-line ok-rec now) "196 passed"))
      (is (str/includes? (ci/alert-line fail-rec now) "//projects/segel:a"))
      (is (str/includes? (ci/alert-line stale-rec now) "no full verification run"))
      (is (str/includes? (ci/alert-line stuck-rec now) "running since")))
    (testing "doctor-item classifies fresh pass, failure, and stale cache"
      (is (= :ok (:level (ci/doctor-item {:fetched-at "2026-12-24T11:30:00Z" :status ok-rec} now))))
      (is (= :bad (:level (ci/doctor-item {:fetched-at "2026-12-24T11:30:00Z" :status fail-rec} now))))
      (is (= :warn (:level (ci/doctor-item {:fetched-at "2026-12-24T01:00:00Z" :status ok-rec} now)))))))

;; A table of what the builder's /proc files and CI record can say.
(deftest no-room-reads-the-builders-answer
  (let [proc (fn [load mb] (str load " 1.00 0.50 2/300 999\nMemTotal:  8000000 kB\nMemAvailable:  " (* mb 1024) " kB\n"))]
    (doseq [[room? status text] [[true nil (proc "0.10" 6000)]
                                 [true {:state :failed} (proc "2.50" 5000)]
                                 [false {:state :running :rev "aaaa"} (proc "0.10" 6000)]
                                 [false nil (proc "2.51" 6000)]
                                 [false nil (proc "28.43" 6000)]
                                 [false nil (proc "0.10" 4999)]
                                 [false nil nil]
                                 [false nil ""]
                                 [false nil "0.10 0.10 0.10 1/2 3\n"]]]
      (is (= room? (nil? (ci/no-room status text))) (pr-str status text)))))

(deftest format-cache-status-renders-metrics
  (let [s (ci/format-cache-status {:CurrSize (* 512 1024 1024)
                                   :UncompressedSize (* 1536 1024 1024)
                                   :MaxSize (* 10 1024 1024 1024)
                                   :NumFiles 420})]
    (is (str/includes? s "512.0 MB"))
    (is (str/includes? s "10.00 GB"))
    (is (str/includes? s "420 items"))
    (is (str/includes? s "3.0x zstd"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
