;; The speaker safety gate for beatdrop (T492): checks, without making a
;; sound, that every layer of protection is in place before anything plays.
;;
;;   snabb desktop/build/beatdrop/preflight.bb [--json]
;;
;; Exits 0 only when every check passes.  Each check is one layer:
;; Gravity's kernel modules and their lease watchdog, beatdropd running with
;; the verified AID4 tuning and the 120 C coil cap, the amplifier gain cap,
;; no latched fault, speakersafetyd not fighting for the lease, the coil
;; model's temperature, and the PipeWire sink in front of it all.
(ns beatdrop.preflight
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def max-coil-c 120.0)
(def onset-c 105.0)
;; The J313's TAS5770 analog gain cap in macaudio (step 10 = 16 dBV, 8.9 Vpk),
;; which AID4's volts_full_scale of 9 V assumes.
(def amp-gain-cap 10)

(defn- sh [& args] (apply p/sh {:continue true} args))
(defn- out [& args] (:out (apply sh args)))

(defn herd-status
  "herd status for a system service, via the agent's sudo rule."
  [service]
  (let [{:keys [exit out]} (sh "sudo" "-n" "herd" "status" service)]
    (when (zero? exit) out)))

(defn last-run
  "The lines of beatdropd's log from its last start, which logs each
  driver's thermal limits first; nil when the log shows no start."
  [log]
  (let [lines (vec (str/split-lines (str/replace log #"\x1b\[[0-9;]*m" "")))
        start? #(str/includes? % "thermal limits driver=")
        end (some #(when (start? (lines %)) %) (reverse (range (count lines))))]
    (when end
      (let [begin (loop [i end] (if (and (pos? i) (start? (lines (dec i)))) (recur (dec i)) i))]
        (str/join "\n" (subvec lines begin))))))

(defn beatdropd-log
  "beatdropd's log since its last start, via the agent's sudo rule (the
  file is root's), or nil when unreadable, so every check on it fails."
  []
  (let [{:keys [exit out]} (sh "sudo" "-n" "/run/current-system/profile/bin/tail"
                               "-n" "100" "/var/log/beatdropd.log")]
    (when (zero? exit) (last-run out))))

(defn- module-path [m] (str/trim (out "modinfo" "-n" m)))

(defn kernel-of
  "The store path of a system's kernel profile, which holds the modules
  (Gravity's macaudio among them), or nil when it is missing."
  [system]
  (let [k (str system "/kernel")]
    (when (fs/exists? k) (str (fs/real-path k)))))

(defn kernel-current?
  "True when the booted kernel profile is the switched system's.  After a
  switch that changes the kernel or its modules it differs until a reboot,
  and the old modules keep running."
  [booted current]
  (and (some? booted) (= booted current)))

(defn mixer
  "amixer contents for card 0 as {name [values]}."
  []
  (->> (str/split (out "amixer" "-c" "0" "contents") #"(?m)^numid=")
       (keep (fn [blk]
               (when-let [n (second (re-find #"name='([^']+)'" blk))]
                 [n (some->> (re-find #"(?m)^\s+: values=(.*)$" blk) second (re-seq #"-?\d+") (mapv parse-long))])))
       (into {})))

(defn coil-temps
  "Modelled coil temperatures (C) from beatdropd's thermal state: ambient
  50 C (AID4's worst case) plus the magnet and coil rises."
  []
  (let [f "/var/lib/beatdropd/thermal_state.json"]
    (when (fs/readable? f)
      (for [[driver {:strs [dt_coil_c dt_magnet_c]}] (get (json/parse-string (slurp f)) "drivers")]
        [driver (+ 50.0 dt_magnet_c dt_coil_c)]))))

(def alarm #"(?i)\b(WARN|ERROR|fault|clip(ping|ped)?|xrun)|fail-closed")

(defn limits
  "The per-driver thermal limits beatdropd logs at start."
  [log]
  (for [[_ driver soft hard amb vfs mode]
        (re-seq #"thermal limits driver=(\S+) soft_limit_c=([\d.]+) hard_limit_c=([\d.]+) ambient_c=([\d.]+) volts_full_scale=([\d.]+) sense_mode=(\S+)" log)]
    {:driver driver :soft (parse-double soft) :hard (parse-double hard)
     :ambient (parse-double amb) :vfs (parse-double vfs) :mode mode}))

(defn limits-safe?
  "Both J313 drivers start limiting by 105 C, never pass 120 C, assume at
  least 50 C ambient and at most 9 V full scale."
  [ls]
  (and (= 2 (count ls))
       (every? (fn [{:keys [soft hard ambient vfs]}]
                 (and (<= soft onset-c) (<= hard max-coil-c) (>= ambient 50.0) (<= vfs 9.0)))
               ls)))

(defn checks []
  (let [log* (beatdropd-log)
        log (or log* "")
        cfg-status (or (herd-status "beatdropd-config") "")
        mx (mixer)
        ls (limits log)
        temps (coil-temps)]
    [["Gravity's speaker-safety module is loaded"
      (fs/exists? "/sys/module/snd_soc_apple_speaker_safety")]
     ["the running kernel and modules are the switched system's (else reboot)"
      (kernel-current? (kernel-of "/run/booted-system") (kernel-of "/run/current-system"))
      [(kernel-of "/run/booted-system") (kernel-of "/run/current-system")]]
     ["snd-soc-macaudio is Gravity's (from updates/), not the stock one"
      (and (fs/exists? "/sys/module/snd_soc_macaudio")
           (str/includes? (module-path "snd-soc-macaudio") "/updates/"))
      (module-path "snd-soc-macaudio")]
     ["please_blow_up_my_speakers is 0"
      (= "0" (str/trim (or (some-> "/sys/module/snd_soc_macaudio/parameters/please_blow_up_my_speakers"
                                     (#(when (fs/exists? %) (slurp %))))
                           "0")))]
     ["speakersafetyd is not running (beatdropd owns the lease)"
      (not (str/includes? (out "ps" "-eo" "comm") "speakersafetyd"))]
     ["beatdropd is running" (str/includes? (or (herd-status "beatdropd") "") "It is running")]
     ;; A one-shot reads as stopped once done; beatdropd requires it, and
     ;; the next check reads beatdropd's own verification of the file.
     ["beatdropd-config left AID4.json in /var/lib/beatdropd"
      (and (fs/exists? "/var/lib/beatdropd/AID4.json")
           (not (re-find #"(?i)fail" cfg-status)))
      cfg-status]
     ["beatdropd verified AID4 (MacBook Air M1, 2 drivers)"
      (boolean (re-find #"verified config.*acoustic_id=4 drivers=2" log))]
     ["both drivers capped at 105/120 C, 9 V full scale, 50 C ambient"
      (limits-safe? ls)
      (vec ls)]
     ["the kernel exposes the Speaker Channel Map control" (contains? mx "Speaker Channel Map")]
     ["kernel Speaker Channel Map matches AID4" (str/includes? log "verified kernel Speaker Channel Map")]
     ["amp gain at or below the J313 cap (10 = 8.9 Vpk)"
      (let [g (concat (mx "Left Amp Gain Volume") (mx "Right Amp Gain Volume"))]
        (and (seq g) (every? #(<= % amp-gain-cap) g)))
      [(mx "Left Amp Gain Volume") (mx "Right Amp Gain Volume")]]
     ["no Speaker Protection Fault latched"
      (every? zero? (or (mx "Speaker Protection Fault") [1]))
      (mx "Speaker Protection Fault")]
     ["no warnings or errors in beatdropd's log since it started"
      (and (some? log*) (empty? (filter #(re-find alarm %) (str/split-lines log))))
      (vec (take 5 (filter #(re-find alarm %) (str/split-lines log))))]
     ["coil model readable and below the 105 C onset"
      (and (seq temps) (every? #(< (second %) onset-c) temps))
      (vec temps)]
     ["the Built-in Speakers sink (beatdropd-pw) exists"
      (str/includes? (out "pw-cli" "ls" "Node") "beatdropd.speakers")]
     ["the raw speaker PCM is hidden from PipeWire"
      (not (str/includes? (out "pw-cli" "ls" "Node") "Speaker\""))]]))

(defn -main [& args]
  (let [cs (checks)
        ok (every? second cs)]
    (if (some #{"--json"} args)
      (println (json/generate-string (mapv (fn [[n pass detail]] {:check n :pass (boolean pass) :detail detail}) cs)))
      (doseq [[n pass detail] cs]
        (println (if pass "PASS" "FAIL") n (if (and detail (not pass)) (str "  " (pr-str detail)) ""))))
    (println (if ok "preflight: all safety layers in place" "preflight: NOT SAFE, play nothing"))
    (System/exit (if ok 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
