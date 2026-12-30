#!/usr/bin/env snabb
;; Head-to-head 1080p60 playback benchmark: yt-glas (Apple M1 AVD VA-API DMA-BUF)
;; vs isolated throwaway Flatpak Chrome on the exact same synthetic VP9 & H.264 clips.
;; Never touches the user's live segel or live Chrome profile.
(ns yt-glas-bench
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def repo-root
  (str (fs/canonicalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))

(classpath/add-classpath (str repo-root "/desktop/lib"))
(require '[nested-segel])

(def clk-tck 100.0) ; Linux aarch64 USER_HZ is fixed at 100 ticks/sec.

(defn parse-args [args]
  (loop [[a b & more :as xs] args
         o {:duration-sec 15
            :codecs ["vp9" "h264"]
            :clips-dir "/tmp/yt-glas-bench-clips"
            :yt-glas nil
            :player nil
            :out-json nil
            :out-edn nil
            :skip-chrome false}]
    (cond
      (empty? xs) o
      (= a "--duration-sec") (recur more (assoc o :duration-sec (parse-long b)))
      (= a "--codecs") (recur more (assoc o :codecs (vec (remove str/blank? (str/split b #",")))))
      (= a "--clips-dir") (recur more (assoc o :clips-dir b))
      (= a "--yt-glas") (recur more (assoc o :yt-glas b))
      (= a "--player") (recur more (assoc o :player b))
      (= a "--out-json") (recur more (assoc o :out-json b))
      (= a "--out-edn") (recur more (assoc o :out-edn b))
      (= a "--skip-chrome") (recur (rest xs) (assoc o :skip-chrome true))
      (#{"-h" "--help"} a)
      (do (println "Usage: compare.clj [--duration-sec N] [--codecs vp9,h264] [--clips-dir DIR]")
          (println "                   [--yt-glas BIN] [--player BIN] [--out-json PATH] [--out-edn PATH] [--skip-chrome]")
          (System/exit 0))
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
      (throw (ex-info "ffmpeg-8.x not found on PATH or in /gnu/store" {}))))

(defn find-yt-glas-bins [opts]
  (let [yt-glas (or (:yt-glas opts)
                    (System/getenv "YT_GLAS_BIN")
                    (let [b (str repo-root "/bazel-bin/projects/yt-glas/yt-glas")]
                      (when (fs/executable? b) b)))
        player (or (:player opts)
                   (System/getenv "YT_GLAS_PLAYER")
                   (let [b (str repo-root "/bazel-bin/projects/yt-glas/yt-glas-player.bin/yt-glas-player")]
                     (when (fs/executable? b) b)))]
    (when-not (and yt-glas (fs/executable? yt-glas))
      (throw (ex-info (str "yt-glas binary not found (build //projects/yt-glas:yt-glas or pass --yt-glas): " yt-glas) {})))
    (when-not (and player (fs/executable? player))
      (throw (ex-info (str "yt-glas-player binary not found (build //projects/yt-glas:yt-glas-player or pass --player): " player) {})))
    {:yt-glas yt-glas :player player}))

(defn ensure-clip! [ffmpeg clips-dir codec duration-sec]
  (fs/create-dirs clips-dir)
  (let [ext (if (= codec "vp9") "webm" "mp4")
        path (str clips-dir "/synthetic_" codec "_1080p60_" duration-sec "s." ext)]
    (when-not (and (fs/exists? path) (> (fs/size path) 65536))
      (println (str "Generating deterministic 1080p60 " codec " clip (" duration-sec "s) -> " path))
      (let [base [ffmpeg "-y" "-loglevel" "error"
                  "-f" "lavfi" "-i" (str "testsrc2=size=1920x1080:rate=60:duration=" duration-sec)
                  "-f" "lavfi" "-i" (str "sine=frequency=440:sample_rate=48000:duration=" duration-sec)]
            enc (case codec
                  "vp9" ["-c:v" "libvpx-vp9" "-pix_fmt" "yuv420p" "-b:v" "4M"
                         "-deadline" "realtime" "-cpu-used" "6" "-row-mt" "1" "-threads" "4"
                         "-g" "60" "-c:a" "libopus" "-b:a" "128k" path]
                  "h264" ["-c:v" "libx264" "-profile:v" "high" "-pix_fmt" "yuv420p"
                          "-preset" "veryfast" "-b:v" "6M" "-g" "60"
                          "-c:a" "aac" "-b:a" "128k" "-movflags" "+faststart" path]
                  (throw (ex-info (str "unsupported codec: " codec) {})))
            r (apply p/sh (concat base enc))]
        (when-not (zero? (:exit r))
          (throw (ex-info (str "ffmpeg clip generation failed: " (:err r)) {})))))
    path))

(defn proc-table []
  (for [f (.listFiles (io/file "/proc"))
        :let [nm (.getName f)]
        :when (re-matches #"\d+" nm)
        :let [pid (parse-long nm)
              stat (try (slurp (str "/proc/" pid "/stat")) (catch Exception _ nil))]
        :when stat
        :let [rparen (.lastIndexOf ^String stat ")")]
        :when (pos? rparen)
        :let [fields (str/split (str/trim (subs stat (+ rparen 2))) #"\s+")
              ppid (some-> (nth fields 1 nil) parse-long)
              utime (or (some-> (nth fields 11 nil) parse-long) 0)
              stime (or (some-> (nth fields 12 nil) parse-long) 0)
              cmd (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))]]
    {:pid pid :ppid ppid :cpu-ticks (+ utime stime) :cmd cmd}))

(defn descendant-pids [roots]
  (let [tbl (proc-table)]
    (loop [seen (set roots)]
      (let [kids (set (map :pid (filter #(contains? seen (:ppid %)) tbl)))
            nxt (into seen kids)]
        (if (= nxt seen) seen (recur nxt))))))

(defn pid-smaps-kib [pid]
  (try
    (let [txt (slurp (str "/proc/" pid "/smaps_rollup"))]
      {:rss-kib (or (some-> (re-find #"Rss:\s+(\d+)\s+kB" txt) second parse-long) 0)
       :pss-kib (or (some-> (re-find #"Pss:\s+(\d+)\s+kB" txt) second parse-long) 0)})
    (catch Exception _ {:rss-kib 0 :pss-kib 0})))

(defn pid-fd-summary [pid]
  (let [fds (try (.listFiles (io/file (str "/proc/" pid "/fd"))) (catch Exception _ nil))]
    (reduce (fn [acc fd]
              (let [link (try (str (java.nio.file.Files/readSymbolicLink (.toPath fd))) (catch Exception _ ""))]
                (cond
                  (str/includes? link "/dev/video") (update acc :video-fds inc)
                  (str/includes? link "dmabuf") (update acc :dmabuf-fds inc)
                  :else acc)))
            {:video-fds 0 :dmabuf-fds 0}
            (or fds []))))

(defn sample-tree [pids]
  (let [tbl-by-pid (into {} (map (juxt :pid identity) (proc-table)))
        live (filter #(contains? tbl-by-pid %) pids)]
    (reduce (fn [acc pid]
              (let [{:keys [rss-kib pss-kib]} (pid-smaps-kib pid)
                    {:keys [video-fds dmabuf-fds]} (pid-fd-summary pid)
                    ticks (get-in tbl-by-pid [pid :cpu-ticks] 0)]
                (-> acc
                    (update :rss-kib + rss-kib)
                    (update :pss-kib + pss-kib)
                    (update :cpu-ticks + ticks)
                    (update :video-fds + video-fds)
                    (update :dmabuf-fds + dmabuf-fds)
                    (update :procs inc))))
            {:rss-kib 0 :pss-kib 0 :cpu-ticks 0 :video-fds 0 :dmabuf-fds 0 :procs 0}
            live)))

(defn median [xs]
  (let [s (vec (sort xs))
        n (count s)]
    (if (zero? n) 0.0 (double (nth s (quot n 2))))))

(defn round2 [x] (/ (Math/round (* (double x) 100.0)) 100.0))
(defn round3 [x] (/ (Math/round (* (double x) 1000.0)) 1000.0))

(defn wait-for [pred ms]
  (loop [left ms]
    (let [v (pred)]
      (cond v v
            (pos? left) (do (Thread/sleep 100) (recur (- left 100)))
            :else nil))))

(defn free-port []
  (with-open [s (java.net.ServerSocket. 0)]
    (.getLocalPort s)))

(defn cdp-get [port path]
  (try
    (let [r (p/sh "curl" "-sS" "--max-time" "2" (str "http://127.0.0.1:" port path))]
      (when (zero? (:exit r)) (json/parse-string (:out r) true)))
    (catch Exception _ nil)))

(defn cdp-query!
  "Connects to a Chrome DevTools page websocket, enables Media domain to capture
  kVideoDecoderName/kIsPlatformVideoDecoder, and evaluates an optional JS expression."
  [ws-url js-expr wait-ms]
  (let [media-props (atom {})
        eval-res (atom nil)
        buf (StringBuilder.)
        listener (reify java.net.http.WebSocket$Listener
                   (onOpen [_ ws] (.request ws 1))
                   (onText [_ ws data last?]
                     (.append buf data)
                     (when last?
                       (let [m (try (json/parse-string (str buf) true) (catch Exception _ nil))]
                         (.setLength buf 0)
                         (when (= "Media.playerPropertiesChanged" (:method m))
                           (doseq [{:keys [name value]} (get-in m [:params :properties])]
                             (swap! media-props assoc name value)))
                         (when (= 2 (:id m))
                           (reset! eval-res (get-in m [:result :result :value])))))
                     (.request ws 1)
                     nil)
                   (onClose [_ _ _ _] nil)
                   (onError [_ _ _ _] nil))
        ws (.join (.buildAsync (.newWebSocketBuilder (java.net.http.HttpClient/newHttpClient))
                               (java.net.URI. ws-url) listener))]
    (try
      (.join (.sendText ws (json/generate-string {:id 1 :method "Media.enable" :params {}}) true))
      (when js-expr
        (.join (.sendText ws (json/generate-string
                              {:id 2 :method "Runtime.evaluate"
                               :params {:expression js-expr :returnByValue true}}) true)))
      (wait-for #(and (or (nil? js-expr) (some? @eval-res))
                      (get @media-props "kVideoDecoderName"))
                wait-ms)
      {:media @media-props :value @eval-res}
      (finally (.abort ws)))))

(defn bench-yt-glas!
  "Runs yt-glas bench inside an isolated nested segel compositor and samples process-tree
  smaps_rollup RSS/PSS alongside the player's own VA-API/DMA-BUF/sync telemetry."
  [{:keys [yt-glas player]} clip duration-sec]
  (let [pid-self (.pid (java.lang.ProcessHandle/current))
        display (str "ytglas-" pid-self "-" (System/currentTimeMillis))
        root (str (fs/create-temp-dir {:prefix "yt-glas-nested-segel-"}))
        ;; Pre-start test-display so Guix's sway lookup finishes before nested-segel's 20 s timeout.
        td-init (p/sh "test-display" "--name" display "--size" "1920x1080" "start")
        _ (when-not (zero? (:exit td-init))
            (throw (ex-info (str "test-display start failed: " (:err td-init)) {})))
        v (nested-segel/start! root display nil {})]
    (try
      (let [env (-> (into {} (System/getenv))
                    (dissoc "DISPLAY" "SWAYSOCK")
                    (merge (nested-segel/env v true))
                    (assoc "YT_GLAS_PLAYER" player
                           "XDG_SESSION_TYPE" "wayland"))
            t0 (System/nanoTime)
            proc (p/process [yt-glas "bench" clip "--duration-sec" (str duration-sec) "--json"]
                            {:env env :out :string :err :string})
            root-pid (.pid (:proc proc))
            samples (atom [])
            sampler (future
                      (while (p/alive? proc)
                        (let [pids (descendant-pids [root-pid])
                              s (sample-tree pids)]
                          (when (pos? (:procs s)) (swap! samples conj s)))
                        (Thread/sleep 200)))
            res @proc
            _ @sampler
            wall-sec (/ (- (System/nanoTime) t0) 1e9)]
        (when-not (zero? (:exit res))
          (throw (ex-info (str "yt-glas bench failed (exit " (:exit res) "): " (:err res))
                          {:exit (:exit res) :out (:out res) :err (:err res)})))
        (let [telemetry (json/parse-string (str/trim (:out res)) true)
              ss @samples
              peak-rss-mib (round2 (/ (apply max (or (seq (map :rss-kib ss)) [0])) 1024.0))
              med-rss-mib (round2 (/ (median (map :rss-kib ss)) 1024.0))
              peak-pss-mib (round2 (/ (apply max (or (seq (map :pss-kib ss)) [0])) 1024.0))
              med-pss-mib (round2 (/ (median (map :pss-kib ss)) 1024.0))
              max-video-fds (apply max (or (seq (map :video-fds ss)) [0]))
              max-dmabuf-fds (apply max (or (seq (map :dmabuf-fds ss)) [0]))]
          {:runner "yt-glas"
           :display "nested-segel"
           :codec (:codec telemetry)
           :resolution (str (:width telemetry) "x" (:height telemetry))
           :hw-decoder (:hw_decoder telemetry)
           :hw-active (:hw_active telemetry)
           :zero-copy-dmabuf (:zero_copy_dmabuf telemetry)
           :dmabuf-fourcc (:dmabuf_fourcc telemetry)
           :tree-rss-peak-mib (max peak-rss-mib (double (:rss_mib telemetry 0)))
           :tree-rss-median-mib (if (pos? med-rss-mib) med-rss-mib (double (:rss_mib telemetry 0)))
           :tree-pss-peak-mib (max peak-pss-mib (double (:pss_mib telemetry 0)))
           :tree-pss-median-mib (if (pos? med-pss-mib) med-pss-mib (double (:pss_mib telemetry 0)))
           :maxrss-mib (:maxrss_mib telemetry)
           :cpu-cores (:cpu_cores telemetry)
           :cpu-sec (:cpu_sec telemetry)
           :wall-sec (round3 wall-sec)
           :frames-decoded (:frames_decoded telemetry)
           :frames-presented (:frames_presented telemetry)
           :frames-dropped (:frames_dropped telemetry)
           :decoded-fps (:decoded_fps telemetry)
           :presented-fps (:presented_fps telemetry)
           :av-sync-clock-source (:av_sync_clock_source telemetry)
           :av-sync-drift-ms-p50 (:av_sync_drift_ms_p50 telemetry)
           :av-sync-drift-ms-p95 (:av_sync_drift_ms_p95 telemetry)
           :av-sync-drift-ms-max (:av_sync_drift_ms_max telemetry)
           :cold-start-first-frame-ms (:cold_start_first_frame_ms telemetry)
           :avd-video-fds (max max-video-fds (:avd_video_fds telemetry 0))
           :dmabuf-fds (max max-dmabuf-fds (:dmabuf_fds telemetry 0))
           :audio-decoded-frames (:audio_decoded_frames telemetry)
           :audio-played-frames (:audio_played_frames telemetry)
           :audio-overruns (:audio_overruns telemetry)
           :audio-underruns (:audio_underruns telemetry)
           :pipewire-active (:pipewire_active telemetry)
           :proc-count-max (apply max (or (seq (map :procs ss)) [1]))}))
      (finally
        (nested-segel/stop! v)
        (p/sh "test-display" "--name" display "stop")
        (fs/delete-tree root)))))

(defn chrome-pids-for-profile [profile-dir]
  (let [tbl (proc-table)
        roots (set (map :pid (filter #(str/includes? (:cmd %) profile-dir) tbl)))]
    (descendant-pids roots)))

(defn stop-chrome-profile! [profile-dir]
  (let [pids (chrome-pids-for-profile profile-dir)]
    (when (seq pids)
      (doseq [pid pids] (try (p/sh "kill" "-TERM" (str pid)) (catch Exception _)))
      (wait-for #(empty? (chrome-pids-for-profile profile-dir)) 8000)
      (doseq [pid (chrome-pids-for-profile profile-dir)]
        (try (p/sh "kill" "-KILL" (str pid)) (catch Exception _))))))

(defn bench-chrome!
  "Runs an isolated throwaway Flatpak Chrome instance (--user-data-dir in /tmp) inside a
  dedicated headless Wayland test-display playing the exact same clip, measuring tree
  RSS/PSS, CPU cores over steady-state playback, frames, dropped frames, AV drift, and
  cold start to first rendered video frame."
  [clip duration-sec]
  (let [pid-self (.pid (java.lang.ProcessHandle/current))
        tag (str "ytglas-chr-" pid-self "-" (System/currentTimeMillis))
        work (str (fs/create-temp-dir {:prefix "yt-glas-chrome-bench-"}))
        profile (str work "/profile")
        clip-copy (str work "/" (fs/file-name clip))
        html (str work "/bench.html")
        port (free-port)]
    (fs/create-dirs profile)
    (fs/copy clip clip-copy {:replace-existing true})
    (spit html
          (str "<!doctype html><html><body style='margin:0;background:#000'>"
               "<video id=v autoplay loop muted playsinline width=1920 height=1080 src=\""
               (fs/file-name clip-copy) "\"></video>"
               "<script>"
               "const v = document.getElementById('v');"
               "window.__bench = { firstFrameEpochMs: null, startPerfMs: null, firstMediaTime: null, drifts: [], rvfcFrames: 0 };"
               "function onFrame(now, meta) {"
               "  const b = window.__bench;"
               "  b.rvfcFrames++;"
               "  if (b.firstFrameEpochMs === null) {"
               "    b.firstFrameEpochMs = Date.now();"
               "    b.startPerfMs = now;"
               "    b.firstMediaTime = meta.mediaTime;"
               "  } else if (b.drifts.length < 4096) {"
               "    const wallSec = (now - b.startPerfMs) / 1000.0;"
               "    const mediaSec = meta.mediaTime - b.firstMediaTime;"
               "    if (mediaSec >= 0) b.drifts.push(Math.abs((mediaSec - wallSec) * 1000.0));"
               "  }"
               "  if (v.requestVideoFrameCallback) v.requestVideoFrameCallback(onFrame);"
               "}"
               "if (v.requestVideoFrameCallback) v.requestVideoFrameCallback(onFrame);"
               "window.__snapshot = () => {"
               "  const q = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality() : {};"
               "  const d = window.__bench.drifts.slice().sort((a,b) => a - b);"
               "  const pct = p => d.length ? d[Math.min(d.length - 1, Math.floor((d.length - 1) * p))] : 0;"
               "  return JSON.stringify({"
               "    totalFrames: q.totalVideoFrames || 0,"
               "    droppedFrames: q.droppedVideoFrames || 0,"
               "    rvfcFrames: window.__bench.rvfcFrames,"
               "    currentTime: v.currentTime,"
               "    firstFrameEpochMs: window.__bench.firstFrameEpochMs,"
               "    driftP50: pct(0.5), driftP95: pct(0.95), driftMax: pct(1.0)"
               "  });"
               "};"
               "setInterval(() => {"
               "  const q = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality() : {};"
               "  document.title = 'BENCH ' + (q.totalVideoFrames || 0);"
               "}, 150);"
               "</script></body></html>"))
    (try
      (let [td-start (p/sh "test-display" "--name" tag "--size" "1920x1080" "start")]
        (when-not (zero? (:exit td-start))
          (throw (ex-info (str "test-display start failed: " (:err td-start)) {}))))
      (let [denv (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))
                                (str/split-lines (:out (p/sh "test-display" "--name" tag "exec" "--" "env")))))
            env (-> (into {} (System/getenv))
                    (dissoc "DISPLAY" "SEGEL_SOCKET" "SEGEL_LISTEN_SOCKET" "SWAYSOCK")
                    (merge (select-keys denv ["WAYLAND_DISPLAY" "XDG_SESSION_TYPE"]))
                    (assoc "XDG_STATE_HOME" (str work "/state")))
            ;; Flatpak isolates /tmp by default, so pass --filesystem=<work> explicitly to expose
            ;; the throwaway profile and clip without ever touching the user's real Chrome profile.
            argv ["flatpak" "run" "--no-documents-portal" "--socket=wayland" "--nosocket=x11"
                  (str "--filesystem=" work)
                  "com.google.Chrome"
                  "--ozone-platform=wayland"
                  "--enable-features=AcceleratedVideoDecodeLinuxGL,AcceleratedVideoDecodeLinuxZeroCopyGL,VaapiIgnoreDriverChecks"
                  (str "--user-data-dir=" profile)
                  (str "--remote-debugging-port=" port)
                  "--no-first-run" "--no-default-browser-check" "--disable-sync"
                  "--autoplay-policy=no-user-gesture-required"
                  (str "file://" html)]
            launch-epoch-ms (System/currentTimeMillis)
            _proc (p/process argv {:env env :out :discard :err :discard})
            page (wait-for #(first (filter (fn [t] (str/starts-with? (str (:title t)) "BENCH "))
                                           (cdp-get port "/json/list")))
                           25000)]
        (when-not page
          (throw (ex-info "isolated Chrome did not open benchmark page in time" {:port port})))
        ;; Wait until at least 1 video frame renders so steady-state CPU starts post-launch.
        (wait-for #(let [ts (cdp-get port "/json/list")
                         p0 (first (filter (fn [t] (str/starts-with? (str (:title t)) "BENCH ")) ts))
                         n (some-> (re-find #"BENCH (\d+)" (str (:title p0))) second parse-long)]
                     (when (and n (pos? n)) n))
                  15000)
        (let [ws-url (:webSocketDebuggerUrl page)
              snap0-res (cdp-query! ws-url "window.__snapshot()" 4000)
              snap0 (when (:value snap0-res) (json/parse-string (:value snap0-res) true))
              t0-ns (System/nanoTime)
              pids0 (chrome-pids-for-profile profile)
              s0 (sample-tree pids0)
              ;; Measure steady-state playback over duration-sec (capped at duration-sec - 2 for short clips).
              measure-sec (max 5 (- duration-sec 2))
              samples (atom [s0])
              end-ns (+ t0-ns (* (long measure-sec) 1000000000))]
          (while (< (System/nanoTime) end-ns)
            (Thread/sleep 250)
            (swap! samples conj (sample-tree (chrome-pids-for-profile profile))))
          (let [t1-ns (System/nanoTime)
                s1 (sample-tree (chrome-pids-for-profile profile))
                snap1-res (cdp-query! ws-url "window.__snapshot()" 4000)
                snap1 (when (:value snap1-res) (json/parse-string (:value snap1-res) true))
                media (merge (:media snap0-res) (:media snap1-res))
                wall-sec (/ (- t1-ns t0-ns) 1e9)
                cpu-sec (/ (max 0 (- (:cpu-ticks s1) (:cpu-ticks s0))) clk-tck)
                cpu-cores (if (> wall-sec 0.1) (/ cpu-sec wall-sec) 0.0)
                ss (conj @samples s1)
                frames-delta (max 0 (- (or (:totalFrames snap1) 0) (or (:totalFrames snap0) 0)))
                dropped-delta (max 0 (- (or (:droppedFrames snap1) 0) (or (:droppedFrames snap0) 0)))
                first-ms (when-let [fe (:firstFrameEpochMs snap1)] (max 0 (- fe launch-epoch-ms)))
                decoder (or (get media "kVideoDecoderName") "unknown")
                hw-active (= "VaapiVideoDecoder" decoder)]
            {:runner "chrome-isolated"
             :display "test-display"
             :hw-decoder decoder
             :hw-active hw-active
             :is-platform-decoder (= "true" (str (get media "kIsPlatformVideoDecoder")))
             :tree-rss-peak-mib (round2 (/ (apply max (map :rss-kib ss)) 1024.0))
             :tree-rss-median-mib (round2 (/ (median (map :rss-kib ss)) 1024.0))
             :tree-pss-peak-mib (round2 (/ (apply max (map :pss-kib ss)) 1024.0))
             :tree-pss-median-mib (round2 (/ (median (map :pss-kib ss)) 1024.0))
             :cpu-cores (round3 cpu-cores)
             :cpu-sec (round3 cpu-sec)
             :wall-sec (round3 wall-sec)
             :frames-decoded frames-delta
             :frames-presented (max 0 (- frames-delta dropped-delta))
             :frames-dropped dropped-delta
             :decoded-fps (round2 (if (> wall-sec 0.1) (/ frames-delta wall-sec) 0.0))
             :presented-fps (round2 (if (> wall-sec 0.1) (/ (max 0 (- frames-delta dropped-delta)) wall-sec) 0.0))
             :av-sync-drift-ms-p50 (round3 (or (:driftP50 snap1) 0.0))
             :av-sync-drift-ms-p95 (round3 (or (:driftP95 snap1) 0.0))
             :av-sync-drift-ms-max (round3 (or (:driftMax snap1) 0.0))
             :cold-start-first-frame-ms (or first-ms -1)
             :avd-video-fds (apply max (map :video-fds ss))
             :dmabuf-fds (apply max (map :dmabuf-fds ss))
             :proc-count-max (apply max (map :procs ss))})))
      (finally
        (stop-chrome-profile! profile)
        (p/sh "test-display" "--name" tag "stop")
        (fs/delete-tree work)))))

(defn print-table [results]
  (println)
  (println "=== yt-glas vs Isolated Chrome (1080p60 M1 AVD VA-API) ===")
  (println (format "%-6s %-16s %8s %8s %7s %7s %6s %9s %9s %-18s"
                   "Codec" "Runner" "RSS(MiB)" "PSS(MiB)" "Cores" "FPS" "Drop" "DriftP95" "Start(ms)" "Decoder"))
  (doseq [{:keys [codec yt-glas chrome]} results
          r (remove nil? [yt-glas chrome])]
    (println (format "%-6s %-16s %8.1f %8.1f %7.3f %7.1f %6d %7.2fms %9.1f %-18s"
                     codec
                     (:runner r)
                     (double (:tree-rss-peak-mib r 0))
                     (double (:tree-pss-peak-mib r 0))
                     (double (:cpu-cores r 0))
                     (double (:presented-fps r 0))
                     (long (:frames-dropped r 0))
                     (double (:av-sync-drift-ms-p95 r 0))
                     (double (:cold-start-first-frame-ms r -1))
                     (str (:hw-decoder r))))))

(defn -main [& args]
  (let [opts (parse-args args)
        ffmpeg (find-guix-ffmpeg)
        bins (find-yt-glas-bins opts)
        results
        (vec
         (for [codec (:codecs opts)]
           (let [clip (ensure-clip! ffmpeg (:clips-dir opts) codec (:duration-sec opts))
                 _ (println (str "\n==> Benchmarking yt-glas on " codec " 1080p60 (" (:duration-sec opts) "s) inside nested-segel..."))
                 yg (bench-yt-glas! bins clip (:duration-sec opts))
                 ch (when-not (:skip-chrome opts)
                      (println (str "==> Benchmarking isolated Chrome on " codec " 1080p60 (" (:duration-sec opts) "s) inside test-display..."))
                      (bench-chrome! clip (:duration-sec opts)))]
             {:codec codec :clip clip :duration-sec (:duration-sec opts) :yt-glas yg :chrome ch})))
        report {:timestamp (str (java.time.Instant/now))
                :host (str/trim (:out (p/sh "uname" "-a")))
                :duration-sec (:duration-sec opts)
                :results results}]
    (print-table results)
    (when-let [p (:out-json opts)]
      (fs/create-dirs (fs/parent p))
      (spit p (json/generate-string report {:pretty true})))
    (when-let [p (:out-edn opts)]
      (fs/create-dirs (fs/parent p))
      (spit p (pr-str report)))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
