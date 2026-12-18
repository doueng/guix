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
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn parse-args [args]
  (loop [m {:seconds 30 :workers 5 :label "run" :dry-run false :roder-bench false}
         xs args]
    (if (empty? xs)
      m
      (case (first xs)
        "--seconds"     (recur (assoc m :seconds (Long/parseLong (second xs))) (nnext xs))
        "--workers"     (recur (assoc m :workers (Long/parseLong (second xs))) (nnext xs))
        "--label"       (recur (assoc m :label (second xs)) (nnext xs))
        "--dry-run"     (recur (assoc m :dry-run true) (next xs))
        "--roder-bench" (recur (assoc m :roder-bench true) (next xs))
        (do (binding [*out* *err*]
              (println "usage: bench.bb [--seconds N] [--workers N] [--label NAME] [--roder-bench] [--dry-run]"))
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
