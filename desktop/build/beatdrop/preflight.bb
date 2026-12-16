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
  file is root's), or nil when unreadable, so every check on it fails.
  Reads the whole log via cat so startup lines never scroll past 100 lines,
  falling back to tail -n 100 before the sudoers update is switched in."
  []
  (let [read-log (fn [cmd]
                   (let [{:keys [exit out]} (apply sh "sudo" "-n" cmd)]
                     (when (zero? exit) out)))
        raw (or (read-log ["/run/current-system/profile/bin/cat" "/var/log/beatdropd.log"])
                (read-log ["/run/current-system/profile/bin/tail" "-n" "100" "/var/log/beatdropd.log"]))]
    (when raw (last-run raw))))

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
  "amixer contents for AppleJ313 as {name [values]}."
  []
  (->> (str/split (out "amixer" "-c" "AppleJ313" "contents") #"(?m)^numid=")
       (keep (fn [blk]
               (when-let [n (second (re-find #"name='([^']+)'" blk))]
                 [n (some->> (re-find #"(?m)^\s+: values=(.*)$" blk) second (re-seq #"-?\d+") (mapv parse-long))])))
       (into {})))

(defn coil-temps
  "Modelled coil temperatures (C) from beatdropd's thermal state: ambient
  50 C (AID4's worst case) plus the magnet, coil and closed-loop bias rises."
  []
  (let [f "/var/lib/beatdropd/thermal_state.json"]
    (when (fs/readable? f)
      (for [[driver {:strs [dt_coil_c dt_magnet_c closed_loop_bias_c]}] (get (json/parse-string (slurp f)) "drivers")]
        [driver (+ 50.0 dt_magnet_c dt_coil_c (or closed_loop_bias_c 0.0))]))))

(defn pw-objects
  "Parsed pw-dump objects, or nil when PipeWire cannot be queried."
  []
  (let [{:keys [exit out]} (sh "pw-dump")]
    (when (zero? exit)
      (try (json/parse-string out) (catch Exception _ nil)))))

(defn pw-beatdrop-sink?
  "True when PipeWire has the beatdropd.speakers Audio/Sink node."
  [objs]
  (boolean
   (some (fn [o]
           (and (= "PipeWire:Interface:Node" (get o "type"))
                (= "beatdropd.speakers" (get-in o ["info" "props" "node.name"]))
                (= "Audio/Sink" (get-in o ["info" "props" "media.class"]))))
         objs)))

(defn pw-raw-speaker-nodes
  "Any PipeWire nodes exposing the raw J313 speaker or V/I sense PCMs."
  [objs]
  (vec (for [o objs
             :when (= "PipeWire:Interface:Node" (get o "type"))
             :let [path (get-in o ["info" "props" "api.alsa.path"])]
             :when (#{"hw:AppleJ313,1" "hw:AppleJ313,2"} path)]
         path)))

(defn pw-headphone-device?
  "True when PipeWire still has the AppleJ313 ALSA device (3.5 mm jack / headset mic)."
  [objs]
  (boolean
   (some (fn [o]
           (and (= "PipeWire:Interface:Device" (get o "type"))
                (= "AppleJ313" (get-in o ["info" "props" "alsa.id"]))))
         objs)))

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
        temps (coil-temps)
        pw (pw-objects)
        raw-spk (when pw (pw-raw-speaker-nodes pw))
        blow-up-path "/sys/module/snd_soc_macaudio/parameters/please_blow_up_my_speakers"
        blow-up (when (fs/readable? blow-up-path) (str/trim (slurp blow-up-path)))]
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
      (= "0" blow-up)
      blow-up]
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
     ["coil model readable for both drivers and below the 105 C onset"
      (and (= 2 (count temps)) (every? #(< (second %) onset-c) temps))
      (vec temps)]
     ["the Built-in Speakers sink (beatdropd-pw) exists"
      (and (some? pw) (pw-beatdrop-sink? pw))]
     ["the raw speaker and sense PCMs are hidden from PipeWire"
      (and (some? pw) (empty? raw-spk))
      raw-spk]
     ["the built-in headphone jack device (AppleJ313) is present in PipeWire"
      (and (some? pw) (pw-headphone-device? pw))]]))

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
