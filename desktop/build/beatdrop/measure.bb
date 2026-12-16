;; Measure a speaker stack at a safe, low level with the built-in microphone
;; (T492): a 1 kHz marker and 4 s of pink noise, played to SINK at desktop
;; volume VOL while SOURCE records.  Prints the response in 1/6-octave bands
;; (recorded band level minus the signal's own, in dB, so the pink tilt
;; cancels) and the overall level, and writes them as EDN beside the
;; recording.  Band levels need only rough timing, which the marker gives.
;;
;;   snabb desktop/build/beatdrop/measure.bb OUT-DIR SINK SOURCE [opts]
;;     --level-db  signal peak in dBFS, at most -12 (default -24)
;;     --volume    sink volume while playing, at most 0.5 (default 0.3)
;;     --watch SERVICE  stop playback at once if the system service's log
;;                 (sudo herd status) gains a WARN, ERROR, fault, clip, xrun
;;                 or thermal line, or beatdropd's coil model passes 100 C
;;                 With beatdropd, preflight.bb must pass first.
;;     --emergency-stop  then also stop SERVICE (beatdropd: the kernel
;;                 mutes the amplifiers without it)
;;     --short     only half a second of 440 Hz: the first sound
;;
;; The sink's own volume is restored afterwards.  `analyse` re-reads a
;; recording: measure.bb analyse OUT-DIR.
(ns beatdrop.measure
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

;; *file* is bound only while loading.
(def here (fs/parent (fs/absolutize *file*)))

(def rate 48000)
(def marker-s 0.05)
(def gap-s 0.3)
(def pink-s 4.0)
(def lead-s 0.3)

(defn- fade [i n]
  (let [k (int (* 0.02 rate))]
    (cond (< i k) (* 0.5 (- 1 (Math/cos (/ (* Math/PI i) k))))
          (> i (- n k)) (* 0.5 (- 1 (Math/cos (/ (* Math/PI (- n i)) k))))
          :else 1.0)))

(defn- pink-gen
  "Paul Kellet's pink filter over a fixed-seed LCG, so every run is the same."
  []
  (let [s (atom 1) b (double-array 7)]
    (fn []
      (swap! s #(bit-and (+ (* % 1664525) 1013904223) 0xffffffff))
      (let [w (- (/ (double @s) 2147483648.0) 1.0)]
        (aset b 0 (+ (* 0.99886 (aget b 0)) (* w 0.0555179)))
        (aset b 1 (+ (* 0.99332 (aget b 1)) (* w 0.0750759)))
        (aset b 2 (+ (* 0.96900 (aget b 2)) (* w 0.1538520)))
        (aset b 3 (+ (* 0.86650 (aget b 3)) (* w 0.3104856)))
        (aset b 4 (+ (* 0.55000 (aget b 4)) (* w 0.5329522)))
        (aset b 5 (- (* -0.7616 (aget b 5)) (* w 0.0168980)))
        (let [out (+ (aget b 0) (aget b 1) (aget b 2) (aget b 3) (aget b 4) (aget b 5) (aget b 6) (* w 0.5362))]
          (aset b 6 (* w 0.115926))
          (* 0.11 out))))))

(defn signal
  "The test signal as a mono double array with peak `amp`: marker, gap,
  pink noise (its RMS a quarter of `amp`)."
  [amp]
  (let [n #(int (* % rate))
        marker (n marker-s) gap (n gap-s) pink (n pink-s)
        out (double-array (+ marker gap pink))
        pg (pink-gen)
        praw (double-array (repeatedly pink pg))
        prms (Math/sqrt (/ (areduce praw i a 0.0 (+ a (* (aget praw i) (aget praw i)))) pink))]
    (dotimes [i marker]
      (aset out i (* amp (fade i marker) (Math/sin (/ (* 2 Math/PI 1000.0 i) rate)))))
    (dotimes [i pink]
      (aset out (+ marker gap i)
            (max (- amp) (min amp (* (fade i pink) (/ (* 0.25 amp) prms) (aget praw i))))))
    out))

(defn short-signal
  "The first sound: half a second of 440 Hz with gentle fades, peak `amp`."
  [amp]
  (let [n (int (* 0.5 rate)) out (double-array n)]
    (dotimes [i n] (aset out i (* amp (fade i n) (Math/sin (/ (* 2 Math/PI 440.0 i) rate)))))
    out))

(def signal-at (memoize (fn [level-db] (signal (Math/pow 10 (/ level-db 20))))))

(defn write-wav!
  "Stereo 32-bit float WAV of the mono signal `xs`."
  [path ^doubles xs]
  (let [n (alength xs) data (* n 8)
        bb (doto (java.nio.ByteBuffer/allocate (+ 44 data)) (.order java.nio.ByteOrder/LITTLE_ENDIAN))
        tag #(.put bb (.getBytes ^String % "US-ASCII"))]
    (tag "RIFF") (.putInt bb (+ 36 data)) (tag "WAVE")
    (tag "fmt ") (.putInt bb 16) (.putShort bb (short 3)) (.putShort bb (short 2))
    (.putInt bb rate) (.putInt bb (* rate 8)) (.putShort bb (short 8)) (.putShort bb (short 32))
    (tag "data") (.putInt bb data)
    (dotimes [i n] (.putFloat bb (float (aget xs i))) (.putFloat bb (float (aget xs i))))
    (fs/write-bytes path (.array bb))))

(defn read-wav
  "First channel of a float or 16-bit WAV as doubles."
  [path]
  (let [bs (fs/read-all-bytes path)
        bb (doto (java.nio.ByteBuffer/wrap bs) (.order java.nio.ByteOrder/LITTLE_ENDIAN))]
    (loop [off 12 fmt nil]
      (let [id (String. bs off 4 "US-ASCII") len (.getInt bb (+ off 4)) body (+ off 8)]
        (cond
          (= id "fmt ") (recur (+ body len (mod len 2))
                               {:float (= 3 (.getShort bb body)) :ch (.getShort bb (+ body 2))
                                :bits (.getShort bb (+ body 14))})
          (= id "data")
          (let [{:keys [float ch bits]} fmt
                step (* ch (quot bits 8))
                len (if (or (neg? len) (> (+ body len) (alength bs))) (- (alength bs) body) len)
                n (quot len step)
                out (double-array n)]
            (dotimes [i n]
              (let [o (+ body (* i step))]
                (aset out i (if float (.getFloat bb o) (/ (.getShort bb o) 32768.0)))))
            out)
          :else (recur (+ body len (mod len 2)) fmt))))))

(defn- rms [^doubles xs from to]
  (let [from (max 0 from) to (min (alength xs) to) n (max 1 (- to from))]
    (Math/sqrt (/ (loop [i from a 0.0] (if (< i to) (recur (inc i) (+ a (* (aget xs i) (aget xs i)))) a)) n))))

(defn- db [x] (* 20 (Math/log10 (max x 1e-9))))

(defn- tone-rms
  "RMS of the 1 kHz component in xs[from,to), by quadrature."
  [^doubles xs from to]
  (let [w (/ (* 2 Math/PI 1000.0) rate)]
    (loop [i from c 0.0 s 0.0]
      (if (< i to)
        (recur (inc i) (+ c (* (aget xs i) (Math/cos (* w i)))) (+ s (* (aget xs i) (Math/sin (* w i)))))
        (/ (Math/sqrt (+ (* c c) (* s s))) (- to from) (/ 1 (Math/sqrt 2)))))))

;; The built-in mic's filter chain starts with a burst; playback begins
;; lead-s in, so the first 0.2 s of a recording are never signal.
(def settle (int (* 0.2 rate)))

(defn find-marker
  "Sample where the 1 kHz marker starts: the first 5 ms block whose 1 kHz
  level is within 10 dB of the loudest one in the first second of signal.
  Starts at `settle`, past the beamformed mic's start-up burst."
  [^doubles xs]
  (let [blk (int (* 0.005 rate))
        span (min (alength xs) (int (* (+ lead-s 1.5) rate)))
        levels (vec (for [s (range settle (- span blk) blk)] [s (tone-rms xs s (+ s blk))]))
        top (apply max (map second levels))]
    (some (fn [[s l]] (when (> l (* top 0.316)) s)) levels)))

(defn bands []
  (->> (iterate #(* % (Math/pow 2 (/ 1 6.0))) 62.5)
       (take-while #(<= % 12500.0))
       (mapv #(/ (Math/round (* 10 %)) 10.0))))

(defn band-rms
  "RMS of xs[from,to) through a 1/6-octave band-pass (RBJ, 0 dB peak) at f,
  run from `from` minus 50 ms so the filter has settled."
  [^doubles xs f from to]
  (let [q 8.65
        w (/ (* 2 Math/PI f) rate) al (/ (Math/sin w) (* 2 q)) a0 (+ 1 al)
        b0 (/ al a0) b2 (- b0) a1 (/ (* -2 (Math/cos w)) a0) a2 (/ (- 1 al) a0)
        start (max 0 (- from (int (* 0.05 rate)))) to (min to (alength xs))]
    (loop [i start x1 0.0 x2 0.0 y1 0.0 y2 0.0 acc 0.0]
      (if (< i to)
        (let [x (aget xs i)
              y (- (+ (* b0 x) (* b2 x2)) (* a1 y1) (* a2 y2))]
          (recur (inc i) x x1 y y1 (if (>= i from) (+ acc (* y y)) acc)))
        (Math/sqrt (/ acc (max 1 (- to from))))))))

(defn analyse
  "The recording's response per 1/6-octave band (recorded minus played
  band level, dB) and overall pink level (dB re mic full scale)."
  ([rec] (analyse rec -18.0))
  ([^doubles rec level-db]
   (let [m (find-marker rec)
         src (signal-at level-db)
         s-p0 (int (* (+ marker-s gap-s) rate))
         p0 (+ m s-p0)
         margin (int (* 0.25 rate))
         [from to] [(+ p0 margin) (+ p0 (int (* pink-s rate)) (- margin))]
         noise (rms rec settle (max (inc settle) (- m (int (* 0.05 rate)))))]
     {:marker-at-s (/ m (double rate))
      :noise-db (db noise)
      :mic-peak (loop [i settle a 0.0] (if (< i (alength rec)) (recur (inc i) (max a (Math/abs (aget rec i)))) a))
      :response (vec (for [f (bands)]
                       [f (- (db (band-rms rec f from to))
                             (db (band-rms src f (+ s-p0 margin) (+ s-p0 (int (* pink-s rate)) (- margin)))))]))
      :noise-bands (vec (for [f (bands)]
                          [f (db (band-rms rec f (+ settle (int (* 0.05 rate))) (max (+ settle (int (* 0.06 rate))) (- m (int (* 0.02 rate))))))]))
      :pink-db (db (rms rec from to))})))

(def alarm #"(?i)\b(warn|error|fault|clip(ping|ped)?|xrun)|thermal alarm|over.?temp|fail-closed")

(defn alarm-lines
  "Alarm lines in `text` after stripping ANSI escapes (beatdropd colours
  ERROR with no leading space, so \\berror would otherwise miss it)."
  [text]
  (let [plain (str/replace text #"\x1b\[[0-9;]*m" "")]
    (set (filter #(re-find alarm %) (str/split-lines plain)))))

(defn- herd-alarms
  "Alarm lines in the recent log of a system service (sudo herd status)."
  [service]
  (let [{:keys [exit out]} (p/sh "sudo" "-n" "herd" "status" service "-n" "60")]
    (when (zero? exit)
      (alarm-lines out))))

;; Stop when beatdropd's coil model nears the onset of thermal limiting:
;; a short test signal never should.
(def coil-alarm-c 100.0)

(defn- hot-coils []
  (let [f "/var/lib/beatdropd/thermal_state.json"]
    (when (fs/readable? f)
      (seq (for [[d {:strs [dt_coil_c dt_magnet_c closed_loop_bias_c]}] (get (json/parse-string (slurp f)) "drivers")
                 :let [t (+ 50.0 dt_magnet_c dt_coil_c (or closed_loop_bias_c 0.0))]
                 :when (>= t coil-alarm-c)]
             (format "coil %s at %.1f C" d t))))))

(defn watcher
  "A function returning alarms raised since it was made: new lines in
  the watched service's log, or a hot coil."
  [service]
  (let [before (if service
                 (or (herd-alarms service)
                     (throw (ex-info (str "cannot read the " service " log; playing nothing") {})))
                 #{})]
    (fn []
      (when service
        (let [now (herd-alarms service)]
          (seq (concat (if now
                         (remove before now)
                         [(str "lost the " service " log")])
                       (hot-coils))))))))

(defn node-id
  "PipeWire id of the node called `node-name` (wpctl takes only ids)."
  [node-name]
  (some (fn [o] (when (= node-name (get-in o ["info" "props" "node.name"])) (str (o "id"))))
        (json/parse-string (:out (p/sh "pw-dump")))))

(defn- volume [id]
  (some->> (p/sh "wpctl" "get-volume" id) :out (re-find #"[0-9.]+") parse-double))

(defn- set-volume! [id v]
  (let [{:keys [exit err]} (p/sh "wpctl" "set-volume" id (str v))]
    (assert (zero? exit) (str "wpctl set-volume: " err))
    (assert (< (abs (- v (volume id))) 0.005) "sink volume did not take")))

(defn measure! [out sink source {:keys [level-db volume-to watch emergency-stop short]}]
  (assert (<= level-db -12) "level above -12 dBFS")
  (assert (<= 0 volume-to 0.5) "volume above 0.5")
  ;; Into beatdrop, only through the safety gate.
  (when (= watch "beatdropd")
    (let [{:keys [exit out]} (p/sh "snabb" (str (fs/path here "preflight.bb")))]
      (when-not (zero? exit)
        (println out)
        (throw (ex-info "preflight.bb failed; playing nothing" {})))))
  (fs/create-dirs out)
  (let [sig (fs/path out "signal.wav") rec (fs/path out "recording.wav")
        xs ((if short short-signal signal) (Math/pow 10 (/ level-db 20)))
        play-s (+ lead-s (/ (alength xs) (double rate)))
        id (or (node-id sink) (throw (ex-info (str "no PipeWire node " sink) {})))
        before (volume id)
        alarms (watcher watch)]
    (write-wav! sig xs)
    (set-volume! id volume-to)
    (let [recp (p/process ["pw-record" "--target" source "--rate" (str rate) "--channels" "1"
                           "--format" "f32" (str rec)])
          play (atom nil)
          stopped
          (try
            (Thread/sleep (long (* 1000 lead-s)))
            (reset! play (p/process ["pw-play" "--target" sink (str sig)]))
            (let [t0 (System/currentTimeMillis)]
              (loop []
                (let [hits (alarms)]
                  (cond hits (do (when emergency-stop
                                   (p/destroy-tree @play)
                                   (p/sh "sudo" "-n" "herd" "stop" watch))
                                 hits)
                        (not (.isAlive ^Process (:proc @play))) nil
                        (> (- (System/currentTimeMillis) t0) (* 1000 (+ 2 play-s))) ["timeout"]
                        :else (do (Thread/sleep 50) (recur))))))
            (finally
              ;; Silence first, then the recorder and the person's volume.
              (some-> @play p/destroy-tree)
              (Thread/sleep 400)
              (p/destroy recp)
              (when before (set-volume! id before))))]
      @recp
      (if stopped
        (do (println "STOPPED:" (str/join " | " stopped)) {:stopped stopped})
        (let [r (read-wav rec)
              res (assoc (if short
                           {:mic-db (db (rms r settle (alength r)))}
                           (analyse r level-db))
                         :sink sink :source source :level-db level-db :volume volume-to)]
          (spit (str (fs/path out "result.edn")) (pr-str res))
          res)))))

(defn- opts [args]
  (loop [[k v & more] args o {:level-db -24.0 :volume-to 0.3}]
    ;; A flag takes no value: `v` goes back into the rest.
    (case k
      nil o
      "--level-db" (recur more (assoc o :level-db (parse-double v)))
      "--volume" (recur more (assoc o :volume-to (parse-double v)))
      "--watch" (recur more (assoc o :watch v))
      "--emergency-stop" (recur (cons v more) (assoc o :emergency-stop true))
      "--short" (recur (cons v more) (assoc o :short true))
      (throw (ex-info (str "unknown option " k) {})))))

(defn- show [{:keys [response] :as r}]
  (println (pr-str (dissoc r :response :noise-bands)))
  (doseq [[[f d] [_ n]] (map vector response (:noise-bands r))]
    (println (format "%8.1f Hz %7.1f dB   (noise band %6.1f dB)" f d n))))

(defn -main [& [cmd & args]]
  (case cmd
    "analyse" (let [out (first args)
                    level (or (some-> (fs/path out "result.edn") str slurp edn/read-string :level-db) -18.0)
                    r (analyse (read-wav (fs/path out "recording.wav")) level)]
                (spit (str (fs/path out "result.edn")) (pr-str r)) (show r))
    nil (do (println "usage: measure.bb OUT-DIR SINK SOURCE [--level-db -24] [--volume 0.3] [--watch SERVICE] [--emergency-stop]")
            (System/exit 2))
    (let [[sink source & more] args
          r (measure! cmd sink source (opts more))]
      (if (:stopped r) (System/exit 1) (show r)))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
