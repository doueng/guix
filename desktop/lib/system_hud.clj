;; The System HUD's data (T462): the readings a feed gathers, shaped into the
;; sections segel's HUD draws (segel.main/hud-update!). Pure, so
;; desktop/build/system-hud/test.bb checks the shaping without a machine.
;; desktop/bin/system-hud reads the sources and pushes the result.
(ns system-hud
  (:require [clojure.string :as str]))

(def gib (* 1024.0 1024.0 1024.0))

(defn- fmt [pattern & xs] (apply format pattern xs))

(defn- tone
  "The tone of V against WARN and DANGER, higher being worse (or lower,
  with :low? true)."
  [v warn danger & {:keys [low?]}]
  (when (some? v)
    (let [worse? (if low? <= >=)]
      (cond (worse? v danger) :danger (worse? v warn) :warn :else :ok))))

(defn- age [ms] (cond (nil? ms) "no sample"
                      (< ms 90000) (str (quot ms 1000) " s ago")
                      (< ms 5400000) (str (quot ms 60000) " min ago")
                      :else (str (quot ms 3600000) " h ago")))

;; ---------------------------------------------------------------- Power

(defn power-section
  "BAT: the battery's sysfs, read live: {:power-uw :capacity :status
  :end-threshold :time-to-empty-s :time-to-full-s :cap-asked}, where :cap-asked
  is the charge limit a request still waits for root-helper to apply."
  [{:keys [power-uw capacity status end-threshold time-to-empty-s time-to-full-s cap-asked]}]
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

;; ---------------------------------------------------------------- obs.db

(defn memory-section
  "HOST: obs.db's latest host row (its columns as keywords, _ for -),
  sampled over the minute before :at."
  [{:keys [mem-total-kb mem-avail-kb swap-used-kb zram-orig-kb zram-used-kb psi-some-ms psi-full-ms] :as host}]
  (when host
    (let [used (when (and mem-total-kb mem-avail-kb) (/ (double (- mem-total-kb mem-avail-kb)) mem-total-kb))
          ;; PSI over the collector's minute, as the share of time stalled.
          pct #(when % (/ (double %) 600.0))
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

;; ---------------------------------------------------------------- Disk

(defn disk-section
  "DISKS: [{:mount \"/\" :free-bytes :total-bytes}]. Headroom is what the
  disk alert (T458) guards: under 15 % free warns, under 5 % is danger."
  [disks]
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

;; ---------------------------------------------------------------- varv

(def on-you-sections
  "varv's sections whose threads wait on the person (varv.super.model)."
  #{:stopped :holding-up :waiting})

(defn varv-section
  "SECTIONS: varv super sections' :sections, or {:error msg}."
  [sections]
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

;; ---------------------------------------------------------------- make status

(defn- fix-of
  "What a stale row asks for: what you must do (re-login, make system) or
  make refresh."
  [{:keys [fix]}]
  (cond (:run fix) "make refresh"
        (str/includes? (str (:manual fix)) "re-login") "re-login"
        (str/starts-with? (str (:manual fix)) "make ") (first (str/split (:manual fix) #" \("))
        :else (str/join " " (take 3 (str/split (str (:cmd fix)) #" ")))))

(defn stale-section
  "ROWS: stale --edn's :rows (make status), or {:error msg}."
  [rows]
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

;; ---------------------------------------------------------------- The whole

(defn hud-data
  "The HUD's data from the readings: {:now ms :host obs-row :bat sysfs :disks
  [...] :varv sections :stale rows}; a key left out leaves its section out,
  so the feed may push a part."
  [{:keys [now host bat disks] :as r}]
  (let [cap? (some-> bat :end-threshold (< 100))]
    {:title "System"
     :note (str "obs " (age (when (:at host) (- now (:at host)))))
     :sections (vec (keep identity
                          [(when bat (power-section bat))
                           (memory-section host)
                           (machine-section host)
                           (disk-section disks)
                           (when (contains? r :varv) (varv-section (:varv r)))
                           (when (contains? r :stale) (stale-section (:stale r)))]))
     :keys [["C" (if cap? "Charge to 100 %" "Cap at 80 %")] ["Esc" "Close"]]}))

(defn next-cap
  "The charge limit a toggle asks for from the knob's value now."
  [end-threshold]
  (if (and end-threshold (< end-threshold 100)) 100 80))
