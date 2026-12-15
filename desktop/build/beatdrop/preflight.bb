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

(defn herd-log
  "The last n lines of a system service's log, via the agent's sudo rule."
  [service n]
  (let [{:keys [exit out err]} (sh "sudo" "-n" "herd" "status" service "-n" (str n))]
    (when (zero? exit) out)))

(defn- module-path [m] (str/trim (out "modinfo" "-n" m)))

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
  (let [log (or (herd-log "beatdropd" 400) "")
        cfg-log (or (herd-log "beatdropd-config" 50) "")
        mx (mixer)
        ls (limits log)
        temps (coil-temps)]
    [["Gravity's speaker-safety module is loaded"
      (fs/exists? "/sys/module/snd_soc_apple_speaker_safety")]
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
     ["beatdropd is running" (str/includes? (or (herd-log "beatdropd" 1) "") "It is running")]
     ["beatdropd-config verified AID4.json" (str/includes? (or (herd-log "beatdropd-config" 1) "") "It is running") cfg-log]
     ["beatdropd verified AID4 (MacBook Air M1, 2 drivers)"
      (boolean (re-find #"verified config.*acoustic_id=4 drivers=2" log))]
     ["both drivers capped at 105/120 C, 9 V full scale, 50 C ambient"
      (limits-safe? ls)
      (vec ls)]
     ["kernel Speaker Channel Map matches AID4" (str/includes? log "verified kernel Speaker Channel Map")]
     ["amp gain at or below the J313 cap (10 = 8.9 Vpk)"
      (let [g (concat (mx "Left Amp Gain Volume") (mx "Right Amp Gain Volume"))]
        (and (seq g) (every? #(<= % amp-gain-cap) g)))
      [(mx "Left Amp Gain Volume") (mx "Right Amp Gain Volume")]]
     ["no Speaker Protection Fault latched"
      (every? zero? (or (mx "Speaker Protection Fault") [1]))
      (mx "Speaker Protection Fault")]
     ["no warnings or errors in beatdropd's log"
      (empty? (filter #(re-find alarm %) (str/split-lines log)))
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
