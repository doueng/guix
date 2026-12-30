#!/usr/bin/env snabb
;; Event-driven E2E verification of interactive yt-glas playback on isolated Wayland
;; (test-display), Apple M1 AVD hardware decode, and live PipeWire audio (muted):
;;   1. Separate DASH video+audio at 60 fps and 30 fps (0 overruns, 0 underruns, real PW A/V sync)
;;   2. Real Wayland wtype keyboard controls synchronized on YT_GLAS_EVENT stderr events
;;   3. Real wtype 'o' (Open new clip) and 's' (Search offline fixture + select + handoff)
(ns yt-glas-interactive-e2e
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(def repo-root
  (str (fs/canonicalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))

(defn parse-args [args]
  (loop [[a b & more :as xs] args
         o {:yt-glas nil :player nil :out-json nil}]
    (cond
      (empty? xs) o
      (= a "--yt-glas") (recur more (assoc o :yt-glas b))
      (= a "--player") (recur more (assoc o :player b))
      (= a "--out-json") (recur more (assoc o :out-json b))
      :else (throw (ex-info (str "unknown flag: " a) {})))))

(defn find-guix-ffmpeg []
  (or (some-> (fs/which "ffmpeg") str)
      (first
       (for [d (sort (fs/glob "/gnu/store" "*-ffmpeg-8.*"))
             :let [s (str d)
                   bin (str s "/bin/ffmpeg")]
             :when (and (not (str/ends-with? s "-builder"))
                        (not (str/ends-with? s ".drv"))
                        (fs/executable? bin))]
         bin))
      (throw (ex-info "ffmpeg-8.x not found" {}))))

(defn sh-ok! [& args]
  (let [r (apply p/sh args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "cmd failed: " (str/join " " args) "\n" (:err r)) r)))
    r))

(def failures (atom 0))
(def results (atom []))

(defn check! [label ok detail]
  (when-not ok (swap! failures inc))
  (swap! results conj {:name label :pass (boolean ok) :detail detail})
  (println (str (if ok "PASS " "FAIL ") label " -- " detail)))

(defn generate-dash-assets! [ffmpeg dir]
  (let [v60 (str dir "/dash_vp9_60.webm")
        v30 (str dir "/dash_vp9_30.webm")
        v4s (str dir "/dash_h264_4s.mp4")
        v2  (str dir "/clip2_h264_60.mp4")
        aud (str dir "/dash_audio.opus")
        aud3s (str dir "/dash_audio_3s.opus")]
    (sh-ok! ffmpeg "-y" "-loglevel" "error"
            "-f" "lavfi" "-i" "testsrc2=size=1920x1080:rate=60:duration=18"
            "-c:v" "libvpx-vp9" "-pix_fmt" "yuv420p" "-b:v" "3M"
            "-deadline" "realtime" "-cpu-used" "6" "-row-mt" "1" "-threads" "4" "-g" "60"
            "-an" v60)
    (sh-ok! ffmpeg "-y" "-loglevel" "error"
            "-f" "lavfi" "-i" "testsrc2=size=1920x1080:rate=30:duration=8"
            "-c:v" "libvpx-vp9" "-pix_fmt" "yuv420p" "-b:v" "2M"
            "-deadline" "realtime" "-cpu-used" "6" "-row-mt" "1" "-threads" "4" "-g" "30"
            "-an" v30)
    (sh-ok! ffmpeg "-y" "-loglevel" "error"
            "-f" "lavfi" "-i" "testsrc2=size=1280x720:rate=60:duration=4"
            "-c:v" "libx264" "-profile:v" "high" "-pix_fmt" "yuv420p" "-preset" "veryfast"
            "-an" "-movflags" "+faststart" v4s)
    (sh-ok! ffmpeg "-y" "-loglevel" "error"
            "-f" "lavfi" "-i" "testsrc2=size=1280x720:rate=60:duration=4"
            "-f" "lavfi" "-i" "sine=frequency=440:sample_rate=48000:duration=4"
            "-c:v" "libx264" "-profile:v" "high" "-pix_fmt" "yuv420p" "-preset" "veryfast"
            "-c:a" "aac" "-b:a" "128k" "-movflags" "+faststart" v2)
    (sh-ok! ffmpeg "-y" "-loglevel" "error"
            "-f" "lavfi" "-i" "sine=frequency=440:sample_rate=48000:duration=18"
            "-c:a" "libopus" "-b:a" "128k" aud)
    (sh-ok! ffmpeg "-y" "-loglevel" "error"
            "-f" "lavfi" "-i" "sine=frequency=440:sample_rate=48000:duration=3"
            "-c:a" "libopus" "-b:a" "128k" aud3s)
    {:v60 v60 :v30 v30 :v4s v4s :v2 v2 :aud aud :aud3s aud3s}))

(defn display-env [tag]
  (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))
                 (str/split-lines (:out (sh-ok! "test-display" "--name" tag "exec" "--" "env"))))))

(def ^:private wtype-cache (atom nil))

(defn find-wtype [denv]
  (or @wtype-cache
      (let [found (or (some #(let [f (fs/file % "wtype")] (when (fs/executable? f) (str f)))
                            (str/split (get denv "PATH" "") #":"))
                      ;; Match only top-level store entries so fs/glob never walks inside /gnu/store subtrees.
                      (first (for [d (reverse (sort (fs/glob "/gnu/store" "*-wtype-*")))
                                   :let [f (fs/file d "bin" "wtype")]
                                   :when (fs/executable? f)]
                               (str f)))
                      (throw (ex-info "wtype not found on PATH or in /gnu/store" {})))]
        (reset! wtype-cache found)
        found)))

(defn send-key! [denv & wtype-args]
  ;; Wait 200 ms after virtual-keyboard creation so the client binds wl_keyboard before keypress.
  (apply p/sh {:env denv} (find-wtype denv) "-s" "200" wtype-args))

(defn start-event-pump [proc]
  (let [q (LinkedBlockingQueue.)]
    (future
      (with-open [rdr (io/reader (:err proc))]
        (doseq [line (line-seq rdr)]
          (when (str/starts-with? line "YT_GLAS_EVENT ")
            (.offer q line))))
      (.offer q ::eof))
    q))

(defn wait-event! [^LinkedBlockingQueue q pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [rem (- deadline (System/currentTimeMillis))]
        (when (pos? rem)
          (let [ev (.poll q rem TimeUnit/MILLISECONDS)]
            (cond
              (or (nil? ev) (= ev ::eof)) nil
              (pred ev) ev
              :else (recur))))))))

(defn -main [& args]
  (let [{:keys [yt-glas player out-json]} (parse-args args)
        ffmpeg (find-guix-ffmpeg)
        work (str (fs/create-temp-dir {:prefix "yt-glas-e2e-"}))
        tag (str "ytglas-e2e-" (.pid (java.lang.ProcessHandle/current)))
        report (atom {})]
    (try
      (println "Generating separate DASH VP9 (60fps + 30fps) + Opus + H.264 clip2 assets...")
      (let [{:keys [v60 v30 v4s v2 aud aud3s]} (generate-dash-assets! ffmpeg work)]
        (sh-ok! "test-display" "--name" tag "--size" "1920x1080" "start")
        (let [denv (display-env tag)
              base-env (-> (into {} (System/getenv))
                           (dissoc "DISPLAY" "SEGEL_SOCKET" "SEGEL_LISTEN_SOCKET")
                           (merge denv)
                           (assoc "YT_GLAS_PLAYER" player
                                  "YT_GLAS_EVENTS" "1"))]

          (let [r (p/sh {:env base-env} yt-glas "bench" v60 "--audio-file" aud "--duration-sec" "6" "--muted" "--json")
                d (when (zero? (:exit r)) (json/parse-string (str/trim (:out r)) true))]
            (swap! report assoc :dash-60fps d)
            (check! "Separate DASH 1080p60 + PipeWire: HW AVD + 0 overruns + 0 underruns + real PW A/V sync"
                    (and (zero? (:exit r))
                         (true? (:hw_active d))
                         (true? (:zero_copy_dmabuf d))
                         (true? (:pipewire_active d))
                         (= "pipewire-audio" (:av_sync_clock_source d))
                         (zero? (:audio_overruns d -1))
                         (zero? (:audio_underruns d -1))
                         (pos? (:audio_played_frames d 0))
                         (zero? (:frames_dropped d -1))
                         (< (double (:av_sync_drift_ms_p95 d 999)) 30.0))
                    (pr-str (select-keys d [:hw_active :pipewire_active :av_sync_clock_source
                                            :frames_presented :frames_dropped :audio_played_frames
                                            :audio_overruns :audio_underruns :av_sync_drift_ms_p50 :av_sync_drift_ms_p95]))))

          (let [r (p/sh {:env base-env} yt-glas "bench" v30 "--audio-file" aud "--duration-sec" "5" "--muted" "--json")
                d (when (zero? (:exit r)) (json/parse-string (str/trim (:out r)) true))]
            (swap! report assoc :dash-30fps d)
            (check! "Separate DASH 1080p30 + PipeWire: 0 underruns, 0 overruns, real PW A/V sync"
                    (and (zero? (:exit r))
                         (true? (:hw_active d))
                         (true? (:pipewire_active d))
                         (= "pipewire-audio" (:av_sync_clock_source d))
                         (zero? (:audio_overruns d -1))
                         (zero? (:audio_underruns d -1))
                         (pos? (:audio_played_frames d 0))
                         (< (double (:av_sync_drift_ms_p95 d 999)) 35.0))
                    (pr-str (select-keys d [:presented_fps :pipewire_active :audio_played_frames
                                            :audio_overruns :audio_underruns :av_sync_drift_ms_p50 :av_sync_drift_ms_p95]))))

          (let [t0 (System/nanoTime)
                proc (p/process [yt-glas "bench" v60 "--audio-file" aud "--duration-sec" "15" "--muted" "--json"]
                                {:env base-env :out :string})
                q (start-event-pump proc)
                ev? (fn [prefix] (some? (wait-event! q #(str/starts-with? % prefix) 4000)))]
            (ev? "YT_GLAS_EVENT frame 30")
            (send-key! denv "k")
            (ev? "YT_GLAS_EVENT key pause 1")
            (send-key! denv "k")
            (ev? "YT_GLAS_EVENT key pause 0")
            (ev? "YT_GLAS_EVENT frame ")
            (send-key! denv "-k" "Right")
            (ev? "YT_GLAS_EVENT key seek ")
            (ev? "YT_GLAS_EVENT frame ")
            (send-key! denv "-k" "Left")
            (ev? "YT_GLAS_EVENT key seek ")
            (ev? "YT_GLAS_EVENT frame ")
            (send-key! denv "]")
            (ev? "YT_GLAS_EVENT key speed 125")
            (ev? "YT_GLAS_EVENT frame ")
            (send-key! denv "[")
            (ev? "YT_GLAS_EVENT key speed 100")
            (send-key! denv "[")
            (ev? "YT_GLAS_EVENT key speed 75")
            (ev? "YT_GLAS_EVENT frame ")
            (send-key! denv "]")
            (ev? "YT_GLAS_EVENT key speed 100")
            (send-key! denv "f")
            (ev? "YT_GLAS_EVENT key fullscreen ")
            (send-key! denv "q")
            (let [res (deref proc 5000 :timeout)
                  wall (/ (- (System/nanoTime) t0) 1e9)
                  d (when (and (map? res) (zero? (:exit res)))
                      (json/parse-string (str/trim (:out res)) true))]
              (when (= :timeout res) (p/destroy-tree proc))
              (swap! report assoc :interactive-keys d)
              (check! "Interactive wtype keys (pause/seek/speed/fullscreen/quit) responsive with 0 overruns"
                      (and (map? res)
                           (zero? (:exit res))
                           (< wall 11.0)
                           (>= (:keys_handled d 0) 10)
                           (>= (:pause_toggles d 0) 2)
                           (>= (:seeks_completed d 0) 2)
                           (>= (:speed_changes d 0) 4)
                           (>= (:fullscreen_toggles d 0) 1)
                           (= 100 (:final_speed_pct d))
                           (zero? (:audio_overruns d -1))
                           (< (double (:audio_clock_accounting_err_ms d 999)) 10.0)
                           (<= (:frames_dropped d 999) 5))
                      (str "wall=" (format "%.2fs" wall) " "
                           (pr-str (select-keys d [:keys_handled :pause_toggles :seeks_completed :speed_changes
                                                   :fullscreen_toggles :final_speed_pct :frames_presented
                                                   :frames_dropped :audio_overruns :audio_clock_accounting_err_ms
                                                   :av_sync_drift_ms_p95]))))))

          (let [t0 (System/nanoTime)
                proc (p/process [yt-glas "bench" v4s "--audio-file" aud3s "--muted" "--json"]
                                {:env base-env :out :string :err :string})
                res (deref proc 9000 :timeout)
                wall (/ (- (System/nanoTime) t0) 1e9)
                d (when (and (map? res) (zero? (:exit res)))
                    (json/parse-string (str/trim (:out res)) true))]
            (when (= :timeout res) (p/destroy-tree proc))
            (swap! report assoc :short-audio-eof d)
            (check! "Short audio EOF (4s video + 3s separate Opus) finishes all 240 frames without hanging"
                    (and (map? res)
                         (zero? (:exit res))
                         (< wall 7.0)
                         (= 240 (:frames_presented d))
                         (zero? (:frames_dropped d -1)))
                    (str "wall=" (format "%.2fs" wall) " "
                         (pr-str (select-keys d [:frames_presented :frames_dropped :final_pos_ms :pipewire_active])))))

          (let [env-open (assoc base-env "YT_GLAS_PROMPT_CMD" (str "printf '%s\\n' '" v2 "'"))
                proc (p/process [yt-glas "bench" v60 "--duration-sec" "3" "--muted" "--json"]
                                {:env env-open :out :string})
                q (start-event-pump proc)]
            (wait-event! q #(= % "YT_GLAS_EVENT ready") 4000)
            (send-key! denv "o")
            (let [res (deref proc 10000 :timeout)
                  d (when (and (map? res) (zero? (:exit res)))
                      (json/parse-string (str/trim (:out res)) true))]
              (when (= :timeout res) (p/destroy-tree proc))
              (swap! report assoc :key-open-handoff d)
              (check! "Wayland 'o' key switches playback to prompted clip (H.264 720p60 on AVD)"
                      (and (map? res)
                           (zero? (:exit res))
                           (= "h264" (:codec d))
                           (= 1280 (:width d))
                           (= 720 (:height d))
                           (true? (:hw_active d))
                           (pos? (:frames_presented d 0)))
                      (pr-str (select-keys d [:codec :width :height :hw_active :frames_presented])))))

          (let [search-log (str work "/search_handoff.txt")
                spy (str work "/yt-glas-spy.sh")
                prompt-cmd (str "if [ \"$YT_GLAS_PROMPT_TITLE\" = 'Search YouTube: ' ]; then printf 'apple m1\\n'; else printf '2\\n'; fi")]
            (spit spy (str "#!/bin/sh\n"
                           "if [ \"$1\" = 'search' ]; then exec '" yt-glas "' \"$@\"; fi\n"
                           "printf '%s\\n' \"$*\" > '" search-log "'\n"
                           "exit 0\n"))
            (fs/set-posix-file-permissions spy "rwxr-xr-x")
            (let [env-search (assoc base-env
                                    "YT_GLAS_PROMPT_CMD" prompt-cmd
                                    "YT_GLAS_SEARCH_FIXTURE" (str repo-root "/projects/yt-glas/fixtures/search_results.json"))
                  proc (p/process [player "--bench" "--yt-glas-bin" spy "--duration-sec" "6" "--muted" v60]
                                  {:env env-search :out :string})
                  q (start-event-pump proc)]
              (wait-event! q #(= % "YT_GLAS_EVENT ready") 4000)
              (send-key! denv "s")
              (let [res (deref proc 8000 :timeout)
                    handoff (when (fs/exists? search-log) (str/trim (slurp search-log)))]
                (when (= :timeout res) (p/destroy-tree proc))
                (swap! report assoc :key-search-handoff handoff)
                (check! "Wayland 's' key runs yt-glas search and hands off chosen video ID (z9Xy8Wv7Ut6) to play"
                        (and (map? res)
                             (zero? (:exit res))
                             (str/includes? (str handoff) "play z9Xy8Wv7Ut6"))
                        (str "exit=" (:exit res) " handoff=" (pr-str handoff))))))))
      (when out-json
        (fs/create-dirs (fs/parent out-json))
        (spit out-json (json/generate-string {:failures @failures :checks @results :telemetry @report} {:pretty true})))
      (finally
        (p/sh "test-display" "--name" tag "stop")
        (fs/delete-tree work)))
    (System/exit (if (zero? @failures) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
