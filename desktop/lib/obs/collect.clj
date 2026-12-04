;; One sample of the machine: host figures from /proc and /sys, and the
;; processes worth keeping. Reads the files ROOT names ("/" live, a fixture
;; directory in tests). PREV, an atom, carries the CPU counters from one sample
;; to the next, so CPU is reported over the interval between them.
(ns obs.collect
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [obs.proc :as proc]))

(defn- slurp-or [path]
  (try (with-open [in (java.io.FileInputStream. (str path))] (String. (.readAllBytes in)))
       (catch Exception _ nil)))

(defn- p [root & parts] (str (apply fs/path root parts)))

(defn- num-file [path] (some-> (slurp-or path) str/trim parse-long))

(def tick-ms 10)

(defn- page-kb
  "The page size in kB: this process's resident kB over its resident pages."
  [root]
  (let [kb (get (proc/kv-kb (slurp-or (p root "proc/self/status"))) "VmRSS")
        pages (some-> (slurp-or (p root "proc/self/statm")) (str/split #" ") second parse-long)]
    (if (and kb pages (pos? pages)) (max 4 (Math/round (/ (double kb) pages))) 4)))

(defn hwmon
  "{label value} of every labelled hwmon input under ROOT."
  [root]
  (into {} (for [dir (try (fs/list-dir (p root "sys/class/hwmon")) (catch Exception _ nil))
                 f (try (fs/list-dir dir "*_label") (catch Exception _ nil))
                 :let [label (some-> (slurp-or f) str/trim)
                       v (num-file (str/replace (str f) #"_label$" "_input"))]
                 :when (and label v)]
             [label v])))

(defn battery [root]
  (let [dir (first (filter #(= "Battery" (some-> (slurp-or (p % "type")) str/trim))
                           (try (fs/list-dir (p root "sys/class/power_supply")) (catch Exception _ nil))))]
    (when dir
      {:bat-pct (num-file (p dir "capacity"))
       :bat-status (some-> (slurp-or (p dir "status")) str/trim)})))

(defn- proc-rows [root page]
  (vec (for [d (fs/list-dir (p root "proc"))
             :let [pid (parse-long (str (fs/file-name d)))]
             :when pid
             :let [st (proc/stat (slurp-or (p d "stat")))]
             :when st
             :let [argv (remove str/blank? (str/split (or (slurp-or (p d "cmdline")) "") #"\x00"))
                   rss (proc/rss-kb (slurp-or (p d "statm")) page)]
             :when (and (seq argv) rss (pos? rss))]
         (assoc st :pid pid :argv argv :rss-kb rss))))

(defn sample
  "A sample at AT-MS: {:host {...} :procs [...]}. PREV, an atom, holds the
  CPU counters of the last sample; the first sample has no CPU figures."
  [root prev at-ms]
  (let [t0 (System/nanoTime)
        page (page-kb root)
        rows (proc-rows root page)
        [busy total] (proc/cpu-ticks (slurp-or (p root "proc/stat")))
        {last-busy :busy last-total :total last-ticks :ticks last-vm :vmstat last-psi :psi} @prev
        vm (proc/vmstat (slurp-or (p root "proc/vmstat")))
        psi (proc/psi (slurp-or (p root "proc/pressure/memory")))
        vm-d (proc/deltas last-vm vm)
        psi-d (proc/deltas last-psi psi)
        ticks (into {} (map (juxt (juxt :pid :start) :ticks)) rows)
        with-cpu (for [r rows
                       :let [before (get last-ticks [(:pid r) (:start r)])]]
                   (cond-> r before (assoc :cpu-ms (* tick-ms (- (:ticks r) before)))))
        ;; PSS only where cheap and allowed: candidates by RSS or CPU, our own processes.
        candidates (proc/keep-procs with-cpu {:n 60})
        kept (proc/keep-procs (for [r candidates]
                                (merge r (proc/rollup (slurp-or (p root "proc" (str (:pid r)) "smaps_rollup")))))
                              {})
        hw (hwmon root)
        temps (keep (fn [[k v]] (when (re-find #"(?i)temp|hotspot" k) v)) hw)
        load1 (some-> (slurp-or (p root "proc/loadavg")) (str/split #" ") first parse-double)
        self (get (proc/kv-kb (slurp-or (p root "proc/self/status"))) "VmRSS")]
    (reset! prev {:busy busy :total total :ticks ticks :vmstat vm :psi psi})
    {:host (merge {:at at-ms
                   :cpu-pct (when (and last-total (> total last-total))
                              (double (/ (Math/round (* 1000.0 (/ (- busy last-busy) (- total last-total)))) 10)))
                   :load1 load1
                   :power-mw (some-> (hw "Total System Power") (quot 1000))
                   :heatpipe-mw (some-> (hw "Heatpipe Power") (quot 1000))
                   :temp-max-c (when (seq temps) (/ (apply max temps) 1000.0))
                   :collector-rss-kb self
                   :collector-ms (quot (- (System/nanoTime) t0) 1000000)}
                  (proc/meminfo (slurp-or (p root "proc/meminfo")))
                  (proc/zram (slurp-or (p root "sys/block/zram0/mm_stat")))
                  ;; Pressure over the interval since the last sample: swap in
                  ;; and out in kB, the rest as counts, PSI stalls in ms.
                  (when vm-d
                    (cond-> (dissoc vm-d :swap-in-pages :swap-out-pages)
                      (:swap-in-pages vm-d) (assoc :swap-in-kb (* page (:swap-in-pages vm-d)))
                      (:swap-out-pages vm-d) (assoc :swap-out-kb (* page (:swap-out-pages vm-d)))))
                  (when psi-d
                    {:psi-some-ms (some-> (:psi-some-us psi-d) (quot 1000))
                     :psi-full-ms (some-> (:psi-full-us psi-d) (quot 1000))})
                  (battery root))
     :procs (mapv (fn [r] (-> r (assoc :at at-ms :label (proc/label (:argv r) (:comm r)) :cmd (proc/scrub-argv (:argv r)))
                              (select-keys [:at :pid :start :label :rss-kb :pss-kb :swap-kb :cpu-ms :cmd])))
                  kept)}))
