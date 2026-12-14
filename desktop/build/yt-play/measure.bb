#!/usr/bin/env snabb
;; Power of YouTube-style VP9 playback (T489): yt-play's mpv (AVD decode, the
;; overlay plane) against Chrome (AVD decode, composed by the GPU), split and
;; fullscreen, on your display, as only your display has the DCP planes. Run
;; it on battery from a terminal in your session, with nothing else playing:
;;
;;   snabb desktop/build/yt-play/measure.bb [--seconds 30] [--only mpv|chrome] [STREAM..]
;;
;; STREAMs are ~/.cache/avd-bench names, vp9-1080p60 and vp9-1440p60 by
;; default. Each run plays the clip looped; Chrome's is a throwaway profile
;; (its own --user-data-dir) whose processes alone are stopped, never yours.
;; It prints a table (system watts above idle, dropped frames, segel's overlay
;; plane frames per second) and writes it to ~/.local/state/yt-play/.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.java.io :as io]
         '[clojure.pprint :refer [pprint]]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(load-file (str root "/desktop/bin/yt-play"))
(alias 'y 'yt-play)

(def opts (loop [[a b :as args] *command-line-args* m {:seconds 30 :names []}]
            (cond (empty? args) m
                  (= a "--seconds") (recur (drop 2 args) (assoc m :seconds (parse-long b)))
                  (= a "--only") (recur (drop 2 args) (assoc m :only (keyword b)))
                  :else (recur (rest args) (update m :names conj a)))))
(def bench (str (fs/home) "/.cache/avd-bench"))
(def streams (for [n (or (seq (:names opts)) ["vp9-1080p60" "vp9-1440p60"])]
               (or (first (fs/glob bench (str n ".{webm,mp4,mkv}"))) (throw (ex-info (str "no stream " n " in " bench) {})))))
(def pid-self (.pid (java.lang.ProcessHandle/current)))
(def profile (str (fs/home) "/.var/app/com.google.Chrome/yt-measure-" pid-self))

(def power-file
  (some (fn [h] (let [l (str h "/power1_label")]
                  (when (and (fs/exists? l) (= "Total System Power" (str/trim (slurp l)))) (str h "/power1_input"))))
        (map str (fs/glob "/sys/class/hwmon" "hwmon*"))))
(defn watts [] (when power-file (/ (parse-long (str/trim (slurp power-file))) 1e6)))
(defn on-battery? []
  (some #(= "Discharging" (str/trim (slurp (str % "/status"))))
        (filter #(fs/exists? (str % "/status")) (map str (fs/glob "/sys/class/power_supply" "*")))))

(defn wait-for [ms f]
  (loop [t 0] (or (try (f) (catch Exception _ nil)) (when (< t ms) (Thread/sleep 250) (recur (+ t 250))))))

(defn sample
  "Mean watts over SECONDS, with segel's plane frames and READ's dropped frames over them."
  [seconds dropped]
  (let [p0 (:video-plane (y/plane-counters)) d0 (dropped) t0 (System/nanoTime)
        ws (doall (for [_ (range (* 4 seconds))] (do (Thread/sleep 250) (watts))))
        secs (/ (- (System/nanoTime) t0) 1e9)
        ws (remove nil? ws)]
    {:watts (when (seq ws) (/ (reduce + ws) (count ws)))
     :plane-fps (when-let [p1 (:video-plane (y/plane-counters))] (when p0 (/ (- p1 p0) secs)))
     :dropped (when-let [d1 (dropped)] (when d0 (- d1 d0)))}))

;; ---- mpv

(defn mpv-run [file mode]
  (y/open! (str file) {:fullscreen (= mode :fullscreen)})
  (try
    (wait-for 10000 #(= "vaapi" (y/prop "hwdec-current")))
    (y/ipc! ["set_property" "loop-file" "inf"])
    (Thread/sleep 3000)
    (merge {:hwdec (y/prop "hwdec-current")} (sample (:seconds opts) #(y/prop "frame-drop-count")))
    (finally (y/ipc! ["quit"]) (wait-for 5000 #(not (y/running?))))))

;; ---- Chrome, a throwaway profile

(defn own-procs []
  (let [all (for [f (.listFiles (io/file "/proc")) :when (re-matches #"\d+" (.getName f))
                  :let [pid (parse-long (.getName f))
                        cmd (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))
                        stat (try (slurp (str "/proc/" pid "/stat")) (catch Exception _ ""))]]
              {:pid pid :cmd cmd :ppid (some-> (re-find #"\) \S+ (\d+)" stat) second parse-long)})
        roots (set (map :pid (filter #(str/includes? (:cmd %) profile) all)))]
    (loop [seen roots]
      (let [nxt (into seen (map :pid (filter #(contains? seen (:ppid %)) all)))]
        (if (= nxt seen) seen (recur nxt))))))

(defn stop-chrome! []
  (doseq [pid (own-procs)] (p/sh "kill" "-TERM" (str pid)))
  (wait-for 10000 #(empty? (own-procs)))
  (doseq [pid (own-procs)] (p/sh "kill" "-KILL" (str pid))))

(defn chrome-run [file mode]
  (let [copy (str profile "/" (fs/file-name file))
        html (str copy ".html")
        state (str profile "/dropped")]
    (fs/copy file copy {:replace-existing true})
    (spit html (str "<!doctype html><body style='margin:0;background:#000'><video id=v autoplay muted loop "
                    "style='width:100vw;height:100vh' src='file://" copy "'></video><script>setInterval(() => {"
                    "document.title = 'D ' + v.getVideoPlaybackQuality().droppedVideoFrames; }, 500)</script></body>"))
    (p/process [(str root "/desktop/bin/chrome-unified") (str "file://" html)]
               {:extra-env {"CHROME_UNIFIED_ARGS" (str "--user-data-dir=" profile " --no-first-run --no-default-browser-check"
                                                        " --disable-sync --autoplay-policy=no-user-gesture-required --allow-file-access-from-files"
                                                        (when (= mode :fullscreen) " --start-fullscreen"))
                            "XDG_STATE_HOME" (str profile "/state")}
                :out :discard :err :discard})
    (try
      (Thread/sleep 8000)
      (sample (:seconds opts) (constantly nil))
      (finally (stop-chrome!)))))

(when-not (on-battery?) (println "Not on battery: the watts include charging. Unplug for real numbers."))
(when-not (y/segel?) (println "No SEGEL_SOCKET: run this from a terminal in your session for the plane counter."))
(fs/create-dirs profile)
(try
  (let [idle (do (Thread/sleep 2000) (:watts (sample 10 (constantly nil))))
        rows (vec (for [f streams
                        player (remove #(and (:only opts) (not= % (:only opts))) [:mpv :chrome])
                        mode [:split :fullscreen]]
                    (let [r (merge {:stream (fs/strip-ext (fs/file-name f)) :player player :mode mode}
                                   ((if (= player :mpv) mpv-run chrome-run) f mode))]
                      (prn r)
                      r)))
        out (str (fs/home) "/.local/state/yt-play/measure-" (quot (System/currentTimeMillis) 1000) ".edn")]
    (println (format "%nidle %.2f W, %s s each%n%-12s %-7s %-10s %8s %8s %10s" (or idle 0.0) (:seconds opts)
                     "stream" "player" "mode" "W+idle" "dropped" "plane fps"))
    (doseq [{:keys [stream player mode watts dropped plane-fps]} rows]
      (println (format "%-12s %-7s %-10s %8s %8s %10s" stream (name player) (name mode)
                       (if (and watts idle) (format "%.2f" (- watts idle)) "-") (or dropped "-")
                       (if plane-fps (format "%.1f" (double plane-fps)) "-"))))
    (fs/create-dirs (fs/parent out))
    (spit out (with-out-str (pprint {:idle idle :seconds (:seconds opts) :on-battery (boolean (on-battery?)) :rows rows})))
    (println "written to" out))
  (finally
    (stop-chrome!)
    (fs/delete-tree profile)))
