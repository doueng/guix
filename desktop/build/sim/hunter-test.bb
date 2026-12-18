#!/usr/bin/env snabb
(ns sim.hunter-test
  "Stage 4 verification for sim-hunter (nightly runner, disk floor, trace pruning,
  lockfile, 2x determinism, ddmin shrinking) and sim.intake (dedup, 7-day quiet
  window, 3/day cap, :off/:digest/:file modes, :auto-fix, [sim] formatting)."
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]])
  (:import [java.nio.channels FileChannel]
           [java.nio.file OpenOption StandardOpenOption]
           [java.nio.file.attribute FileTime]
           [java.time Instant]))

(def ^:private repo-root
  (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))

(cp/add-classpath (str (fs/path repo-root "desktop/lib")))
(require '[sim.desktop :as desktop]
         '[sim.intake :as intake])
(load-file (str (fs/path repo-root "desktop/bin/sim-hunter")))

(def ^:private now (Instant/parse "2026-12-18T05:00:00Z"))

(deftest disk-floor-and-df-parser
  (is (= 42000000000 (sim-hunter/parse-df-avail-bytes "     Avail\n 42000000000\n")))
  (is (nil? (sim-hunter/parse-df-avail-bytes "df: error")))
  (is (true? (sim-hunter/disk-ok? (* 25 1000000000))))
  (is (false? (sim-hunter/disk-ok? (* 24 1000000000))))
  (is (false? (sim-hunter/disk-ok? nil)))
  (let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-disk"}))]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"insufficient free disk"
                            (sim-hunter/run-nightly! {:state-dir tmp :max-seeds 5 :now now :avail-bytes (* 10 1000000000)})))
      (finally (fs/delete-tree tmp)))))

(deftest trace-pruning-enforces-age-and-size-caps
  (let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-prune"}))
        old-f (fs/path tmp "old.edn")
        mid-f (fs/path tmp "mid.edn")
        new-f (fs/path tmp "new.edn")
        day-ms (* 24 3600 1000)
        now-ms (.toEpochMilli now)]
    (try
      (spit (str old-f) (apply str (repeat 100 "a")))
      (spit (str mid-f) (apply str (repeat 600 "b")))
      (spit (str new-f) (apply str (repeat 600 "c")))
      (fs/set-last-modified-time old-f (FileTime/fromMillis (- now-ms (* 35 day-ms))))
      (fs/set-last-modified-time mid-f (FileTime/fromMillis (- now-ms (* 5 day-ms))))
      (fs/set-last-modified-time new-f (FileTime/fromMillis (- now-ms (* 1 day-ms))))
      (sim-hunter/prune-traces! tmp now :max-age-days 30 :max-bytes 800)
      (is (not (fs/exists? old-f)) "traces older than 30 days are pruned")
      (is (not (fs/exists? mid-f)) "oldest surviving trace is evicted to stay under byte cap")
      (is (fs/exists? new-f) "newest trace within cap is preserved")
      (finally (fs/delete-tree tmp)))))

(deftest clean-nightly-writes-metrics-and-lock-skips-concurrent-run
  (let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-clean"}))]
    (try
      (let [res (sim-hunter/run-nightly! {:state-dir tmp
                                          :budget-sec 30
                                          :max-seeds 40
                                          :rev "abc1234567890"
                                          :now now
                                          :avail-bytes (* 80 1000000000)})]
        (is (:ok? res) (str "clean night must pass reach & determinism: " (pr-str res)))
        (is (= 40 (:seeds res)))
        (is (zero? (:det-violations res)))
        (is (empty? (:low-reach res)))
        (is (empty? (:new-findings res)))
        (is (not (fs/exists? (:findings-path res))) "no findings.edn created on clean night")
        (is (fs/exists? (:metrics-path res)))
        (let [line (str/trim (slurp (:metrics-path res)))]
          (is (str/includes? line "\"findings\":0"))
          (is (str/includes? line "\"det_violations\":0"))
          (is (str/includes? line "\"seeds\":40"))))
      (testing "non-blocking lock skips concurrent invocation cleanly"
        (let [open-opts (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE])]
          (with-open [ch (FileChannel/open (fs/path tmp "lock") open-opts)]
            (let [fl (.tryLock ch)]
              (try
                (let [busy (sim-hunter/run-nightly! {:state-dir tmp
                                                     :max-seeds 5
                                                     :now now
                                                     :avail-bytes (* 80 1000000000)})]
                  (is (:ok? busy))
                  (is (= :busy (:skipped busy)))
                  (is (zero? (:seeds busy))))
                (finally (.release fl)))))))
      (finally (fs/delete-tree tmp)))))

(deftest intake-gate-modes-caps-quiet-window-and-determinism
  (let [f1 {:sig "desktop:t325:a" :repo "varv" :rev "111122223333" :seed "0x1" :profile "swarm" :shrunk-steps 4 :sim-hours 12 :determinism-verified? true}
        f2 (assoc f1 :sig "desktop:t487:b" :repo "segel")
        f3 (assoc f1 :sig "roder:balanced:c" :repo "roder")
        f4 (assoc f1 :sig "desktop:t170:d" :repo "varv")
        bad (assoc f1 :sig "flaky:nondet:e" :determinism-verified? false)
        empty-ledger {:seen {} :filed-at []}]
    (testing ":off mode selects nothing"
      (let [p (intake/plan-intake [f1 f2] empty-ledger {:mode :off} now)]
        (is (= :off (:action p)))
        (is (empty? (:selected p)))
        (is (= [:mode-off :mode-off] (mapv :reason (:skipped p))))))

    (testing ":digest default enforces 3/day cap and rejects unverified determinism"
      (let [p (intake/plan-intake [bad f1 f2 f3 f4] empty-ledger {} now)]
        (is (= :digest (:action p)))
        (is (= ["desktop:t325:a" "desktop:t487:b" "roder:balanced:c"] (mapv :sig (:selected p))))
        (is (= [{:sig "flaky:nondet:e" :reason :unverified-determinism}
                {:sig "desktop:t170:d" :reason :daily-cap}]
               (:skipped p)))))

    (testing "7-day quiet window suppresses repeat signatures, allows after 7 days"
      (let [p1 (intake/plan-intake [f1] empty-ledger {:mode :file} now)
            within-3d (.plusSeconds now (* 3 86400))
            after-8d (.plusSeconds now (* 8 86400))
            p2 (intake/plan-intake [f1] (:ledger p1) {:mode :file} within-3d)
            p3 (intake/plan-intake [f1] (:ledger p1) {:mode :file} after-8d)]
        (is (= 1 (count (:selected p1))))
        (is (empty? (:selected p2)))
        (is (= [{:sig "desktop:t325:a" :reason :quiet-window}] (:skipped p2)))
        (is (= 1 (count (:selected p3))))))

    (testing "format-finding honors :auto-fix opt-in"
      (let [off-txt (intake/format-finding f3 false)
            on-txt (intake/format-finding f3 true)]
        (is (str/starts-with? off-txt "[sim] roder:balanced:c failed on roder@1111222233"))
        (is (str/includes? off-txt "auto-fix: off"))
        (is (str/includes? on-txt "auto-fix: on"))))))

(deftest planted-bug-end-to-end-shrink-to-intake
  (let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-e2e"}))
        ledger-path (str (fs/path tmp "intake-ledger.edn"))
        filed (atom [])]
    (try
      (let [res (sim-hunter/run-nightly! {:state-dir tmp
                                          :budget-sec 30
                                          :max-seeds 40
                                          :rev "deadbeef1234567890"
                                          :planted-bug? true
                                          :now now
                                          :avail-bytes (* 80 1000000000)})]
        (is (:ok? res))
        (is (= 1 (count (:new-findings res))) "planted T325 stall produces exactly 1 deduplicated finding")
        (let [finding (first (:new-findings res))
              on-disk (edn/read-string (slurp (:findings-path res)))]
          (is (= 1 (count on-disk)))
          (is (true? (:determinism-verified? finding)))
          (is (< (:shrunk-steps finding) 40) (str "binary shrinker reduced steps: " (:shrunk-steps finding)))
          (is (fs/exists? (:trace-path finding)))
          (testing "one-way pull through sim.intake formats and files via :sim origin"
            (let [plan (intake/run-intake! on-disk
                                           :cfg {:mode :file :max-per-day 3 :quiet-days 7 :auto-fix #{}}
                                           :ledger-path ledger-path
                                           :now now
                                           :file-fn (fn [f cfg]
                                                      (swap! filed conj (intake/format-finding f (contains? (:auto-fix cfg) (:repo f))))))]
              (is (= :file (:action plan)))
              (is (= 1 (count (:selected plan))))
              (is (= 1 (count @filed)))
              (is (str/starts-with? (first @filed) "[sim] desktop:cross-seam-inbox-stall:"))
              (is (str/includes? (first @filed) "auto-fix: off"))
              (is (fs/exists? ledger-path)))
            (let [second-pull (intake/run-intake! on-disk
                                                  :cfg {:mode :file}
                                                  :ledger-path ledger-path
                                                  :now (.plusSeconds now 3600)
                                                  :file-fn (fn [f _] (swap! filed conj f)))]
              (is (empty? (:selected second-pull)) "quiet window blocks immediate duplicate filing")
              (is (= 1 (count @filed)))))))
      (finally (fs/delete-tree tmp)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
