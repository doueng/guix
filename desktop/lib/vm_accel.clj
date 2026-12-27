(ns vm-accel
  "Auto-select local /dev/kvm acceleration (with Apple Silicon P-core pinning
  for heterogeneous big.LITTLE CPUs) or TCG fallback for QEMU aarch64 VM tests."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def ^:private pcore-pmu-paths
  ["/sys/bus/event_source/devices/apple_firestorm_pmu/cpus"
   "/sys/bus/event_source/devices/apple_avalanche_pmu/cpus"
   "/sys/bus/event_source/devices/apple_everest_pmu/cpus"])

(defn parse-cpulist-count
  "Count logical CPUs named by a Linux cpulist string such as \"4-7\" or \"0,2-3\"."
  [s]
  (when (and (string? s) (not (str/blank? s)))
    (reduce (fn [n part]
              (let [p (str/trim part)]
                (cond
                  (str/blank? p) n
                  (str/includes? p "-")
                  (let [[a b] (map parse-long (str/split p #"-" 2))]
                    (if (and a b (>= b a)) (+ n (inc (- b a))) n))
                  :else (if (parse-long p) (inc n) n))))
            0
            (str/split s #","))))

(defn parse-pcore-cpulist
  "Given /proc/cpuinfo text, return a cpulist string for the highest CPU part
  when the host has heterogeneous cores (e.g. Apple M1 Icestorm 0x022 + Firestorm
  0x023), or nil when all cores share one CPU part (homogeneous host)."
  [cpuinfo]
  (let [entries (loop [lines (str/split-lines (or cpuinfo ""))
                       cur nil
                       acc []]
                  (if-let [l (first lines)]
                    (cond
                      (re-find #"^processor\s*:\s*(\d+)" l)
                      (recur (next lines)
                             {:cpu (parse-long (second (re-find #"^processor\s*:\s*(\d+)" l)))}
                             acc)
                      (and cur (re-find #"^CPU part\s*:\s*0x([0-9a-fA-F]+)" l))
                      (let [part (Long/parseLong (second (re-find #"^CPU part\s*:\s*0x([0-9a-fA-F]+)" l)) 16)]
                        (recur (next lines) nil (conj acc (assoc cur :part part))))
                      :else (recur (next lines) cur acc))
                    acc))
        by-part (group-by :part entries)]
    (when (> (count by-part) 1)
      (let [best-part (apply max (keys by-part))
            cpus (sort (map :cpu (get by-part best-part)))]
        (when (seq cpus)
          (if (and (> (count cpus) 1)
                   (= cpus (range (first cpus) (inc (last cpus)))))
            (str (first cpus) "-" (last cpus))
            (str/join "," cpus)))))))

(defn detect-pcore-cpulist
  "Return the P-core cpulist on heterogeneous Apple Silicon hosts, else nil."
  []
  (or (some (fn [p]
              (when (fs/readable? p)
                (let [s (str/trim (slurp p))]
                  (when (not (str/blank? s)) s))))
            pcore-pmu-paths)
      (when (fs/readable? "/proc/cpuinfo")
        (parse-pcore-cpulist (slurp "/proc/cpuinfo")))))

(defn kvm-available?
  "True when /dev/kvm (or DEV) exists and is both readable and writable."
  ([] (kvm-available? "/dev/kvm"))
  ([dev] (boolean (and (fs/exists? dev) (fs/readable? dev) (fs/writable? dev)))))

(defn qemu-accel-cmd
  "Compute {:mode :kvm|:tcg :cpulist str-or-nil :prefix [...] :args [...] :smp n}
  from {:kvm? bool :cpulist str-or-nil :smp n}."
  [{:keys [kvm? cpulist smp]}]
  (let [smp (max 1 (or smp 1))]
    (if kvm?
      (let [pinned-n (parse-cpulist-count cpulist)
            eff-smp (if (and pinned-n (pos? pinned-n)) (min smp pinned-n) smp)]
        {:mode :kvm
         :cpulist cpulist
         :smp eff-smp
         :prefix (if cpulist ["taskset" "-c" cpulist] [])
         :args ["-enable-kvm" "-cpu" "host" "-smp" (str eff-smp)]})
      {:mode :tcg
       :cpulist nil
       :smp smp
       :prefix []
       :args ["-cpu" "max" "-smp" (str smp)]})))

(defn local-accel
  "Detect local /dev/kvm + heterogeneous P-core pinning for a VM requesting SMP vCPUs."
  [{:keys [smp dev] :or {smp 4 dev "/dev/kvm"}}]
  (let [kvm? (kvm-available? dev)]
    (qemu-accel-cmd {:kvm? kvm?
                     :cpulist (when kvm? (detect-pcore-cpulist))
                     :smp smp})))
