#!/usr/bin/env snabb
;; Automated A/B measurement benchmark for STRÖM Phase 0.5:
;;   A. End-to-end producer-commit -> snabb.facts/watch callback latency on pinned P-cores (CPUs 4->5->6),
;;      comparing legacy poll-only fallback (50 ms srv.step) vs opt-in eventfd(2) wakeups (N=300).
;;   B. Noisy write stream (1,000 unrelated Datoms/s + 10 watched Datoms/s for 5 s), comparing
;;      pre-Phase-0.5 1-second scanTimeRange + map-before-filter vs Phase 0.5 SeqCursor + SegAttrFilter.
;;
;; Always uses isolated temp directories and never touches the user's live factd daemon or sockets.

(ns factd.bench-phase05
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def this-file *file*)

(defn percentile-nearest-rank [sorted-xs num den]
  (let [n (count sorted-xs)]
    (if (zero? n)
      0
      (let [rank (quot (+ (* n num) (dec den)) den)
            idx (max 0 (min (dec n) (dec rank)))]
        (nth sorted-xs idx)))))

(defn summarize-ns [samples-ns]
  (let [s (vec (sort samples-ns))
        n (count s)
        to-us (fn [x] (/ (double x) 1000.0))
        to-ms (fn [x] (/ (double x) 1000000.0))]
    {:n n
     :p50-us (to-us (percentile-nearest-rank s 50 100))
     :p95-us (to-us (percentile-nearest-rank s 95 100))
     :p99-us (to-us (percentile-nearest-rank s 99 100))
     :max-us (to-us (peek s))
     :p50-ms (to-ms (percentile-nearest-rank s 50 100))
     :p95-ms (to-ms (percentile-nearest-rank s 95 100))
     :p99-ms (to-ms (percentile-nearest-rank s 99 100))
     :max-ms (to-ms (peek s))}))

(defn read-proc-cpu-ms [pid]
  ;; Reads utime + stime (fields 14 & 15) from /proc/<pid>/stat in ms (USER_HZ=100 on Linux aarch64).
  (try
    (let [txt (slurp (str "/proc/" pid "/stat"))
          rp (str/last-index-of txt ")")
          fields (str/split (str/trim (subs txt (+ rp 2))) #"\s+")
          utime (Long/parseLong (nth fields 11))
          stime (Long/parseLong (nth fields 12))]
      (* (+ utime stime) 10.0))
    (catch Exception _ nil)))

(defn wait-ready [daemon]
  (let [rd (io/reader (:out daemon))
        line (deref (future (.readLine rd)) 30000 ::timeout)]
    (when-not (= "factd: ready" line)
      (p/destroy daemon)
      (let [done (deref daemon 2000 nil)]
        (throw (ex-info "factd failed to start" {:line line :exit (:exit done) :err (:err done)}))))))

(defn spawn-pinned [cpu cmd opts]
  (p/process (into ["taskset" "-c" (str cpu)] cmd) opts))

(defn run-watch-lat-worker [sdir sock warmup n-iters out-path]
  (let [lat-ns (atom [])
        seen (atom 0)
        total (+ warmup n-iters)
        ready-sent (atom false)]
    (snabb.facts/watch
     {:dir sdir :sock sock :attrs #{:bench/ready :bench/ping} :max-events (+ total 1000)}
     (fn [d]
       (let [a (:a d)]
         (cond
           (= a :bench/ready)
           (when (compare-and-set! ready-sent false true)
             (println "ready")
             (flush))

           (= a :bench/ping)
           (let [t-recv (System/nanoTime)
                 t-send (:v d)
                 dt (- t-recv t-send)
                 idx (swap! seen inc)]
             (when (> idx warmup)
               (swap! lat-ns conj dt))
             (when (= idx total)
               (spit out-path (pr-str {:samples @lat-ns})))
             (println idx)
             (flush)
             (when (= idx total)
               (System/exit 0)))))))))

(defn run-lat-producer [rdir sock mode warmup n-iters]
  (let [in-rd (io/reader System/in)
        sync-e (snabb.facts/entity-id "bench" "sync")
        ping-e (snabb.facts/entity-id "bench" "ping")
        ready-fut (future (.readLine in-rd))]
    ;; Handshake until watcher acknowledges :bench/ready over stdout pipe.
    (loop [attempt 0]
      (snabb.facts/emit-sync! sock [{:e sync-e :a :bench/ready :v attempt :op :assert}])
      (let [line (deref ready-fut 50 ::waiting)]
        (cond
          (= line "ready") true
          (not= line ::waiting) (throw (ex-info "unexpected watcher line" {:line line}))
          (> attempt 200) (throw (ex-info "watcher ready timeout" {}))
          :else (recur (inc attempt)))))

    (let [ring-path (str rdir "/rings/lat-" mode ".ring")
          rh (if (= mode "wake")
               (snabb.facts/ring-open ring-path 1 {:wake true :sock sock})
               (snabb.facts/ring-open ring-path 1))
          rng (java.util.Random. 42)
          total (+ warmup n-iters)]
      (try
        (dotimes [i total]
          (let [want (str (inc i))]
            ;; For poll-only baseline, jitter inter-push delay across 0..50 ms so pushes sample poll phase uniformly.
            (when (= mode "poll")
              (Thread/sleep (.nextInt rng 50)))
            (let [t0 (System/nanoTime)]
              (assert (snabb.facts/ring-push! rh ping-e :bench/ping t0)))
            (let [got (.readLine in-rd)]
              (when-not (= got want)
                (throw (ex-info "ack mismatch" {:want want :got got :mode mode}))))))
        (finally
          (snabb.facts/ring-close! rh))))))

(defn run-watch-noisy-worker [sdir sock legacy? out-path]
  (let [delivered (atom 0)
        ready-file (str out-path ".ready")
        t0 (System/nanoTime)
        watch-opts (if legacy?
                     {:dir sdir :sock sock :attrs #{:bench/ready :bench/watched :bench/done}}
                     {:dir sdir :sock sock :attrs #{:bench/ready :bench/watched :bench/done} :stats true})
        res (snabb.facts/watch
             watch-opts
             (fn [d]
               (case (:a d)
                 :bench/ready (spit ready-file "ready")
                 :bench/watched (swap! delivered inc)
                 :bench/done (spit (str out-path ".done") "done")
                 nil)))
        elapsed-ms (/ (double (- (System/nanoTime) t0)) 1000000.0)]
    (spit out-path (pr-str {:delivered @delivered
                            :elapsed-ms elapsed-ms
                            :watch-result res}))))

(defn run-watch-baseline-probe [sdir sock out-path]
  ;; Reproduces pre-Phase-0.5 watchF on the exact same live stream: on every WireNotify,
  ;; scans the 1-second time window [t - 1s, MAX] and counts datoms visited + maps boxed before :attrs filter.
  (let [h (snabb.facts/open sdir)
        ready-file (str out-path ".ready")
        done-file (str out-path ".done")
        notifications (atom 0)
        window-scanned (atom 0)
        maps-boxed (atom 0)
        watched-delivered (atom 0)
        floor-tx (atom 0)
        ;; Watch ALL attrs via new watch so we receive every notification boundary without skipping,
        ;; then measure exact 1-second scanTimeRange window size on the live store for each notification.
        ;; We run a separate probe per batch tick triggered via :bench/tick.
        t0 (System/nanoTime)]
    (snabb.facts/watch
     {:dir sdir :sock sock :attrs #{:bench/ready :bench/tick :bench/done}}
     (fn [d]
       (case (:a d)
         :bench/ready (spit ready-file "ready")
         :bench/done (spit done-file "done")
         :bench/tick
         (let [now-ns (:t d)
               win (snabb.facts/range h {:since (- now-ns 1000000000) :limit 1000000})
               prev @floor-tx
               new-datoms (filter #(> (:tx %) prev) win)
               max-tx (reduce max prev (map :tx win))
               watched (filter #(= (:a %) :bench/watched) new-datoms)]
           (swap! notifications inc)
           (swap! window-scanned + (count win))
           (swap! maps-boxed + (count new-datoms))
           (swap! watched-delivered + (count watched))
           (reset! floor-tx max-tx))
         nil)))
    (let [elapsed-ms (/ (double (- (System/nanoTime) t0)) 1000000.0)]
      (spit out-path (pr-str {:notifications @notifications
                              :window-scanned @window-scanned
                              :maps-boxed @maps-boxed
                              :watched-delivered @watched-delivered
                              :elapsed-ms elapsed-ms})))))

(defn run-latency-ab [factd-bin snabb-bin mode warmup n-iters]
  (let [root (str (fs/create-temp-dir {:prefix (str "strom-bench-lat-" mode "-")}))
        sdir (str root "/state")
        rdir (str root "/run")
        sock (str rdir "/factd.sock")
        out-path (str root "/out.edn")
        _ (fs/create-dirs sdir)
        _ (fs/create-dirs rdir)
        daemon (spawn-pinned 5 [factd-bin "serve" "--dir" sdir "--runtime-dir" rdir] {:err :string})]
    (try
      (wait-ready daemon)
      ;; Pipe watcher stdout directly to producer stdin to avoid filesystem I/O in the latency loop.
      (let [watcher (spawn-pinned 6 [snabb-bin this-file "--watch-lat" sdir sock (str warmup) (str n-iters) out-path]
                                  {:err :inherit})
            prod (spawn-pinned 4 [snabb-bin this-file "--prod-lat" rdir sock mode (str warmup) (str n-iters)]
                               {:in (:out watcher) :err :inherit :out :inherit})
            pr @prod
            wr @watcher]
        (assert (zero? (:exit pr)) (str "producer failed: " (:exit pr)))
        (assert (zero? (:exit wr)) (str "watcher failed: " (:exit wr)))
        (let [data (edn/read-string (slurp out-path))]
          (summarize-ns (:samples data))))
      (finally
        (p/destroy daemon)
        (deref daemon 5000 nil)
        (fs/delete-tree root)))))

(defn run-noisy-ab [factd-bin new-snabb old-snabb duration-s]
  (let [root (str (fs/create-temp-dir {:prefix "strom-bench-noisy-"}))
        sdir (str root "/state")
        rdir (str root "/run")
        sock (str rdir "/factd.sock")
        out-new (str root "/new.edn")
        out-old (str root "/old.edn")
        out-probe (str root "/probe.edn")
        _ (fs/create-dirs sdir)
        _ (fs/create-dirs rdir)
        daemon (spawn-pinned 5 [factd-bin "serve" "--dir" sdir "--runtime-dir" rdir] {:err :string})]
    (try
      (wait-ready daemon)
      ;; Start all three subscribers simultaneously on the EXACT same live factd stream:
      ;;   1. Phase 0.5 new snabb (SeqCursor + SegAttrFilter, --stats)
      ;;   2. Legacy pre-Phase-0.5 snabb binary (if available) for real CPU/wall A/B
      ;;   3. Baseline 1-second scanTimeRange + map-before-filter exact counter probe
      (let [w-new (spawn-pinned 6 [new-snabb this-file "--watch-noisy" sdir sock "false" out-new] {:err :inherit :out :inherit})
            w-old (when (and old-snabb (fs/exists? old-snabb))
                    (spawn-pinned 7 [old-snabb this-file "--watch-noisy" sdir sock "true" out-old] {:err :inherit :out :inherit}))
            w-probe (spawn-pinned 3 [new-snabb this-file "--watch-probe" sdir sock out-probe] {:err :inherit :out :inherit})
            sync-e (snabb.facts/entity-id "bench" "sync")
            noise-e (snabb.facts/entity-id "bench" "noise")
            watch-e (snabb.facts/entity-id "bench" "watched")
            ready-files (cond-> [(str out-new ".ready") (str out-probe ".ready")]
                          w-old (conj (str out-old ".ready")))]
        ;; Handshake until all watchers are subscribed.
        (loop [attempt 0]
          (when-not (every? fs/exists? ready-files)
            (when (> attempt 200) (throw (ex-info "noisy watchers ready timeout" {:ready-files ready-files})))
            (snabb.facts/emit-sync! sock [{:e sync-e :a :bench/ready :v attempt :op :assert}])
            (Thread/sleep 20)
            (recur (inc attempt))))

        ;; Stream 1,000 unrelated Datoms/s (10 datoms every 10 ms) + 10 watched Datoms/s (1 every 100 ms).
        (let [r-noise (snabb.facts/ring-open (str rdir "/rings/noise.ring") 1 {:wake :manual :sock sock})
              ticks (* duration-s 100)
              noise-attrs [:noise/a0 :noise/a1 :noise/a2 :noise/a3 :noise/a4 :noise/a5 :noise/a6 :noise/a7]
              start-ns (System/nanoTime)
              cpu-new-0 (read-proc-cpu-ms (.pid (:proc w-new)))
              cpu-old-0 (when w-old (read-proc-cpu-ms (.pid (:proc w-old))))]
          (try
            (dotimes [tick ticks]
              (dotimes [k 10]
                (assert (snabb.facts/ring-push! r-noise noise-e (nth noise-attrs (mod k 8)) (+ (* tick 10) k))))
              (when (zero? (mod tick 10))
                (assert (snabb.facts/ring-push! r-noise watch-e :bench/watched (quot tick 10))))
              ;; Emit a tick marker so the baseline probe wakes at the same 100 Hz notification rate.
              (assert (snabb.facts/ring-push! r-noise sync-e :bench/tick tick))
              (assert (true? ((resolve 'snabb.facts/ring-wake!) r-noise)))
              (let [target-ns (+ start-ns (* (inc tick) 10000000))
                    rem-ms (quot (- target-ns (System/nanoTime)) 1000000)]
                (when (pos? rem-ms) (Thread/sleep rem-ms))))
            (snabb.facts/emit-sync! sock [{:e sync-e :a :bench/done :v 1 :op :assert}])
            (let [done-files (cond-> [(str out-new ".done") (str out-probe ".done")]
                               w-old (conj (str out-old ".done")))]
              (loop [i 0]
                (when-not (every? fs/exists? done-files)
                  (when (> i 500) (throw (ex-info "noisy watchers done timeout" {})))
                  (Thread/sleep 20)
                  (recur (inc i)))))
            (let [cpu-new-1 (read-proc-cpu-ms (.pid (:proc w-new)))
                  cpu-old-1 (when w-old (read-proc-cpu-ms (.pid (:proc w-old))))]
              ;; Stop factd so watchers close cleanly and emit stats.
              (p/destroy daemon)
              (deref daemon 5000 nil)
              (assert (zero? (:exit @w-new)) "new watcher failed")
              (assert (zero? (:exit @w-probe)) "probe watcher failed")
              (when w-old (assert (zero? (:exit @w-old)) "old watcher failed"))
              (let [new-res (edn/read-string (slurp out-new))
                    probe-res (edn/read-string (slurp out-probe))
                    old-res (when w-old (edn/read-string (slurp out-old)))
                    st (:watch-result new-res)
                    after-notifs (max 1 (:notifications st))
                    before-notifs (max 1 (:notifications probe-res))
                    after-scanned-per-notif (/ (double (:datoms-scanned st)) (double after-notifs))
                    before-scanned-per-notif (/ (double (:window-scanned probe-res)) (double before-notifs))
                    watched-n (max 1 (:delivered new-res))
                    control-n (- (:delivered st) (:delivered new-res))
                    after-maps-per-watched (/ (double (- (:maps-boxed st) control-n)) (double watched-n))
                    before-maps-per-watched (/ (double (:maps-boxed probe-res)) (double watched-n))]
                {:duration-s duration-s
                 :stream {:unrelated-emitted (* ticks 10)
                          :watched-emitted (quot ticks 10)
                          :ticks ticks}
                 :before {:notifications (:notifications probe-res)
                          :total-window-scanned (:window-scanned probe-res)
                          :scanned-per-notification before-scanned-per-notif
                          :total-maps-boxed (:maps-boxed probe-res)
                          :maps-boxed-per-watched before-maps-per-watched
                          :non-matching-maps-boxed (- (:maps-boxed probe-res) watched-n)
                          :legacy-snabb-cpu-ms (when (and cpu-old-0 cpu-old-1) (- cpu-old-1 cpu-old-0))
                          :legacy-delivered (:delivered old-res)}
                 :after  {:notifications (:notifications st)
                          :total-datoms-scanned (:datoms-scanned st)
                          :scanned-per-notification after-scanned-per-notif
                          :total-maps-boxed (:maps-boxed st)
                          :delivered-total (:delivered st)
                          :watched-delivered (:delivered new-res)
                          :maps-boxed-per-watched after-maps-per-watched
                          :non-matching-maps-boxed (- (:maps-boxed st) (:delivered st))
                          :dict-refreshes (:dict-refreshes st)
                          :sealed-spillovers (:sealed-spillovers st)
                          :new-snabb-cpu-ms (when (and cpu-new-0 cpu-new-1) (- cpu-new-1 cpu-new-0))}
                 :speedup {:scan-reduction-x (/ before-scanned-per-notif (max 0.001 after-scanned-per-notif))
                           :map-boxing-reduction-x (/ before-maps-per-watched (max 0.001 after-maps-per-watched))}}))
            (finally
              (snabb.facts/ring-close! r-noise)))))
      (finally
        (p/destroy daemon)
        (deref daemon 5000 nil)
        (fs/delete-tree root)))))

(defn -main [& args]
  (case (first args)
    "--watch-lat"
    (let [[_ sdir sock warmup n-iters out-path] args]
      (run-watch-lat-worker sdir sock (Long/parseLong warmup) (Long/parseLong n-iters) out-path))

    "--prod-lat"
    (let [[_ rdir sock mode warmup n-iters] args]
      (run-lat-producer rdir sock mode (Long/parseLong warmup) (Long/parseLong n-iters)))

    "--watch-noisy"
    (let [[_ sdir sock legacy? out-path] args]
      (run-watch-noisy-worker sdir sock (= legacy? "true") out-path))

    "--watch-probe"
    (let [[_ sdir sock out-path] args]
      (run-watch-baseline-probe sdir sock out-path))

    ;; Top-level benchmark driver
    (let [[factd-bin new-snabb old-snabb] args
          _ (when-not (and factd-bin new-snabb)
              (binding [*out* *err*]
                (println "Usage: bench_phase05.clj <factd-bin> <new-snabb-bin> [old-snabb-bin]"))
              (System/exit 2))
          n-iters 300
          warmup 20
          _ (println "Running Benchmark A1: legacy poll-only fallback (N=300, P-cores 4->5->6)...")
          lat-poll (run-latency-ab factd-bin new-snabb "poll" warmup n-iters)
          _ (println "Running Benchmark A2: Phase 0.5 eventfd(2) wake (N=300, P-cores 4->5->6)...")
          lat-wake (run-latency-ab factd-bin new-snabb "wake" warmup n-iters)
          _ (println "Running Benchmark B: noisy stream 1,000 unrelated/s + 10 watched/s (5 s, P-cores)...")
          noisy (run-noisy-ab factd-bin new-snabb old-snabb 5)
          result {:latency-poll-only lat-poll
                  :latency-eventfd-wake lat-wake
                  :latency-speedup {:p50-x (/ (:p50-us lat-poll) (max 0.001 (:p50-us lat-wake)))
                                    :p99-x (/ (:p99-us lat-poll) (max 0.001 (:p99-us lat-wake)))}
                  :noisy-stream noisy}]
      (println "\n=== STRÖM Phase 0.5 A/B Benchmark Results (EDN) ===")
      (prn result))))

(apply -main *command-line-args*)
