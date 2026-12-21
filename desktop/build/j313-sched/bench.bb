#!/usr/bin/env snabb
;; 5-Worker Stress Harness for J313 M1 sched_ext (Baseline A EEVDF vs Baseline B uclamp vs Candidate C j313_sched).
;;
;; Measures interactive latency and thermal/power envelope under 5 concurrent
;; CPU + memory stress workers placed inside /sys/fs/cgroup/heavy/job-*,
;; querying virke.facts (:segel/frame-draw-us, :roder/latency-p99-us,
;; :obs/psi-some-ms, :obs/temp-max-c, :sched/regime) and j313-schedctl status.
;;
;; Usage:
;;   snabb desktop/build/j313-sched/bench.bb [--seconds 60] [--workers 5] [--label baseline-a] [--dry-run]
;;   snabb desktop/build/j313-sched/bench.bb ab [--seconds 30] [--workers 5] [--seed 1] [--out DIR] [--dry-run]
;;
;; `ab` is the EEVDF vs j313-sched gate.  It runs one arm per call, the arm
;; being whatever scheduler is live (it never starts or stops j313-schedd):
;; a seeded worker mix plus a wakeup-latency probe, saved as DIR/<arm>.edn.
;; Once both arms are saved it prints the comparison.  On the j313 arm the
;; compositor and focused lanes must have dispatched under the load, or the
;; run is vacuous (j313-sched had nothing to prioritise) and exits 1.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn parse-args [args]
  (loop [m {:seconds 30 :workers 5 :label "run" :dry-run false :roder-bench false
            :seed 1 :out (str (System/getProperty "user.home") "/.local/state/j313-sched/ab")}
         xs args]
    (if (empty? xs)
      m
      (case (first xs)
        "--seconds"     (recur (assoc m :seconds (Long/parseLong (second xs))) (nnext xs))
        "--workers"     (recur (assoc m :workers (Long/parseLong (second xs))) (nnext xs))
        "--label"       (recur (assoc m :label (second xs)) (nnext xs))
        "--dry-run"     (recur (assoc m :dry-run true) (next xs))
        "--roder-bench" (recur (assoc m :roder-bench true) (next xs))
        "--seed"        (recur (assoc m :seed (Long/parseLong (second xs))) (nnext xs))
        "--out"         (recur (assoc m :out (second xs)) (nnext xs))
        (do (binding [*out* *err*]
              (println "usage: bench.bb [ab] [--seconds N] [--workers N] [--seed N] [--out DIR] [--label NAME] [--roder-bench] [--dry-run]"))
            (System/exit 2))))))

(defn sh-edn [cmd]
  (try
    (let [r (apply p/sh cmd)]
      (when (zero? (:exit r))
        (edn/read-string (:out r))))
    (catch Exception _ nil)))

(defn read-sys [path]
  (when (fs/exists? path)
    (str/trim (slurp path))))

(defn read-hwmon-snapshot []
  (let [base "/sys/class/hwmon"]
    (when (fs/exists? base)
      (reduce
       (fn [acc dir]
         (reduce
          (fn [a f]
            (let [name (str (fs/file-name f))]
              (if (str/ends-with? name "_label")
                (let [lbl (str/trim (slurp (str f)))
                      inp (str (subs (str f) 0 (- (count (str f)) 6)) "_input")
                      val (when (fs/exists? inp)
                            (try (Long/parseLong (str/trim (slurp inp))) (catch Exception _ nil)))]
                  (cond
                    (and val (= lbl "Heatpipe Power")) (assoc a :heatpipe-mw (quot val 1000))
                    (and val (= lbl "Total System Power")) (assoc a :power-mw (quot val 1000))
                    (and val (or (str/includes? (str/lower-case lbl) "temp")
                                 (str/includes? (str/lower-case lbl) "hotspot")))
                    (update a :temp-max-mc (fn [cur] (max (or cur 0) val)))
                    :else a))
                a)))
          acc (fs/list-dir dir)))
       {} (fs/list-dir base)))))

(defn place-in-heavy! [pid]
  (when (fs/exists? "/run/root-helper/socket")
    (let [r (p/sh "snabb" "-e"
                  (str "(let [s (java.net.UnixDomainSocketAddress/of \"/run/root-helper/socket\")"
                       "      ch (java.nio.channels.SocketChannel/open s)]"
                       "  (with-open [c ch]"
                       "    (.write c (java.nio.ByteBuffer/wrap (.getBytes \"heavy-" pid "\\n\")))"
                       "    (let [b (java.nio.ByteBuffer/allocate 64)] (.read c b))))"))]
      (zero? (:exit r)))))

(defn spawn-worker [idx secs]
  ;; Pure CPU + bounded memory churn without touching user Chrome/segel or disk.
  (let [cmd (if (zero? (mod idx 2))
              ["snabb" "-e"
               (str "(let [end (+ (System/nanoTime) (* " secs " 1000000000))"
                    "      buf (byte-array (* 16 1024 1024))]"
                    "  (loop [i 0 acc 0]"
                    "    (when (< (System/nanoTime) end)"
                    "      (aset-byte buf (bit-and i 16777215) (unchecked-byte acc))"
                    "      (recur (inc i) (unchecked-add acc (bit-xor i 2654435761))))))")]
              ["snabb" "-e"
               (str "(let [end (+ (System/nanoTime) (* " secs " 1000000000))]"
                    "  (loop [i 0 acc 1]"
                    "    (when (< (System/nanoTime) end)"
                    "      (recur (inc i) (unchecked-add (unchecked-multiply acc 1664525) 1013904223)))))")])]
    (p/process cmd {:out :discard :err :discard})))

(defn collect-facts-summary [since-str]
  (let [frames (sh-edn ["facts" "q"
                        (str "{:find [?draw ?miss] :since \"" since-str "\""
                             " :where [[?f :segel/frame-draw-us ?draw ?t]"
                             "         [(optional [?f :segel/frame-miss? ?miss ?t])]]}")])
        roder  (sh-edn ["facts" "q"
                        (str "{:find [?p99] :since \"" since-str "\""
                             " :where [[?r :roder/latency-p99-us ?p99 ?t]]}")])]
    {:segel-frame-samples (when (sequential? frames) (count frames))
     :segel-missed-frames (when (sequential? frames)
                            (count (filter (fn [[_ miss]] (true? miss)) frames)))
     :segel-p99-draw-us   (when (and (sequential? frames) (seq frames))
                            (let [v (vec (sort (keep first frames)))]
                              (nth v (min (dec (count v)) (int (* 0.99 (count v)))))))
     :roder-p99-max-us    (when (and (sequential? roder) (seq roder))
                            (apply max (keep first roder)))}))

(defn probe-proc
  "A wakeup-latency probe: sleeps 1 ms `n` times and prints how late each
  wakeup was, in microseconds.  This is the latency an interactive task sees."
  [n]
  (p/process ["snabb" "-e"
              (str "(let [v (long-array " n ")]"
                   "  (dotimes [i " n "]"
                   "    (let [t (System/nanoTime)]"
                   "      (java.util.concurrent.locks.LockSupport/parkNanos 1000000)"
                   "      (aset v i (quot (- (System/nanoTime) t 1000000) 1000))))"
                   "  (prn (vec v)))")]
             {:out :string :err :discard}))

(defn pct [xs q]
  (when (seq xs)
    (let [v (vec (sort xs))]
      (nth v (min (dec (count v)) (int (* q (count v))))))))

(defn live-arm
  "Which scheduler is live: :j313 when sched_ext runs j313_sched, else :eevdf."
  []
  (let [state (read-sys "/sys/kernel/sched_ext/state")
        ops (read-sys "/sys/kernel/sched_ext/root/ops")]
    (if (and (= state "enabled") (some-> ops (str/starts-with? "j313_sched"))) :j313 :eevdf)))

(defn lane-deltas [before after]
  (let [b (get-in before [:stats :dispatches]) a (get-in after [:stats :dispatches])]
    (when (and (map? b) (map? a))
      (into {} (for [k (keys a)] [k (- (or (get a k) 0) (or (get b k) 0))])))))

(defn vacuous?
  "A j313 arm whose compositor and focused lanes never dispatched measured
  nothing j313-sched does differently from EEVDF."
  [arm lanes]
  (and (= arm :j313) (zero? (+ (get lanes :compositor 0) (get lanes :focused 0)))))

(defn shuffle-seeded [seed xs]
  (let [l (java.util.ArrayList. ^java.util.Collection xs)]
    (java.util.Collections/shuffle l (java.util.Random. seed))
    (vec l)))

(defn run-arm! [{:keys [seconds workers seed]}]
  (let [arm (live-arm)
        ;; The seed fixes the worker mix (which index churns memory), so both arms load alike.
        mix (vec (shuffle-seeded seed (range workers)))
        before (sh-edn ["j313-schedctl" "status"])
        procs (mapv #(spawn-worker % seconds) mix)
        heavy-ok (count (filter true? (map #(place-in-heavy! (.pid (:proc %))) procs)))
        probe (probe-proc (* seconds 500))
        lat (try (edn/read-string (:out @probe))
                 (finally (doseq [pr procs] (try (.destroyForcibly (:proc pr)) (catch Exception _ nil)))))
        after (sh-edn ["j313-schedctl" "status"])
        lanes (lane-deltas before after)]
    {:arm arm :seed seed :seconds seconds :workers workers :placed-in-heavy heavy-ok
     :kernel (str/trim (:out (p/sh "uname" "-r")))
     :regime (get-in after [:policy :regime])
     :probe {:n (count lat) :p50-us (pct lat 0.5) :p99-us (pct lat 0.99) :max-us (when (seq lat) (apply max lat))}
     :lane-dispatches lanes
     :focus (:focus after)
     :vacuous? (vacuous? arm lanes)}))

(defn compare-arms [a b]
  (let [d (fn [k] (when (and (get-in a [:probe k]) (get-in b [:probe k]))
                    (- (get-in b [:probe k]) (get-in a [:probe k]))))]
    {:eevdf (:probe a) :j313 (:probe b)
     :j313-minus-eevdf-us {:p50 (d :p50-us) :p99 (d :p99-us) :max (d :max-us)}
     :j313-vacuous? (:vacuous? b)}))

(defn ab! [{:keys [out dry-run] :as opts}]
  (if dry-run
    (let [st (sh-edn ["j313-schedctl" "status"])]
      (prn {:dry-run true :arm (live-arm) :lanes (get-in st [:stats :dispatches]) :focus (:focus st)}))
    (let [r (run-arm! opts)
          f (str out "/" (name (:arm r)) ".edn")]
      (fs/create-dirs out)
      (spit f (pr-str r))
      (prn r)
      (let [a (str out "/eevdf.edn") b (str out "/j313.edn")]
        (when (and (fs/exists? a) (fs/exists? b))
          (prn (compare-arms (edn/read-string (slurp a)) (edn/read-string (slurp b))))))
      (when (:vacuous? r)
        (binding [*out* *err*]
          (println "vacuous: the compositor and focused lanes got 0 dispatches under load, so j313-sched prioritised nothing"
                   (pr-str (:focus r))))
        (System/exit 1)))))

(when (= "ab" (first *command-line-args*))
  (ab! (parse-args (rest *command-line-args*)))
  (System/exit 0))

(let [{:keys [seconds workers label dry-run roder-bench]} (parse-args *command-line-args*)
      sched-state (read-sys "/sys/kernel/sched_ext/state")
      uclamp-max  (read-sys "/sys/fs/cgroup/heavy/cpu.uclamp.max")
      hw-start    (read-hwmon-snapshot)
      ctl-before  (sh-edn ["j313-schedctl" "status"])]
  (if dry-run
    (do (prn {:label label
              :dry-run true
              :workers workers
              :seconds seconds
              :sched-ext-state sched-state
              :heavy-uclamp-max uclamp-max
              :hw-start hw-start
              :j313-schedctl ctl-before})
        (System/exit 0))
    (let [t0 (System/currentTimeMillis)
          procs (mapv #(spawn-worker % seconds) (range workers))
          heavy-ok (count (filter true? (map #(place-in-heavy! (.pid (:proc %))) procs)))
          samples (atom [])]
      (try
        (loop []
          (let [elapsed (- (System/currentTimeMillis) t0)]
            (when (< elapsed (* seconds 1000))
              (swap! samples conj (read-hwmon-snapshot))
              (Thread/sleep 2000)
              (recur))))
        (finally
          (doseq [pr procs]
            (try (.destroyForcibly (:proc pr)) (catch Exception _ nil)))))
      (let [roder-out (when roder-bench
                        (:out (p/sh "sudo" "roder" "bench")))
            ctl-after (sh-edn ["j313-schedctl" "status"])
            ss @samples
            hp-max (when (seq ss) (apply max (cons 0 (keep :heatpipe-mw ss))))
            hp-avg (let [vs (keep :heatpipe-mw ss)]
                     (when (seq vs) (quot (reduce + vs) (count vs))))
            temp-max-c (let [vs (keep :temp-max-mc ss)]
                         (when (seq vs) (/ (double (apply max vs)) 1000.0)))
            facts-sum (collect-facts-summary (str (+ seconds 10) "s"))]
        (prn {:label label
              :seconds seconds
              :workers workers
              :placed-in-heavy heavy-ok
              :sched-ext-state sched-state
              :heavy-uclamp-max uclamp-max
              :heatpipe-mw-avg hp-avg
              :heatpipe-mw-max hp-max
              :temp-max-c temp-max-c
              :facts facts-sum
              :roder-bench roder-out
              :schedctl-before ctl-before
              :schedctl-after ctl-after})))))
