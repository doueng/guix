#!/usr/bin/env snabb
(ns sim.choreography-test
  "Stage 3 hard-gate verification (docs/deterministic-sim-design.html):
  - If running under snabb-sim (-Dsim=true), verifies snabb.sim natives
    (virtual clock, Thread/sleep zero-wall-time jump, deterministic rand/UUID/
    SecureRandom, schedule!/step-until!, and :sim/unmocked-syscall +
    :sim/thread-forbidden runtime guards).
  - Runs 10,000+ simulated hours of full desktop + varv choreography in <= 60 s.
  - Verifies every cross-seam reach assertion fires in >= 1% of seeds.
  - Verifies zero determinism violations across 1,000 double-runs.
  - Verifies cross-seam mutants (T325 stall, forged nonce) are caught."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]))

(def ^:private repo-root
  (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))

(load-file (str (fs/path repo-root "desktop/lib/sim/desktop.clj")))

(deftest snabb-sim-runtime-seams-when-built-with-sim
  (when (try (require 'snabb.sim) true (catch Exception _ false))
    (let [sim-enabled? (resolve 'snabb.sim/enabled?)]
      (when (and sim-enabled? (sim-enabled?))
        (let [with-sim (resolve 'snabb.sim/with-sim)
              now-ms (resolve 'snabb.sim/now-ms)
              advance! (resolve 'snabb.sim/advance!)
              fork-rng (resolve 'snabb.sim/fork-rng)
              next-u64 (resolve 'snabb.sim/next-u64)
              schedule! (resolve 'snabb.sim/schedule!)
              step-until! (resolve 'snabb.sim/step-until!)
              update-hash! (resolve 'snabb.sim/update-hash!)
              state-hash! (resolve 'snabb.sim/state-hash!)]
          (testing "same seed reproduces System/currentTimeMillis, Instant/now, rand, random-uuid, SecureRandom"
            (let [run-sample
                  (fn []
                    (with-sim 0x51a7
                      (fn []
                        (let [t0 (System/currentTimeMillis)
                              i0 (str (java.time.Instant/now))
                              _ (Thread/sleep 3600000) ; test-hygiene: ok, verifies snabb.sim virtual 1h sleep jump in 0ms wall time
                              t1 (System/currentTimeMillis)
                              r1 (rand)
                              u1 (str (random-uuid))
                              sr (java.security.SecureRandom.)
                              bs (byte-array 8)
                              _ (.nextBytes sr bs)
                              rng (fork-rng :roder)
                              x (next-u64 rng)
                              log (atom [])]
                          (schedule! 500 #(swap! log conj [:b (now-ms)]))
                          (schedule! 100 #(swap! log conj [:a (now-ms)]))
                          (step-until! nil 10)
                          (update-hash! (pr-str [t0 t1 i0 r1 u1 (vec bs) x @log]))
                          {:t0 t0 :t1 t1 :i0 i0 :r1 r1 :u1 u1 :bs (vec bs) :x x :log @log :hash (state-hash!)}))))
                  wall0 (System/currentTimeMillis)
                  a (run-sample)
                  b (run-sample)
                  wall-ms (- (System/currentTimeMillis) wall0)]
              (is (< wall-ms 1000) (str "virtual 1h sleep must not sleep real wall time, took " wall-ms "ms"))
              (is (= (+ (:t0 a) 3600000) (:t1 a)))
              (is (= a b) "identical seed must reproduce clocks, rand, UUID, SecureRandom, schedule and hash")
              (is (= [:a :b] (mapv first (:log a))))))
          (testing "unmocked sockets and threads throw immediately while sim is active"
            (with-sim 99
              (fn []
                (let [net-err (try (java.net.Socket. "127.0.0.1" 80) nil (catch Exception e (ex-message e)))
                      thr-err (try (.start (Thread. #(do nil))) nil (catch Exception e (ex-message e)))]
                  (is (and net-err (str/includes? net-err ":sim/unmocked-syscall"))
                      (str "expected :sim/unmocked-syscall, got " net-err))
                  (is (and thr-err (str/includes? thr-err ":sim/thread-forbidden"))
                      (str "expected :sim/thread-forbidden, got " thr-err)))))))))))

(deftest ten-thousand-sim-hours-and-reach-over-1-percent
  (let [t0 (System/currentTimeMillis)
        prng (sim.desktop/make-rng 20261218)
        n-seeds 200
        results (mapv (fn [seed]
                        (let [prof (sim.desktop/swarm-profile! prng)]
                          (sim.desktop/run-desktop-seed
                           {:seed (+ 10000 seed) :profile prof :steps 48 :idle-gap-ms (* 3 3600000)})))
                      (range n-seeds))
        elapsed-ms (- (System/currentTimeMillis) t0)
        total-hours (reduce + 0.0 (map :sim-hours results))
        all-violations (mapcat :violations results)]
    (is (empty? all-violations) (str "violations in 10k-hour choreography: " (pr-str (take 3 all-violations))))
    (is (>= total-hours 10000.0) (str "expected >= 10,000 sim-hours, got " total-hours))
    (is (<= elapsed-ms 60000) (str "10,000 sim-hours must finish in <= 60s, took " elapsed-ms "ms"))
    ;; Every cross-seam reach assertion must fire in >= 1% of seeds (>= 2 of 200 seeds)
    (doseq [tag sim.desktop/mandatory-cross-seam-tags]
      (let [seeds-hit (count (filter #(pos? (get-in % [:reach tag] 0)) results))
            pct (* 100.0 (/ (double seeds-hit) (double n-seeds)))]
        (is (>= pct 1.0) (format "reach tag %s fired in %.1f%% of seeds (< 1%%)" (name tag) pct))))))

(deftest thousand-double-runs-zero-determinism-violations
  (let [prng (sim.desktop/make-rng 7777)]
    (doseq [i (range 1000)]
      (let [seed (+ 50000 i)
            prof (sim.desktop/swarm-profile! prng)
            a (sim.desktop/run-desktop-seed {:seed seed :profile prof :steps 24})
            b (sim.desktop/run-desktop-seed {:seed seed :profile prof :steps 24})]
        (is (= (:hash a) (:hash b)) (str "determinism mismatch on seed " seed))
        (is (= (:events a) (:events b)))
        (is (= (:reach a) (:reach b)))
        (is (empty? (:violations a)))))))

(deftest cross-seam-mutants-are-caught
  (let [stall (sim.desktop/run-desktop-seed
               {:seed 1 :profile (assoc sim.desktop/default-profile :inbox-stall-ppm 1000000)
                :mutant :t325-cross-stall :steps 20})
        forged (sim.desktop/run-desktop-seed
                {:seed 2 :profile (assoc sim.desktop/default-profile :rex-forged-nonce-ppm 1000000)
                 :mutant :forged-nonce-exec :steps 20})]
    (is (= :cross-seam-inbox-stall (some-> (:violations stall) first :kind)))
    (is (= :rex-forged-nonce-accepted (some-> (:violations forged) first :kind)))))

(let [{:keys [fail error]} (run-tests 'sim.choreography-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
