(ns varv.sim-test
  "Stage 1 VOPR deterministic simulation tests for varv-super
  (docs/deterministic-sim-design.html):
  - Native libsimvfs.so WAL crash recovery, ENOSPC, and SQLITE_BUSY verification
  - Single-threaded varv.super/init-controller! determinism (clock/RNG/socket seams closed)
  - 100,000+ simulated hours with Swarm fault injection & mandatory reach coverage
  - Double-run state-hash determinism verification
  - Planted-bug proofs for T170, T325, T487 (< vs <=), and outbox crash-before-fsync,
    each shrunk by ddmin to < 15 events."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [varv.sim.vfs :as vfs]
            [varv.sim.world :as sim]
            [varv.super :as super]
            [varv.super.store :as store]))

(deftest native-simvfs-wal-recovery-and-faults
  (let [{:keys [exit out err]} (vfs/run-native-test!)]
    (is (zero? exit) (str "simvfs_test failed: " err " " out))
    (is (re-find #"simvfs_test: ok" out))))

(deftest single-threaded-controller-is-fully-deterministic
  (let [run-one
        (fn [dir]
          (let [clock (atom 1765843200000)
                rng (sim/make-rng 0x51a7)
                id-seq (atom 0)
                notified (atom 0)
                c (super/init-controller!
                   {:dir dir
                    :conversations (str (fs/path dir "conv"))
                    :single-threaded? true
                    :skip-lock? true
                    :now #(deref clock)
                    :rng (fn [n]
                           (let [b (byte-array n)]
                             (dotimes [i n]
                               (aset b i (unchecked-byte (sim/rand-range! rng 0 256))))
                             b))
                    :new-id #(str "sim-id-" (swap! id-seq inc))
                    :notify-views! (fn [_] (swap! notified inc))
                    :sessions {:machine (constantly {:mem-total-mb 16384 :mem-available-mb 8192 :swap-used-mb 0})}
                    :launch {:open! (fn [_] "sim-buf")
                             :release! (fn [_] "sim-buf")
                             :workspace! (fn [_ w] (str (fs/path dir "ws" (:id w))))
                             :wf-start! (fn [_ w] (str "wf-" (:id w)))
                             :wf-close! (fn [_] nil)
                             :retire! (fn [_] nil)
                             :open-router! (fn [_] nil)
                             :host-up? (constantly true)
                             :wake-host! (constantly nil)}})]
            (try
              (let [tok (slurp (str (fs/path dir "token")))
                    r1 (super/handle-request! c {:token tok :command :thread! :args {:title "deterministic"}})
                    _ (swap! clock + 5000)
                    r2 (super/handle-request! c {:token tok :command :say! :args {:text "hello sim" :origin :tern}})
                    _ (swap! clock + 125000)
                    wait-ms (super/step-pass! c)]
                {:token tok
                 :r1 r1
                 :r2 r2
                 :wait-ms wait-ms
                 :notified @notified
                 :events (store/events (:db c))
                 :state @(:state c)
                 :replayed (store/replay (:db c))})
              (finally
                (super/stop! c)))))
        d1 (str (fs/create-temp-dir {:prefix "varv-sim-det-a-"}))
        d2 (str (fs/create-temp-dir {:prefix "varv-sim-det-b-"}))]
    (try
      (let [a (run-one d1)
            b (run-one d2)]
        (is (= (:state a) (:replayed a)))
        (is (= (:token a) (:token b)) "deterministic RNG produces identical owner token")
        (is (= (:events a) (:events b)) "identical SQLite event timestamps and seqs")
        (is (= (:state a) (:state b)) "identical live controller state")
        (is (= (:wait-ms a) (:wait-ms b)) "identical next-wait-ms without wall clock leak")
        (is (pos? (:notified a))))
      (finally
        (fs/delete-tree d1)
        (fs/delete-tree d2)))))

(deftest double-run-determinism-across-swarm-profiles
  (let [profile-rng (sim/make-rng 9001)]
    (doseq [seed (range 100 108)]
      (let [prof (sim/swarm-draw-profile! profile-rng)
            tape (sim/generate-tape seed 60)
            a (sim/run-tape {:seed seed :profile prof :tape tape})
            b (sim/run-tape {:seed seed :profile prof :tape tape})]
        (is (empty? (:violations a)) (str "unexpected violation on seed " seed ": " (:violations a)))
        (is (= (:hash a) (:hash b)) (str "determinism violation on seed " seed))
        (is (= (:events a) (:events b)))
        (is (= (:reach a) (:reach b)))))))

(deftest hundred-thousand-virtual-hours-pass-with-reach-coverage
  (let [t0 (System/currentTimeMillis)
        profile-rng (sim/make-rng 20261218)
        ;; 35 seeds × ~3,200+ sim-hours each = >100,000 virtual hours total
        results (mapv (fn [seed]
                        (let [prof (if (< seed 5)
                                     sim/chaos-profile
                                     (sim/swarm-draw-profile! profile-rng))
                              ;; Larger idle gap simulates long multi-day agent weeks
                              tape (sim/generate-tape (+ 5000 seed) 140 :idle-gap-ms (* 36 3600000))]
                          (sim/run-tape {:seed (+ 5000 seed) :profile prof :tape tape})))
                      (range 35))
        elapsed-ms (- (System/currentTimeMillis) t0)
        total-hours (reduce + 0.0 (map :sim-hours results))
        total-reach (apply merge-with + (map :reach results))
        all-violations (mapcat :violations results)]
    (is (empty? all-violations) (str "violations in 100k-hour sweep: " (pr-str (take 3 all-violations))))
    (is (>= total-hours 100000.0) (str "expected >= 100,000 virtual hours, got " total-hours))
    (is (< elapsed-ms 120000) (str "100k virtual hours must run in < 2 min, took " elapsed-ms " ms"))
    ;; Mandatory 'sometimes' reach coverage across the sweep
    (doseq [tag [:crash-before-fsync
                 :outbox-sigkill-mid-send
                 :sqlite-enospc
                 :sqlite-busy
                 :llm-5h-limit
                 :llm-529
                 :jj-conflict
                 :inbox-stall
                 :answered-in-chat-t-1
                 :answered-in-chat-t
                 :answered-in-chat-t+1]]
      (is (pos? (get total-reach tag 0)) (str "mandatory reach tag never fired: " tag)))))

(defn- assert-planted-bug-caught-and-shrunk!
  [mutant expected-violation seeds profile]
  (let [found (some (fn [seed]
                      (let [tape (sim/generate-tape seed 90)
                            r (sim/run-tape {:seed seed :profile profile :mutant mutant :tape tape :check-liveness? false})]
                        (when (= expected-violation (:violation-kind r))
                          {:seed seed :tape tape :result r})))
                    seeds)]
    (is (some? found) (str "planted bug " mutant " was not caught across seeds"))
    (when found
      (let [{:keys [seed tape]} found
            {:keys [shrunk-tape result]}
            (sim/ddmin-shrink {:seed seed :profile profile :mutant mutant} tape expected-violation)]
        (is (= expected-violation (:violation-kind result))
            (str "shrunk trace for " mutant " did not reproduce " expected-violation))
        (is (< (count shrunk-tape) 15)
            (str "shrunk trace for " mutant " had " (count shrunk-tape) " events, expected < 15"))))))

(deftest planted-bugs-reproduce-and-shrink-under-15-events
  (testing "T170: landing data loss mutant"
    (assert-planted-bug-caught-and-shrunk!
     :t170-landing-loss
     :t170-landed-data-loss
     (range 1 40)
     (assoc sim/chaos-profile :jj-conflict-ppm 800000 :crash-before-fsync-ppm 0 :sqlite-enospc-ppm 0 :sqlite-busy-ppm 0)))

  (testing "T325: blocking slow Inbox listener stall mutant"
    (assert-planted-bug-caught-and-shrunk!
     :t325-inbox-stall
     :t325-inbox-commit-stall
     (range 1 20)
     (assoc sim/default-profile :inbox-stall-ppm 500000 :inbox-stall-ms 120000)))

  (testing "T487: answered-in-chat < vs <= boundary mutant"
    (assert-planted-bug-caught-and-shrunk!
     :t487-boundary-le
     :t487-answered-in-chat-boundary
     (range 1 40)
     (assoc sim/clean-profile :llm-5h-limit-ppm 0)))

  (testing "Outbox crash-before-fsync / duplicate delivery mutant"
    (assert-planted-bug-caught-and-shrunk!
     :outbox-dupe-crash
     :outbox-duplicate-delivery
     (range 1 40)
     (assoc sim/clean-profile :actor-sigkill-ppm 700000))))
