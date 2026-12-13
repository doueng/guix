;; AVD decode bench (T478): reproducible streams, decoded through VA-API on the
;; M1's Apple Video Decoder, checked bit-exact against software decoding, with
;; CPU, system power and kernel errors per stream.  Run it before and after a
;; driver change (stock apple_avd, then the patched one) and compare.
;;
;;   snabb desktop/build/avd/bench.bb streams            make the streams (once, cached)
;;   snabb desktop/build/avd/bench.bb run LABEL [NAME..]  decode them (a NAME twice runs it twice), write results-LABEL.edn
;;   snabb desktop/build/avd/bench.bb stress ROUNDS NAME..  decode NAME.. at once on the AVD, ROUNDS times
;;   snabb desktop/build/avd/bench.bb compare A B         print two runs side by side
;;   snabb desktop/build/avd/bench.bb --unit              the parsing and verdict logic only
;;
;; Streams and results live in ~/.cache/avd-bench.  ffmpeg comes from
;; `guix shell ffmpeg`; VA-API uses the Home profile's driver (LIBVA_DRIVERS_PATH),
;; or another one when LIBVA_DRIVERS_PATH says so.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.pprint :refer [pprint]]
         '[clojure.string :as str])

(def dir (str (fs/home) "/.cache/avd-bench"))

;; Each stream: what it exercises, and the ffmpeg arguments that make it from
;; testsrc2 (deterministic).  Parts are encoded alone and joined without
;; re-encoding, so the resolution changes at a keyframe mid-stream, as when a
;; player switches bitrate.
(def streams
  [{:name "h264-1080p" :why "H.264 High 1080p30, the common case"
    :make [["-f" "lavfi" "-i" "testsrc2=size=1920x1080:rate=30:duration=20" "-c:v" "libx264" "-profile:v" "high" "-preset" "fast" "-b:v" "6M" "-pix_fmt" "yuv420p"]] :ext "mp4"}
   {:name "h264-4k" :why "H.264 High 2160p30, above the VA-API driver's 2560 cap"
    :make [["-f" "lavfi" "-i" "testsrc2=size=3840x2160:rate=30:duration=10" "-c:v" "libx264" "-profile:v" "high" "-level" "5.1" "-preset" "fast" "-b:v" "25M" "-pix_fmt" "yuv420p"]] :ext "mp4"}
   {:name "h264-slices" :why "H.264 720p30 with 8 slices a frame: 9600 slices, past the old 4096 cutoff"
    :make [["-f" "lavfi" "-i" "testsrc2=size=1280x720:rate=30:duration=40" "-c:v" "libx264" "-preset" "fast" "-x264-params" "slices=8" "-b:v" "3M" "-pix_fmt" "yuv420p"]] :ext "mp4"}
   {:name "hevc-1080p" :why "HEVC Main 1080p30"
    :make [["-f" "lavfi" "-i" "testsrc2=size=1920x1080:rate=30:duration=20" "-c:v" "libx265" "-preset" "fast" "-b:v" "4M" "-pix_fmt" "yuv420p" "-tag:v" "hvc1"]] :ext "mp4"}
   {:name "vp9-1080p" :why "VP9 profile 0 1080p30, what YouTube serves without AV1"
    :make [["-f" "lavfi" "-i" "testsrc2=size=1920x1080:rate=30:duration=20" "-c:v" "libvpx-vp9" "-b:v" "4M" "-deadline" "realtime" "-cpu-used" "8" "-row-mt" "1" "-pix_fmt" "yuv420p"]] :ext "webm"}
   {:name "vp9-4k" :why "VP9 profile 0 2160p30"
    :make [["-f" "lavfi" "-i" "testsrc2=size=3840x2160:rate=30:duration=10" "-c:v" "libvpx-vp9" "-b:v" "15M" "-deadline" "realtime" "-cpu-used" "8" "-row-mt" "1" "-pix_fmt" "yuv420p"]] :ext "webm"}
   {:name "vp9-abr" :why "VP9 switching 1080p, 720p, 480p, 1440p, 1080p at keyframes, as adaptive bitrate does"
    :make (for [[w h] [[1920 1080] [1280 720] [854 480] [2560 1440] [1920 1080]]]
            ["-f" "lavfi" "-i" (str "testsrc2=size=" w "x" h ":rate=30:duration=4") "-c:v" "libvpx-vp9" "-b:v" "3M" "-deadline" "realtime" "-cpu-used" "8" "-pix_fmt" "yuv420p"])
    :ext "webm"}
   {:name "av1-1080p" :why "AV1 1080p30: no AVD support, software (dav1d) only, for comparison"
    :make [["-f" "lavfi" "-i" "testsrc2=size=1920x1080:rate=30:duration=20" "-c:v" "libsvtav1" "-preset" "10" "-b:v" "3M" "-pix_fmt" "yuv420p"]] :ext "mkv" :software-only true}])

(defn path [s] (str dir "/" (:name s) "." (:ext s)))

(def ffmpeg-bin
  (delay (str/trim (:out (p/sh "guix" "shell" "ffmpeg" "--" "sh" "-c" "command -v ffmpeg")))))

(defn ffmpeg [& args]
  (apply p/sh @ffmpeg-bin "-hide_banner" "-nostdin" "-y" args))

(defn make-stream [s]
  (if (fs/exists? (path s))
    (println "have" (path s))
    (let [parts (map-indexed (fn [i args] [(str dir "/" (:name s) "-part" i "." (:ext s)) args]) (:make s))]
      (doseq [[out args] parts]
        (let [r (apply ffmpeg (concat args ["-an" out]))]
          (when-not (zero? (:exit r)) (throw (ex-info (str "ffmpeg failed for " out) {:err (:err r)})))))
      (if (= 1 (count parts))
        (fs/move (ffirst parts) (path s))
        (let [lst (str dir "/" (:name s) ".txt")]
          (spit lst (str/join (for [[out] parts] (str "file '" out "'\n"))))
          (let [r (ffmpeg "-f" "concat" "-safe" "0" "-i" lst "-c" "copy" (path s))]
            (when-not (zero? (:exit r)) (throw (ex-info "concat failed" {:err (:err r)}))))
          (doseq [[out] parts] (fs/delete out))
          (fs/delete lst)))
      (println "made" (path s)))))

;; --- measurement ---------------------------------------------------------

(def power-file
  (delay (some (fn [h] (let [l (str h "/power1_label")]
                         (when (and (fs/exists? l) (= "Total System Power" (str/trim (slurp l))))
                           (str h "/power1_input"))))
               (map str (fs/glob "/sys/class/hwmon" "hwmon*")))))

(defn watts [] (when-let [f @power-file] (/ (parse-long (str/trim (slurp f))) 1e6)))

(defn sample-power
  "Start sampling system power every 250 ms; returns a fn that stops and gives the mean."
  []
  (let [acc (atom []) run (atom true)
        t (future (while @run (when-let [w (watts)] (swap! acc conj w)) (Thread/sleep 250)))]
    (fn [] (reset! run false) @t (let [xs @acc] (when (seq xs) (/ (reduce + xs) (count xs)))))))

(def kernel-bad #"(?i)avd|dart|oops|bug:|warning:|call trace|watchdog|timed out")

(defn dmesg-lines [] (str/split-lines (:out (p/sh "dmesg"))))

(defn new-kernel-lines
  "Kernel lines after the first BEFORE lines that look like decoder trouble."
  [before after]
  (->> (drop (count before) after) (filter #(re-find kernel-bad %)) vec))

(defn child-cpu-seconds
  "cutime + cstime of /proc/PID/stat text, in seconds (fields 16 and 17, after the comm)."
  [stat hz]
  (let [fields (str/split (str/trim (subs stat (inc (str/last-index-of stat ")")))) #" ")]
    (/ (+ (parse-long (nth fields 13)) (parse-long (nth fields 14))) (double hz))))

(defn timed
  "Run ffmpeg ARGS under a shell that prints its own stat after waiting, so the
  children's CPU time is exact.  Returns {:exit :err :cpu-s :wall-s}."
  [args]
  (let [t0 (System/nanoTime)
        r (apply p/sh "sh" "-c" "\"$@\" 2>/tmp/avd-bench-err.$$; s=$?; cat /proc/$$/stat; cat /tmp/avd-bench-err.$$ >&2; rm -f /tmp/avd-bench-err.$$; exit $s"
                 "sh" @ffmpeg-bin "-hide_banner" "-nostdin" args)
        wall (/ (- (System/nanoTime) t0) 1e9)]
    {:exit (:exit r) :err (:err r) :wall-s wall
     :cpu-s (child-cpu-seconds (last (str/split-lines (:out r))) 100)}))

(def hw-in ["-hwaccel" "vaapi" "-hwaccel_device" "/dev/dri/renderD128" "-hwaccel_output_format" "vaapi"])
(def hw-vf ["-vf" "hwdownload,format=nv12,format=yuv420p"])
(def sw-vf ["-vf" "format=yuv420p"])

(defn md5s [text] (->> (str/split-lines text) (remove #(str/starts-with? % "#")) (mapv #(last (str/split % #",\s*")))))

(defn frame-md5 [hw? file]
  (let [out (str dir "/." (fs/file-name file) (if hw? ".hw" ".sw") ".md5")
        r (apply ffmpeg (concat (when hw? hw-in) ["-i" file] (if hw? hw-vf sw-vf) ["-an" "-f" "framemd5" out]))]
    {:exit (:exit r) :err (:err r) :md5 (when (fs/exists? out) (md5s (slurp out)))}))

(defn verdict
  "Compare hardware frame hashes with software ones."
  [sw hw]
  (let [n (count sw) m (count hw)
        bad (count (filter false? (map = sw hw)))]
    {:frames n :hw-frames m :mismatched bad :missing (max 0 (- n m))
     :exact (and (pos? n) (= n m) (zero? bad))}))

(defn bench-stream [s]
  (let [file (path s) hw? (not (:software-only s))
        _ (println "--" (:name s) "-" (:why s))
        before (dmesg-lines)
        sw (frame-md5 false file)
        hw (when hw? (frame-md5 true file))
        idle (do (Thread/sleep 2000) (let [stop (sample-power)] (Thread/sleep 6000) (stop)))
        play (fn [hw?]
               (let [stop (sample-power)
                     ;; Frames stay in VA surfaces, as in Chrome's zero-copy path: no readback.
                     r (timed (concat (when hw? hw-in) ["-re" "-i" file "-an" "-f" "null" "-"]))
                     w (stop)]
                 (merge (select-keys r [:exit :cpu-s :wall-s])
                        {:cores (/ (:cpu-s r) (:wall-s r)) :watts w
                         :watts-over-idle (when (and w idle) (- w idle))
                         :errors (->> (str/split-lines (:err r)) (filter #(re-find #"(?i)error|fail" %)) (take 5) vec)})))
        result {:name (:name s) :why (:why s)
                :software (play false)
                :hardware (when hw? (play true))
                :correctness (when hw? (assoc (verdict (:md5 sw) (:md5 hw))
                                              :errors (->> (str/split-lines (str (:err hw))) (filter #(re-find #"(?i)error|fail" %)) (take 5) vec)))
                :idle-watts idle
                :kernel (new-kernel-lines before (dmesg-lines))}]
    (pprint (dissoc result :why))
    result))

(defn stress
  "Decode every stream in NAMES at the same time on the AVD, ROUNDS times, each
  checked bit-exact against software.  Concurrent contexts are what the
  job-state race and allocation failures need."
  [rounds names by-name]
  (let [sw (into {} (for [n (distinct names)] [n (:md5 (frame-md5 false (path (by-name n))))]))
        before (dmesg-lines)
        runs (doall
              (for [round (range rounds)]
                (let [fs (mapv (fn [i n] (future (let [f (path (by-name n))
                                                       out (str dir "/.stress" i ".md5")
                                                       r (apply ffmpeg (concat hw-in ["-i" f] hw-vf ["-an" "-f" "framemd5" out]))]
                                                   (assoc (verdict (sw n) (when (fs/exists? out) (md5s (slurp out))))
                                                          :name n :exit (:exit r)))))
                               (range) names)
                      rs (mapv deref fs)]
                  (println "round" round (str/join " " (map #(str (:name %) "=" (if (:exact %) "ok" (str "BAD(" (:mismatched %) " wrong, " (:missing %) " missing)"))) rs)))
                  rs)))
        kernel (new-kernel-lines before (dmesg-lines))
        all (flatten runs)
        bad (remove :exact all)]
    (println (str "stress: " (- (count all) (count bad)) "/" (count all) " decodes bit-exact, " (count kernel) " kernel lines"))
    (doseq [l kernel] (println "  " l))
    {:decodes (count all) :exact (- (count all) (count bad)) :kernel kernel :bad (vec bad)}))

(defn fmt [x] (cond (nil? x) "-" (float? x) (format "%.2f" x) :else (str x)))

(defn table [label results]
  (println (str "\n" label))
  (println (format "%-12s %-6s %6s %6s %6s %6s  %s" "stream" "exact" "hwCPU" "swCPU" "hwW+" "swW+" "kernel"))
  (doseq [r results]
    (println (format "%-12s %-6s %6s %6s %6s %6s  %s" (:name r)
                     (if-let [c (:correctness r)] (if (:exact c) "yes" (str (:mismatched c) "/" (:frames c))) "sw")
                     (fmt (get-in r [:hardware :cores])) (fmt (get-in r [:software :cores]))
                     (fmt (get-in r [:hardware :watts-over-idle])) (fmt (get-in r [:software :watts-over-idle]))
                     (count (:kernel r))))))

(defn unit []
  (let [ok (atom true) t (fn [n v] (println (if v "PASS" "FAIL") n) (when-not v (reset! ok false)))]
    (t "child-cpu-seconds reads cutime+cstime after the comm"
       (= 1.5 (child-cpu-seconds "123 (sh x) S 1 2 3 4 5 6 7 8 9 10 11 12 100 50 20 0" 100)))
    (t "verdict: equal hashes are exact" (:exact (verdict ["a" "b"] ["a" "b"])))
    (t "verdict: a differing frame is counted" (= 1 (:mismatched (verdict ["a" "b"] ["a" "c"]))))
    (t "verdict: a short hardware decode is not exact" (let [v (verdict ["a" "b"] ["a"])] (and (not (:exact v)) (= 1 (:missing v)))))
    (t "md5s takes the last column and skips comments" (= ["ff" "ee"] (md5s "#tb 0: 1/30\n0, 0, 0, 1, 3110400, ff\n0, 1, 1, 1, 3110400, ee\n")))
    (t "new-kernel-lines keeps only new decoder lines"
       (= ["[2] avd 269080000.avd: Frame processing timed out!"]
          (new-kernel-lines ["[1] avd old"] ["[1] avd old" "[2] avd 269080000.avd: Frame processing timed out!" "[3] usb 1-1: new device"])))
    (System/exit (if @ok 0 1))))

(let [[cmd & args] *command-line-args*]
  (fs/create-dirs dir)
  (case cmd
    "--unit" (unit)
    "streams" (doseq [s streams] (make-stream s))
    "run" (let [[label & only] args
                by-name (into {} (map (juxt :name identity)) streams)
                rs (mapv bench-stream (if (seq only) (map #(or (by-name %) (throw (ex-info (str "no stream " %) {}))) only) streams))
                out (str dir "/results-" label ".edn")]
            (spit out (with-out-str (pprint {:label label :at (str (java.time.Instant/now))
                                             :kernel (str/trim (:out (p/sh "uname" "-r")))
                                             ;; What is loaded, not what modprobe would load: an out-of-tree
                                             ;; module (linux-asahi-avd) taints with O.
                                             :module (if (str/includes? (str (try (slurp "/sys/module/apple_avd/taint") (catch Exception _ ""))) "O")
                                                       "out-of-tree (patched)" "in-tree (stock)")
                                             :results rs})))
            (table label rs)
            (println "wrote" out))
    "stress" (let [[rounds & names] args
                   by-name (into {} (map (juxt :name identity)) streams)
                   r (stress (parse-long rounds) names by-name)]
               (System/exit (if (and (empty? (:bad r)) (empty? (:kernel r))) 0 1)))
    "compare" (doseq [l args] (let [r (edn/read-string (slurp (str dir "/results-" l ".edn")))] (table (str l " (" (:module r) ")") (:results r))))
    (do (println "usage: bench.bb streams | run LABEL [NAME..] | compare A B | --unit") (System/exit 2))))
