(ns brygga.unified-mem-e2e
  "Multi-app unified-memory integration test on a hidden test-display:
   nested segel (real Mesa AGX renderD128) + throwaway Rex server + brygga-panes
   (2 terminal tabs on workspace 1) + isolated Flatpak Chrome (AVD hardware H.264
   video decode on workspace 2).

   Verifies all four unified-memory improvements working together:
     1. brygga-panes uses zero-copy zwp_linux_dmabuf_v1 (0 memfd:brygga-panes fds,
        shared dmabuf kernel inodes with segel, low Private_Dirty without w->canvas)
        and drops buffers when suspended on an inactive workspace.
     2. segel frees its CPU wallpaper buffer (:wp-cpu-bytes = 0), tracks partial
        damage (:partial-damage > 0), applies :smart-gaps for solo Chrome, and
        shares dmabuf kernel inodes zero-copy with Chrome GPU.
     3. Chrome opens apple_avd (/dev/video*) via chrome-unified's default VA-API
        zero-copy flags and decodes H.264 frames smoothly.
     4. Complete isolation: kills only PIDs scoped to its own throwaway profile
        and temp dir, leaving the user's live segel and browser untouched.

     cd desktop/build/brygga && bb verify:unified-mem [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brygga.nested-segel :as nv]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def pane-class "dev.engstrand.RexPane")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "unified-mem: " name) (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 150) (recur (+ t 150))))))

(defn- segel-pid-for [socket-path]
  (first
   (for [f (.listFiles (io/file "/proc"))
         :when (re-matches #"\d+" (.getName f))
         :let [pid (parse-long (.getName f))
               comm (try (str/trim (slurp (str "/proc/" pid "/comm"))) (catch Exception _ ""))]
         :when (= comm "segel")
         :let [env (try (slurp (str "/proc/" pid "/environ")) (catch Exception _ ""))]
         :when (str/includes? env (str "SEGEL_LISTEN_SOCKET=" socket-path))]
     pid)))

(defn- free-port []
  (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))

(defn- cdp-get [port path]
  (try
    (let [r (p/sh "curl" "-sS" "--max-time" "2" (str "http://127.0.0.1:" port path))]
      (when (zero? (:exit r)) (json/parse-string (:out r) true)))
    (catch Exception _ nil)))

(defn- pids-matching [needle]
  (let [all (for [f (.listFiles (io/file "/proc"))
                  :when (re-matches #"\d+" (.getName f))
                  :let [pid (parse-long (.getName f))
                        cmd (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))
                        stat (try (slurp (str "/proc/" pid "/stat")) (catch Exception _ ""))
                        ppid (some-> (re-find #"\) \S+ (\d+)" stat) second parse-long)]]
              {:pid pid :ppid ppid :cmd cmd})
        roots (set (map :pid (filter #(str/includes? (:cmd %) needle) all)))]
    (loop [seen roots]
      (let [kids (set (map :pid (filter #(contains? seen (:ppid %)) all)))
            nxt (into seen kids)]
        (if (= nxt seen) seen (recur nxt))))))

(defn- kill-pids! [pids]
  (when (seq pids)
    (doseq [pid pids] (try (p/sh "kill" "-TERM" (str pid)) (catch Exception _)))
    (Thread/sleep 400)
    (doseq [pid pids] (try (p/sh "kill" "-KILL" (str pid)) (catch Exception _)))))

(defn- fd-stats [pid]
  (let [fds (try (.listFiles (io/file (str "/proc/" pid "/fd"))) (catch Exception _ nil))]
    (reduce (fn [acc fd]
              (let [name (.getName fd)
                    link (try (str (java.nio.file.Files/readSymbolicLink (.toPath fd))) (catch Exception _ ""))]
                (cond
                  (str/includes? link "dmabuf")
                  (let [info (try (slurp (str "/proc/" pid "/fdinfo/" name)) (catch Exception _ ""))
                        ino (second (re-find #"ino:\s*(\d+)" info))]
                    (cond-> (update acc :dmabuf-fds inc)
                      ino (update :dmabuf-inos conj ino)))
                  (str/includes? link "memfd:brygga-panes")
                  (update acc :panes-memfd inc)
                  (str/includes? link "/dev/video")
                  (update acc :video-fds conj link)
                  :else acc)))
            {:dmabuf-fds 0 :dmabuf-inos #{} :panes-memfd 0 :video-fds []}
            (or fds []))))

(defn- private-dirty-mb [pid]
  (try
    (let [s (slurp (str "/proc/" pid "/smaps_rollup"))
          kb (some-> (re-find #"Private_Dirty:\s+(\d+)" s) second parse-long)]
      (when kb (/ kb 1024.0)))
    (catch Exception _ nil)))

(defn- panes-stats [sock-path]
  (try
    (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock-path))]
      (try
        (.write ch (java.nio.ByteBuffer/wrap (.getBytes "stats\n" "UTF-8")))
        (.shutdownOutput ch)
        (let [sb (StringBuilder.)
              buf (java.nio.ByteBuffer/allocate 4096)]
          (loop []
            (.clear buf)
            (let [n (.read ch buf)]
              (when (pos? n)
                (.append sb (String. (.array buf) 0 n "UTF-8"))
                (recur))))
          (str sb))
        (finally (.close ch))))
    (catch Exception _ nil)))

(defn- start-in-display! [display root tag argv env]
  (let [f (str root "/" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec " (str/join " " (map #(str "'" % "'") argv)) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/" tag ".out") :err (str root "/" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- ffmpeg-clip! [out-mp4]
  (let [args ["-y" "-f" "lavfi" "-i" "testsrc2=size=640x360:rate=30:duration=4"
              "-c:v" "libx264" "-profile:v" "high" "-pix_fmt" "yuv420p" "-movflags" "+faststart" out-mp4]
        r (if (fs/which "ffmpeg")
            (apply p/sh "ffmpeg" args)
            (apply p/sh "guix" "shell" "ffmpeg" "--" "ffmpeg" args))]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "ffmpeg failed: " (:err r)) {})))))

(defn- find-segel-bin []
  (let [dev-bin (str (System/getProperty "user.home") "/projects/segel/build/segel")]
    (or (not-empty (System/getenv "SEGEL_BIN"))
        (when (fs/executable? dev-bin) dev-bin)
        (nv/bin))))

(defn- run! [root keep?]
  (let [pid-self (.pid (java.lang.ProcessHandle/current))
        display (str "unified-mem-" pid-self)
        home (System/getProperty "user.home")
        chrome-profile (str home "/.var/app/com.google.Chrome/unified-mem-e2e-" pid-self)
        segel-bin (find-segel-bin)
        panes-bin (str checkout "/desktop/build/brygga/target/brygga-panes")
        _ (when-not (fs/executable? panes-bin)
            (throw (ex-info (str "build brygga-panes first: bb desktop/build/brygga/build.bb (missing " panes-bin ")") {})))]
    (fs/create-dirs chrome-profile)
    (ffmpeg-clip! (str chrome-profile "/clip.mp4"))
    (spit (str chrome-profile "/play.html")
          (str "<!doctype html><html><body>"
               "<video id=v autoplay loop muted playsinline width=640 height=360 src=\"clip.mp4\"></video>"
               "<script>const v=document.getElementById('v');"
               "setInterval(()=>{const q=v.getVideoPlaybackQuality?v.getVideoPlaybackQuality():{};"
               "document.title='UPLAY '+(q.totalVideoFrames||0)+' '+v.currentTime.toFixed(2);},200);</script></body></html>"))

    ;; Minimal segel init.clj with real wallpaper + :smart-gaps disabled initially.
    (let [cfg-dir (str root "/segel-cfg")
          wp-src (str checkout "/desktop/configs/segel/wallpaper.jpg")]
      (fs/create-dirs cfg-dir)
      (when (fs/exists? wp-src) (fs/copy wp-src (str cfg-dir "/wallpaper.jpg")))
      (spit (str cfg-dir "/init.clj")
            (str "(ns user.config (:require [babashka.fs :as fs] [segel.core :as core]))\n"
                 "(let [w \"" cfg-dir "/wallpaper.jpg\"] (when (fs/exists? w) (core/load-wallpaper! w)))\n")))

    (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
    (let [segel (atom nil)
          rex-srv (atom nil)
          hub (atom nil)
          chrome-proc (atom nil)]
      (try
        (with-redefs [nv/bin (constantly segel-bin)]
          (reset! segel (nv/start! root display (str root "/segel-cfg")))
          (let [sg @segel
                segel-pid (segel-pid-for (:socket sg))
                bin (ts/stubs! (str root "/stubs"))
                _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
                s (ts/start! {:path-prepend bin})
                _ (reset! rex-srv s)
                config (str root "/config.edn")
                _ (v/config! s config [{:label "tab-a"} {:label "tab-b"}])
                env0 (with-redefs [v/display display] (v/client-env s root config))
                run-dir (str (:root s) "/run")
                wd (str (fs/path (fs/parent (fs/path (get env0 "WAYLAND_DISPLAY"))) (:wayland sg)))
                _ (fs/create-sym-link (str run-dir "/" (:wayland sg)) wd)
                hub-sock (str root "/hub.sock")
                env (merge env0 (nv/env sg true)
                           {"BRYGGA_WINDOWS_SOCKET" hub-sock
                            "BRYGGA_WM" "segel"
                            "BRYGGA_LOG" (str root "/hub.log")
                            "BRYGGA_PANES_MODE" "own"
                            "BRYGGA_PANES_LOG" (str root "/panes.log")
                            "BRYGGA_PANES" panes-bin})
                _ (reset! hub (start-in-display! display root "hub" [(str (fs/which "snabb")) "-Xmx32m" "windows"] env))
                panes-wins #(filter (fn [w] (= pane-class (:class w))) (nv/ctl sg '(vec (segel.main/windows))))]

            ;; Wait for both Rex tabs to open as brygga-panes windows in nested segel.
            (check! "both brygga-panes windows mapped inside nested segel"
                    (boolean (wait-for 20000 #(>= (count (panes-wins)) 2)))
                    (str "count=" (count (panes-wins))))

            ;; Wait a moment for frames + wallpaper upload.
            (Thread/sleep 600)

            ;; 1. Verify segel freed wallpaper CPU copy after GLES upload.
            (let [pf (nv/ctl sg '(segel.core/perf))]
              (check! "segel freed CPU wallpaper copy after GPU upload (:wp-cpu-bytes = 0)"
                      (= 0 (:wp-cpu-bytes pf))
                      (pr-str (select-keys pf [:wp-cpu-bytes :frames :partial-damage :full-damage]))))

            ;; 2. Inspect brygga-panes zero-copy dmabuf + no w->canvas + shared inodes with segel!
            (let [panes-sock (str run-dir "/brygga-panes-" (:wayland sg) ".sock")
                  st (wait-for 5000 #(let [x (panes-stats panes-sock)] (when (and x (str/includes? x "dmabuf=")) x)))
                  panes-pid (first (filter (fn [pid]
                                             (let [c (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))]
                                               (str/includes? c "brygga-panes")))
                                           (pids-matching hub-sock)))
                  pfd (when panes-pid (fd-stats panes-pid))
                  sfd (when segel-pid (fd-stats segel-pid))
                  shared-inos (when (and pfd sfd) (clojure.set/intersection (:dmabuf-inos pfd) (:dmabuf-inos sfd)))
                  pdirty (when panes-pid (private-dirty-mb panes-pid))]
              (check! "brygga-panes selected dmabuf backend"
                      (and st (str/includes? st "backend dmabuf") (boolean (re-find #"dmabuf=[1-9]" st)))
                      (str/replace (str st) "\n" " | "))
              (check! "brygga-panes holds 0 memfd:brygga-panes fds"
                      (and pfd (= 0 (:panes-memfd pfd)) (pos? (:dmabuf-fds pfd)))
                      (pr-str (select-keys pfd [:dmabuf-fds :panes-memfd])))
              (check! "brygga-panes and segel share identical dmabuf kernel inodes"
                      (boolean (seq shared-inos))
                      (str "shared-count=" (count shared-inos) " panes-pid=" panes-pid " segel-pid=" segel-pid))
              (check! "brygga-panes Private_Dirty < 25 MiB (w->canvas eliminated)"
                      (and pdirty (< pdirty 25.0))
                      (format "Private_Dirty=%.1f MiB" (double (or pdirty -1))))

              ;; Trigger partial damage by typing into the active pane via virtual keyboard (wtype).
              (let [p0 (:partial-damage (nv/ctl sg '(segel.core/perf)) 0)
                    denv0 (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))
                                         (str/split-lines (:out (p/sh "test-display" "--name" display "exec" "--" "env")))))]
                (p/sh {:extra-env (assoc denv0 "WAYLAND_DISPLAY" (:wayland sg))}
                      "wtype" "-d" "40" "echo unified-mem" "-k" "Return")
                (Thread/sleep 600)
                (let [pf1 (nv/ctl sg '(segel.core/perf))
                      p1 (:partial-damage pf1 0)]
                  (check! "segel recorded partial-damage frames on terminal update"
                          (> p1 p0)
                          (str "partial-damage " p0 " -> " p1 " full-damage=" (:full-damage pf1)))))

              ;; 3. Switch segel to workspace 2 -> workspace 1's brygga-panes must suspend & drop buffers!
              (nv/ctl sg '(segel.main/switch-workspace! 2))
              (let [st-susp (wait-for 6000 #(let [x (panes-stats panes-sock)]
                                              (when (and x
                                                         (re-find #"suspended=1" x)
                                                         (not (re-find #"suspended=0" x))
                                                         (not (re-find #"bufs=[1-9]" x)))
                                                x)))]
                (check! "switching to ws 2 suspends brygga-panes and drops all idle buffers (bufs=0)"
                        (some? st-susp)
                        (str/replace (str (or st-susp (panes-stats panes-sock))) "\n" " | ")))

              ;; 4. Launch isolated Flatpak Chrome inside nested segel on workspace 2 with H.264 clip!
              (let [port (free-port)
                    denv (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))
                                        (str/split-lines (:out (p/sh "test-display" "--name" display "exec" "--" "env")))))
                    cenv (-> (into {} (System/getenv))
                             (dissoc "DISPLAY" "SEGEL_SOCKET" "SEGEL_LISTEN_SOCKET" "SWAYSOCK")
                             (merge (select-keys denv ["XDG_RUNTIME_DIR" "XDG_SESSION_TYPE"]))
                             (assoc "WAYLAND_DISPLAY" (:wayland sg)
                                    "CHROME_UNIFIED_ARGS"
                                    (str "--user-data-dir=" chrome-profile
                                         " --remote-debugging-port=" port
                                         " --no-first-run --no-default-browser-check --disable-sync"
                                         " --autoplay-policy=no-user-gesture-required")
                                    "XDG_STATE_HOME" (str root "/chrome-state")))
                    _ (reset! chrome-proc (p/process [(str checkout "/desktop/bin/chrome-unified")
                                                      (str "file://" chrome-profile "/play.html")]
                                                     {:extra-env cenv :out :discard :err :discard}))
                    pages (wait-for 20000 #(let [ts (cdp-get port "/json/list")]
                                             (when (some (fn [t] (str/starts-with? (str (:title t)) "UPLAY ")) ts) ts)))]
                (check! "isolated Chrome mapped in nested segel and started H.264 playback"
                        (some? pages)
                        (str (some #(when (str/starts-with? (str (:title %)) "UPLAY ") (:title %)) pages)))
                (Thread/sleep 1500)
                ;; Enable :smart-gaps true and verify solo Chrome gets [0 0 vw vh] radius 0!
                (nv/ctl sg '(do (swap! segel.main/wm assoc-in [:opts :smart-gaps] true)
                                (segel.main/resync!)))
                (Thread/sleep 400)
                (let [solved (nv/ctl sg '(:windows (segel.state/solve-active @segel.main/wm)))
                      cw (first solved)
                      pages2 (cdp-get port "/json/list")
                      play2 (first (filter #(str/starts-with? (str (:title %)) "UPLAY ") pages2))
                      frames (some-> (re-find #"UPLAY (\d+)" (str (:title play2))) second parse-long)
                      cpids (pids-matching chrome-profile)
                      gpu-pid (first (filter (fn [pid]
                                               (str/includes? (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))
                                                              "--type=gpu-process"))
                                             cpids))
                      gfd (when gpu-pid (fd-stats gpu-pid))
                      sfd2 (when segel-pid (fd-stats segel-pid))
                      c-shared (when (and gfd sfd2) (clojure.set/intersection (:dmabuf-inos gfd) (:dmabuf-inos sfd2)))]
                  (check! "solo Chrome under :smart-gaps fills output with radius 0 (scanout eligible)"
                          (and (= 1 (count solved)) (= 0 (:x cw)) (= 0 (:y cw)) (= 0 (:radius cw)))
                          (pr-str cw))
                  (check! "Chrome decoded H.264 frames via apple_avd (/dev/video*)"
                          (and frames (>= frames 10) (boolean (seq (:video-fds gfd))))
                          (str "frames=" frames " gpu=" (pr-str (select-keys gfd [:dmabuf-fds :video-fds]))))
                  (check! "Chrome GPU and nested segel share identical dmabuf kernel inodes"
                          (boolean (seq c-shared))
                          (str "shared-dmabufs=" (count c-shared)))))

              ;; 5. Switch back to workspace 1 -> brygga-panes must resume & allocate dmabuf cleanly!
              (nv/ctl sg '(segel.main/switch-workspace! 1))
              (let [st-res (wait-for 6000 #(let [x (panes-stats panes-sock)]
                                             (when (and x (re-find #"suspended=0" x) (re-find #"dmabuf=[1-9]" x)) x)))]
                (check! "switching back to ws 1 resumes brygga-panes with dmabuf buffers"
                        (some? st-res)
                        (str/replace (str (or st-res (panes-stats panes-sock))) "\n" " | "))))))
        (finally
          (kill-pids! (pids-matching chrome-profile))
          (when @hub (p/destroy-tree @hub))
          (kill-pids! (pids-matching root))
          (when @rex-srv (try (ts/stop! @rex-srv) (catch Exception _)))
          (when @segel (nv/stop! @segel))
          (p/sh "test-display" "--name" display "stop")
          (when-not keep?
            (fs/delete-tree chrome-profile)
            (fs/delete-tree root)))))))

(defn -main [& args]
  (let [keep? (some #{"--keep"} args)
        root (str (fs/create-temp-dir {:prefix "unified-mem-e2e-"}))]
    (run! root keep?)
    (let [failed (remove :ok @results)]
      (println (format "unified-mem-e2e: %d/%d passed" (- (count @results) (count failed)) (count @results)))
      (System/exit (if (empty? failed) 0 1)))))
