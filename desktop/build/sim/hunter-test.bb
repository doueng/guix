#!/usr/bin/env snabb
(ns sim.hunter-test
  "Stage 4: sim-hunter's nightly over varv's two real run-tape simulations (for
  each, a real regression from varv's test/varv/sim/mutations.edn, planted into a
  scratch copy of varv, is found, recorded once with its profile and replays; a
  clean night passes); a store bug planted into a copy of virke is found by its real
  sim-test step; a suite that cannot run and the disk floor fail the night
  and still write last-run.edn), trace pruning, and sim.intake's gate.
  VARV_DIR names the varv checkout (default ~/projects/varv)."
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]])
  (:import [java.nio.file.attribute FileTime]
           [java.time Instant]))

(def ^:private repo-root
  (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))

(cp/add-classpath (str (fs/path repo-root "desktop/lib")))
(require '[sim.intake :as intake])
(load-file (str (fs/path repo-root "desktop/bin/sim-hunter")))

(def ^:private now (Instant/parse "2026-12-18T05:00:00Z"))
(def ^:private varv
  (or (System/getenv "VARV_DIR")
      (let [mono (str repo-root "/projects/varv")]
        (if (fs/directory? mono) mono (str (fs/home) "/projects/varv")))))

(defn- varv-suites
  "The nightly's own suites for COMPONENTS over the varv tree at DIR."
  [dir components]
  (fn [opts]
    (for [s (sim-hunter/suites (assoc opts :src (str (fs/parent dir)) :snabb "snabb"))
          :when (contains? components (:component s))]
      (-> s (assoc :dir dir) (update :argv (fn [argv] (mapv #(if (= % (str (fs/parent dir) "/varv")) dir %) argv)))))))

(def ^:private planted
  "For each varv simulation, a fault from varv's mutations.edn only it can catch."
  {"varv" "dead-letters-sent"
   "varv-controller" "mail-acked-before-it-is-read"})

(defn- planted-varv!
  "A copy of varv under TMP with PLANTED-FAULT from varv's own mutations.edn
  written in for good, so the nightly's subprocess and the replay both run it
  without VARV_FAULTS. Returns its directory and the violation it causes."
  [tmp planted-fault]
  (let [dst (str tmp "/varv")]
    ;; Without principles/ no workflow is valid, and no Worker would start.
    (doseq [d ["src" "test" "principles" "resources" "bb.edn" "deps.edn"] :let [s (str varv "/" d)] :when (fs/exists? s)]
      (if (fs/directory? s) (fs/copy-tree s (str dst "/" d)) (do (fs/create-dirs dst) (fs/copy s dst))))
    (let [fault (some #(when (= planted-fault (:name %)) %)
                      (:faults (edn/read-string (slurp (str dst "/test/varv/sim/mutations.edn")))))
          {:keys [file line from to caught-as]} fault
          f (str dst "/" file)
          lines (str/split-lines (slurp f))]
      (assert fault (str planted-fault " is gone from varv's mutations.edn"))
      (assert (= 1 (count (filter #(str/includes? % line) lines))) (str planted-fault " no longer names one line of " file))
      (spit f (str/join "\n" (map #(if (str/includes? % line) (str/replace-first % from to) %) lines)))
      [dst (name caught-as)])))

(defn- replayed
  "What sim-hunter's replay command prints for SIG over the varv at DIR. A
  process of its own: one process can hold only one copy of varv."
  [state-dir dir sig]
  (:out (p/shell {:out :string :err :string :continue true}
                 "snabb" (str repo-root "/desktop/bin/sim-hunter") "replay" "--state" state-dir "--varv" dir "--sig" sig)))

(defn- night [tmp & {:as opts}]
  (sim-hunter/run-nightly! (merge {:state-dir tmp :seeds 40 :budget-sec 120 :now now
                                   :avail-bytes (* 80 1000000000)}
                                  opts)))

(defn- last-run [tmp] (edn/read-string (slurp (str tmp "/last-run.edn"))))

(deftest planted-varv-bugs-are-found-recorded-once-and-replay
  (is (= (set (keys planted)) (set (keys sim-hunter/varv-sims))) "every simulation is shown to find its bug")
  (doseq [[component fault] planted
          :let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-e2e"}))]]
    (try
      (let [[dir caught-as] (planted-varv! tmp fault)
            suites-fn (varv-suites dir #{component})
            res (night tmp :suites-fn suites-fn)
            [f :as on-disk] (edn/read-string (slurp (str tmp "/findings.edn")))]
        (is (:ok? res) (pr-str res))
        (is (= 1 (count (:findings res))))
        (is (= 1 (count on-disk)))
        (is (= [component caught-as] [(:component f) (:invariant f)]))
        (is (true? (:determinism-verified? f)) "recorded only after the rerun failed on the same seed")
        (is (< (:seed-base f) (:seed f) (+ (:seed-base f) 41)) "the seed lies in the night's dated range")
        (is (map? (:profile f)) "the full swarm profile is stored, not its name")
        (is (= (str "replayed " caught-as "\n") (replayed tmp dir (:sig f)))
            "the stored profile and shrunk tape replay the violation")
        (is (= 1 (count (str/split-lines (slurp (str tmp "/metrics.jsonl"))))))
        (testing "a second run of the same night records no duplicate"
          (night tmp :suites-fn suites-fn)
          (is (= 1 (count (edn/read-string (slurp (str tmp "/findings.edn"))))))
          (is (empty? (:findings (last-run tmp))))))
      (finally (fs/delete-tree tmp)))))

(deftest clean-night-passes-and-a-broken-suite-fails-the-night
  (let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-clean"}))]
    (try
      (let [res (night tmp :seeds 10 :suites-fn (varv-suites varv (set (keys sim-hunter/varv-sims))))]
        (is (:ok? res) (pr-str res))
        (is (empty? (:findings res)))
        (is (not (fs/exists? (str tmp "/findings.edn")))))
      (let [res (night tmp :suites-fn (fn [_] [{:component "roder" :repo "guix" :dir tmp
                                                :argv ["snabb" "-e" "(System/exit 3)"]}]))]
        (is (false? (:ok? res)))
        (is (re-find #"roder did not run \(exit 3\)" (:error (last-run tmp)))))
      (finally (fs/delete-tree tmp)))))

(def ^:private real-zig
  (delay (str/trim (:out (p/shell {:out :string :err :string}
                                  "guix" "shell" "-L" (str repo-root "/modules")
                                  "-e" "(@ (engstrand packages zig) zig-0.17)" "--" "sh" "-c" "command -v zig")))))

(defn- planted-virke!
  "A copy of virke under TMP whose facts store never merges a month's days."
  [tmp]
  (let [dst (str tmp "/virke")
        f (str dst "/src/facts/store.zig")
        roll-up "freed + try self.rollUp(.month, now_ns)"]
    (fs/create-dirs dst)
    (doseq [part (fs/list-dir (str repo-root "/projects/virke"))
            :when (not (#{".zig-cache" "zig-out"} (fs/file-name part)))]
      (if (fs/directory? part)
        (fs/copy-tree part (fs/path dst (fs/file-name part)))
        (fs/copy part dst)))
    (let [src (slurp f)]
      (assert (str/includes? src roll-up) "virke's month roll-up moved; plant the fault anew")
      (spit f (str/replace-first src roll-up "freed")))))

(deftest planted-virke-bug-is-found-by-the-real-sim-test-step
  ;; A broken store fails within its first simulated months, so this costs two
  ;; compiles and not the minutes a clean five-year seed takes.
  (let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-virke"}))]
    (try
      (planted-virke! tmp)
      (let [res (night tmp :zig @real-zig :seeds 3
                       :suites-fn (fn [opts]
                                    (filter #(= "virke-facts" (:component %))
                                            (sim-hunter/suites (assoc opts :src tmp)))))
            [f] (:findings res)
            seed (inc (:seed-base res))]
        (is (:ok? res) (pr-str res))
        (is (= {:component "virke-facts" :repo "virke" :seed seed :invariant "NotRolledUp" :determinism-verified? true}
               (select-keys f [:component :repo :seed :invariant :determinism-verified?]))
            "the night's first seed reached the store")
        (is (= (str "zig build sim-test --release=safe -Dsim-seed-base=" (dec seed) " -Dsim-seeds=1")
               (second (str/split (str (:replay-cmd f)) #" && ")))
            "the replay command runs that seed alone"))
      (finally (fs/delete-tree tmp)))))

(deftest disk-floor-fails-the-night-and-says-so
  (is (= 42000000000 (sim-hunter/parse-df-avail-bytes "     Avail\n 42000000000\n")))
  (is (nil? (sim-hunter/parse-df-avail-bytes "df: error")))
  (is (sim-hunter/disk-ok? (* 2 1000000000)))
  (is (not (sim-hunter/disk-ok? (dec (* 2 1000000000)))))
  (is (not (sim-hunter/disk-ok? nil)))
  (let [tmp (str (fs/create-temp-dir {:prefix "sim-hunter-disk"}))]
    (try
      (let [res (night tmp :avail-bytes (* 1 1000000000)
                       :suites-fn (fn [_] (throw (ex-info "suites must not run" {}))))]
        (is (false? (:ok? res)))
        (is (re-find #"free disk 1.0 GB < 2 GB" (:error (last-run tmp))))
        (is (fs/exists? (str tmp "/metrics.jsonl"))))
      (finally (fs/delete-tree tmp)))))

(deftest seed-bases-never-overlap-across-nights
  (let [days (map #(sim-hunter/seed-base (.plusSeconds now (* 86400 %))) (range 400))]
    (is (apply < days))
    (is (every? #(>= % 1000000) (map - (rest days) days)) "a night's million seeds end before the next night's")))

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


(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
