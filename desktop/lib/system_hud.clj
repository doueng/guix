(ns system-hud
  (:require [clojure.string :as str]))

(def gib (* 1024.0 1024.0 1024.0))

(defn- fmt [pattern & xs] (apply format pattern xs))

(defn- tone [v warn danger & {:keys [low?]}]
  (when (some? v)
    (let [worse? (if low? <= >=)]
      (cond (worse? v danger) :danger (worse? v warn) :warn :else :ok))))

(defn- age [ms] (cond (nil? ms) "no sample"
                      (< ms 90000) (str (quot ms 1000) " s ago")
                      (< ms 5400000) (str (quot ms 60000) " min ago")
                      :else (str (quot ms 3600000) " h ago")))

(defn power-section [{:keys [power-uw capacity status end-threshold time-to-empty-s time-to-full-s cap-asked]}]
  (let [w (some-> power-uw Math/abs (/ 1e6))
        charging? (= "Charging" status)
        capped? (and end-threshold (< end-threshold 100))]
    {:id :power :title "Power"
     :rows (cond-> []
             w (conj {:label "Draw" :value (fmt "%.1f W" w)
                      :meter (min 1.0 (/ w 30.0))
                      :tone (if charging? :ok (tone w 12 25))
                      :note (if charging? "charging" (str/lower-case (or status "")))})
             capacity (conj {:label "Battery" :value (str capacity " %")
                             :meter (/ capacity 100.0)
                             :tone (if charging? :ok (tone capacity 25 10 :low? true))
                             :note (let [s (if charging? time-to-full-s time-to-empty-s)]
                                     (when (and s (pos? s))
                                       (str (fmt "%d:%02d" (quot s 3600) (quot (mod s 3600) 60))
                                            (if charging? " to full" " left"))))})
             end-threshold (conj {:label "Charge cap"
                                  :value (cond cap-asked (str cap-asked " % asked…")
                                               capped? (str end-threshold " %")
                                               :else "off (100 %)")
                                  :tone (when capped? :ok)
                                  :note "C toggles 80 %"}))}))

(defn memory-section [{:keys [mem-total-kb mem-avail-kb swap-used-kb zram-orig-kb zram-used-kb psi-some-ms psi-full-ms psi-window-ms] :as host}]
  (when host
    (let [used (when (and mem-total-kb mem-avail-kb) (/ (double (- mem-total-kb mem-avail-kb)) mem-total-kb))
          pct #(when % (/ (* 100.0 %) (or psi-window-ms 60000)))
          some-p (pct psi-some-ms) full-p (pct psi-full-ms)]
      {:id :memory :title "Memory"
       :rows (cond-> []
               used (conj {:label "RAM"
                           :value (fmt "%.1f of %.1f GiB" (/ (- mem-total-kb mem-avail-kb) 1048576.0) (/ mem-total-kb 1048576.0))
                           :meter used :tone (tone used 0.8 0.92)})
               swap-used-kb (conj {:label "zram"
                                   :value (if (and zram-orig-kb zram-used-kb (pos? zram-used-kb))
                                            (fmt "%.1f GiB in %.1f GiB" (/ zram-orig-kb 1048576.0) (/ zram-used-kb 1048576.0))
                                            (fmt "%.1f GiB swapped" (/ swap-used-kb 1048576.0)))
                                   :note (when (and zram-orig-kb zram-used-kb (pos? zram-used-kb))
                                           (fmt "%.1f× compressed" (/ (double zram-orig-kb) zram-used-kb)))})
               some-p (conj {:label "Pressure"
                             :value (fmt "%.1f %% / %.1f %%" some-p (or full-p 0.0))
                             :meter (min 1.0 (/ some-p 10.0))
                             :tone (tone (or full-p 0.0) 2.0 10.0)
                             :note "PSI stalled: some / full"}))})))

(defn machine-section [{:keys [cpu-pct load1 temp-max-c] :as host}]
  (when host
    {:id :machine :title "Machine"
     :rows (cond-> []
             cpu-pct (conj {:label "CPU" :value (fmt "%.0f %%" (double cpu-pct))
                            :meter (/ cpu-pct 100.0) :tone (tone cpu-pct 60 90)
                            :note (when load1 (fmt "load %.2f" (double load1)))})
             temp-max-c (conj {:label "Temperature" :value (fmt "%.0f °C" (double temp-max-c))
                               :tone (tone temp-max-c 75 90)}))}))

(defn silicon-section
  "SCHED is obs.silicon's parse of j313-schedctl or {:error}, FACTS what the
  sampler last told the scheduler (it stands in for a silent schedctl), ANE its
  parse of ane-d."
  [{:keys [sched facts ane]}]
  (let [regime (or (:regime sched) (some-> (:regime facts) name))
        spill (if (some? (:p-spill? sched)) (:p-spill? sched) (:allow-p-spill? facts))
        heat-w (or (get-in ane [:governor :heatpipe-w]) (some-> (:heatpipe-ewma-mw facts) (/ 1000.0)))]
    {:id :silicon :title "Apple Silicon"
     :rows [{:label "Scheduler"
             :value (cond regime (str regime (when-let [us (:slice-us sched)] (fmt ", %.1f ms slices" (/ us 1000.0))))
                          (:state sched) (:state sched)
                          :else "no answer")
             :tone (cond (= "hot-stress" regime) :warn regime :ok :else :warn)
             :note (if (some? spill) (str "P-spill " (if spill "on" "off")) (:error sched))}
            {:label "Neural Engine"
             :value (cond (:error ane) "no answer"
                          (seq (:models ane)) (str (str/join ", " (map :key (:models ane))) ", " (:pinned-mib ane) " MiB")
                          :else "no model resident")
             :tone (when (:error ane) :warn)
             :note (or (:error ane) (when heat-w (fmt "heatpipe %.1f W" (double heat-w))))}]}))

(defn top-section [procs mem-total-kb]
  (when (seq procs)
    {:id :top :title "Top processes"
     :rows (vec (for [{:keys [label count pss-kb]} (take 5 (sort-by (comp - :pss-kb) procs))]
                  {:label (if (> count 1) (str count " ×") "1") :value label
                   :meter (when mem-total-kb (/ (double pss-kb) mem-total-kb))
                   :note (if (< pss-kb 1048576) (fmt "%d MiB" (quot pss-kb 1024)) (fmt "%.1f GiB" (/ pss-kb 1048576.0)))}))}))

(defn disk-section [disks]
  (when (seq disks)
    {:id :disk :title "Disk"
     :rows (vec (for [{:keys [mount free-bytes total-bytes]} disks
                      :when (and free-bytes total-bytes (pos? total-bytes))
                      :let [free (/ (double free-bytes) total-bytes)]]
                  {:label mount
                   :value (fmt "%.0f GiB free" (/ free-bytes gib))
                   :meter (- 1.0 free)
                   :tone (tone free 0.15 0.05 :low? true)
                   :note (fmt "of %.0f GiB, %.0f %% used" (/ total-bytes gib) (* 100 (- 1.0 free)))}))}))

(def on-you-sections #{:stopped :holding-up :waiting})

(defn varv-section [sections]
  (cond
    (nil? sections) {:id :varv :title "varv" :rows [{:label "Workers" :value "…"} {:label "On you" :value "…"}]}
    (:error sections) {:id :varv :title "varv" :rows [{:label "Queue" :value "unreachable" :tone :warn :note (:error sections)}]}
    :else
    (let [threads (mapcat :threads sections)
          on-you (mapcat :threads (filter #(on-you-sections (:section %)) sections))
          running (filter #(= :working (:execution %)) threads)
          queued (filter #(= :queued (:execution %)) threads)]
      {:id :varv :title "varv"
       :rows (into [{:label "Workers" :value (str (count running) " running"
                                                    (when (seq queued) (str ", " (count queued) " queued")))}
                    {:label "On you" :value (if (seq on-you) (str (count on-you) " waiting") "nothing")
                     :tone (if (seq on-you) :warn :ok)}]
                   (for [t (take 3 on-you)]
                     {:label (str "  " (:id t)) :value (str (:title t)) :tone nil}))})))

(defn- fix-of [{:keys [fix]}]
  (cond (:run fix) "make refresh"
        (str/includes? (str (:manual fix)) "re-login") "re-login"
        (str/starts-with? (str (:manual fix)) "make ") (first (str/split (:manual fix) #" \("))
        :else (str/join " " (take 3 (str/split (str (:cmd fix)) #" ")))))

(defn stale-section [rows]
  (cond
    (nil? rows) {:id :stale :title "make status" :rows [{:label "Checking" :value "…"}]}
    (:error rows) {:id :stale :title "make status" :rows [{:label "Status" :value "failed" :tone :warn :note (:error rows)}]}
    :else
    (let [stale (filter #(#{:stale :down} (:state %)) rows)]
      {:id :stale :title "make status"
       :rows (if (empty? stale)
               [{:label "Components" :value (str "all " (count rows) " fresh") :tone :ok}]
               (into [{:label "Stale" :value (str (count stale) " of " (count rows)) :tone :warn}]
                     (for [r (take 5 (sort-by #(if (get-in % [:fix :run]) 1 0) stale))]
                       {:label (str "  " (:id r)) :value (str/replace (str (:label r)) #" \(.*\)$" "")
                        :tone (when-not (get-in r [:fix :run]) :warn)
                        :note (fix-of r)})))})))

(defn- until [now ms]
  (let [m (max 0 (quot (- ms now) 60000))]
    (cond (< m 60) (str m " min")
          (< m 2880) (str (quot m 60) " h" (when (< m 600) (str " " (mod m 60) " min")))
          :else (str (quot m 1440) " d"))))

(defn- pool-row [now {:keys [name windows error]}]
  (if error
    {:label name :value "unavailable" :tone :warn :note error}
    (let [tight (apply min-key :left windows)]
      {:label name
       :value (str/join " · " (for [{:keys [window left]} windows] (fmt "%d %% %s" (Math/round (* 100.0 left)) window)))
       :meter (- 1.0 (:left tight))
       :tone (tone (:left tight) 0.25 0.1 :low? true)
       :note (when (and (:resets-at tight) (> (:resets-at tight) now) (< (:left tight) 1.0))
               (str (:window tight) " resets in " (until now (:resets-at tight))))})))

(defn- epoch-ms [s]
  (let [ms (try (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse (str s)))) (catch Exception _ nil))]
    (when (and ms (pos? ms)) ms)))

(def ^:private window-order {"5h" 0 "7d" 1})

(def ^:private claude-windows
  [[:five_hour "5h"] [:seven_day "7d"] [:seven_day_opus "7d Opus"] [:seven_day_sonnet "7d Sonnet"]])

(defn claude-pool
  "The Claude subscription pool from Anthropic's oauth/usage PAYLOAD (utilization in percent)."
  [payload]
  {:name "Claude"
   :windows (vec (for [[k w] claude-windows
                       :let [{:keys [utilization resets_at]} (get payload k)]
                       :when (number? utilization)]
                   {:window w :left (max 0.0 (- 1.0 (/ utilization 100.0))) :resets-at (epoch-ms resets_at)}))})

(defn agy-pools
  "The model pools in `agy usage --json`'s command data: Gemini, and Antigravity's own Claude/GPT pool as Claude (agy)."
  [{:keys [groups]}]
  (vec (for [{:keys [name buckets]} groups
             :let [short (first (str/split (str name) #"\s+"))]]
         {:name (if (= "Gemini" short) short (str short " (agy)"))
          :windows (->> buckets
                        (keep (fn [{:keys [window remaining_fraction reset_time]}]
                                (when (number? remaining_fraction)
                                  {:window (if (= "weekly" window) "7d" (str window))
                                   :left (double remaining_fraction) :resets-at (epoch-ms reset_time)})))
                        (sort-by #(window-order (:window %) 9))
                        vec)})))

(defn usage-section
  "What is left of each model pool's usage windows. POOLS is nil before the
  first answer, else [{:name :windows [{:window :left :resets-at}]} or {:name :error}],
  :left the fraction remaining and :resets-at epoch ms."
  [now pools]
  {:id :usage :title "Usage left"
   :rows (if (nil? pools)
           [{:label "Models" :value "…"}]
           (vec (for [p pools :when (or (:error p) (seq (:windows p)))] (pool-row now p))))})

(def max-rows
  "What segel's panel has room for on this 1000 px high screen under nine section titles."
  28)

(defn fit-rows
  "SECTIONS within max-rows. The indented rows name single stale components and
  waiting threads, whose counts stay in the row above, so the last of those go."
  [sections]
  (loop [sections (vec sections), over (- (reduce + (map (comp count :rows) sections)) max-rows)]
    (let [i (when (pos? over)
              (last (keep-indexed (fn [i s] (when (str/starts-with? (str (:label (peek (vec (:rows s))))) "  ") i)) sections)))]
      (if i (recur (update-in sections [i :rows] (comp pop vec)) (dec over)) sections))))

(defn hud-data [{:keys [now host bat disks] :as r}]
  (let [cap? (some-> bat :end-threshold (< 100))]
    {:title "System"
     :note (str "obs " (age (when (:at host) (- now (:at host)))))
     :sections (fit-rows (keep identity
                          [(when bat (power-section bat))
                           (memory-section host)
                           (machine-section host)
                           (when (contains? r :silicon) (silicon-section (:silicon r)))
                           (when (contains? r :top) (top-section (:top r) (:mem-total-kb host)))
                           (disk-section disks)
                           (when (contains? r :usage) (usage-section now (:usage r)))
                           (when (contains? r :varv) (varv-section (:varv r)))
                           (when (contains? r :stale) (stale-section (:stale r)))]))
     :keys [["C" (if cap? "Charge to 100 %" "Cap at 80 %")] ["T" "obs top"] ["Esc" "Close"]]}))

(defn next-cap [end-threshold]
  (if (and end-threshold (< end-threshold 100)) 100 80))
