#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def opts (loop [[a b :as args] *command-line-args* m {}]
            (cond (empty? args) m
                  (= a "--features") (recur (drop 2 args) (assoc m :features b))
                  (= a "--keep") (recur (rest args) (assoc m :keep true))
                  (= a "--unit") (recur (rest args) (assoc m :unit true))
                  :else (throw (ex-info (str "unknown argument " a) {})))))

(def failures (atom 0))
(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when detail (str " - " detail))))
  ok)

(defn sh [& args] (apply p/sh args))

(load-file (str root "/desktop/bin/chrome-unified"))
(let [argv (command [] {:plan :ok})
      arg-str (str/join " " argv)]
  (check "chrome-unified passes --ozone-platform=wayland"
         (some #{"--ozone-platform=wayland"} argv))
  (check "chrome-unified enables AVD VA-API zero-copy decode by default"
         (and (str/includes? arg-str "AcceleratedVideoDecodeLinuxGL")
              (str/includes? arg-str "AcceleratedVideoDecodeLinuxZeroCopyGL")
              (str/includes? arg-str "VaapiIgnoreDriverChecks"))
         arg-str)
  (let [argv-off (command [] {:plan :ok :hwdec? false})
        off-str (str/join " " argv-off)]
    (check "CHROME_NO_HWDEC=1 omits AVD decode features"
           (not (str/includes? off-str "VaapiIgnoreDriverChecks"))
           off-str)))

;; Regression tests for stale Singleton* symlinks after segel restart / crash.
(let [dir (str (fs/create-temp-dir {:prefix "chrome-singleton-test-"}))
      mk-links! (fn [sock cookie]
                  (doseq [n ["SingletonSocket" "SingletonLock" "SingletonCookie"]]
                    (fs/delete-if-exists (str dir "/" n)))
                  (fs/create-sym-link (str dir "/SingletonSocket") sock)
                  (fs/create-sym-link (str dir "/SingletonLock") "asahi-guix-2")
                  (fs/create-sym-link (str dir "/SingletonCookie") cookie))]
  (try
    (mk-links! "/tmp/com.google.Chrome.stale/SingletonSocket" "111111")
    (check "clear-stale-singletons! leaves links intact when Chrome is running"
           (and (false? (clear-stale-singletons! dir true))
                (= ["/tmp/com.google.Chrome.stale/SingletonSocket" "111111"]
                   (singleton-state dir))))
    (check "clear-stale-singletons! leaves links intact when Chrome state is unknown"
           (and (false? (clear-stale-singletons! dir nil))
                (= ["/tmp/com.google.Chrome.stale/SingletonSocket" "111111"]
                   (singleton-state dir))))
    (let [prev (singleton-state dir)
          sleeper (p/process ["sleep" "5"])]
      (try
        (future
          (Thread/sleep 150)
          (mk-links! "/tmp/com.google.Chrome.fresh/SingletonSocket" "222222"))
        (let [t0 (System/currentTimeMillis)
              res (wait-for-singleton! sleeper 2000 {:profile-dir dir :prev-state prev})
              dt (- (System/currentTimeMillis) t0)]
          (check "wait-for-singleton! ignores unchanged stale SingletonSocket and waits for fresh targets"
                 (and (= :ready res) (>= dt 100))
                 (str "res=" res " dt=" dt "ms")))
        (finally (p/destroy sleeper))))
    (let [prev (singleton-state dir)
          handoff (p/process ["sh" "-c" "sleep 0.1"])]
      (check "wait-for-singleton! returns :exited when a warm handoff exits with unchanged socket"
             (= :exited (wait-for-singleton! handoff 2000 {:profile-dir dir :prev-state prev}))))
    (check "clear-stale-singletons! removes all three Singleton* symlinks on cold start"
           (and (true? (clear-stale-singletons! dir false))
                (nil? (singleton-state dir))
                (not (fs/exists? (str dir "/SingletonLock") {:nofollow-links true}))))
    (finally (fs/delete-tree dir))))

(when (:unit opts)
  (System/exit (if (zero? @failures) 0 1)))

(let [va (sh "vainfo" "--display" "drm")]
  (check "vainfo --display drm reports H264 + VP9 profiles"
         (and (zero? (:exit va))
              (str/includes? (:out va) "VAProfileH264")
              (str/includes? (:out va) "VAProfileVP9"))
         (first (filter #(str/includes? % "Driver version") (str/split-lines (str (:out va) "\n" (:err va)))))))

(def pid-self (.pid (java.lang.ProcessHandle/current)))
(def display (str "chrome-video-" pid-self))
(def home (System/getProperty "user.home"))
(def profile (str home "/.var/app/com.google.Chrome/chrome-video-e2e-" pid-self))
(def tmp (str (fs/create-temp-dir {:prefix "chrome-video-e2e-"})))

(defn td [& args] (apply sh "test-display" "--name" display args))
(defn display-env []
  (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))
                 (str/split-lines (:out (td "exec" "--" "env"))))))

(defn session-env []
  (into {} (System/getenv)))

(defn wait-for [pred ms]
  (loop [left ms]
    (let [v (pred)]
      (cond v v
            (pos? left) (do (Thread/sleep 250) (recur (- left 250)))
            :else nil))))

(defn test-chrome-pids []
  (let [all (for [f (.listFiles (io/file "/proc"))
                  :when (re-matches #"\d+" (.getName f))
                  :let [pid (parse-long (.getName f))
                        cmd (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))
                        stat (try (slurp (str "/proc/" pid "/stat")) (catch Exception _ ""))
                        ppid (some-> (re-find #"\) \S+ (\d+)" stat) second parse-long)]]
              {:pid pid :ppid ppid :cmd cmd})
        roots (set (map :pid (filter #(str/includes? (:cmd %) profile) all)))]
    (loop [seen roots]
      (let [kids (set (map :pid (filter #(contains? seen (:ppid %)) all)))
            nxt (into seen kids)]
        (if (= nxt seen) seen (recur nxt))))))

(defn stop-test-chrome! []
  (let [pids (test-chrome-pids)]
    (when (seq pids)
      (doseq [pid pids] (try (sh "kill" "-TERM" (str pid)) (catch Exception _)))
      (wait-for #(empty? (test-chrome-pids)) 10000)
      (doseq [pid (test-chrome-pids)] (try (sh "kill" "-KILL" (str pid)) (catch Exception _))))))

(defn cdp-get [port path]
  (try
    (let [r (sh "curl" "-sS" "--max-time" "2" (str "http://127.0.0.1:" port path))]
      (when (zero? (:exit r)) (json/parse-string (:out r) true)))
    (catch Exception _ nil)))

(defn cdp-media-decoder [ws-url]
  (let [props (atom {})
        buf (StringBuilder.)
        listener (reify java.net.http.WebSocket$Listener
                   (onOpen [_ ws] (.request ws 1))
                   (onText [_ ws data last?]
                     (.append buf data)
                     (when last?
                       (let [m (json/parse-string (str buf) true)]
                         (.setLength buf 0)
                         (when (= "Media.playerPropertiesChanged" (:method m))
                           (doseq [{:keys [name value]} (get-in m [:params :properties])]
                             (swap! props assoc name value)))))
                     (.request ws 1)
                     nil)
                   (onClose [_ _ _ _] nil)
                   (onError [_ _ _] nil))
        ws (.join (.buildAsync (.newWebSocketBuilder (java.net.http.HttpClient/newHttpClient))
                               (java.net.URI. ws-url) listener))]
    (.join (.sendText ws (json/generate-string {:id 1 :method "Media.enable" :params {}}) true))
    (let [decoder (wait-for #(get @props "kVideoDecoderName") 5000)]
      (.abort ws)
      decoder)))

(defn free-port []
  (with-open [s (java.net.ServerSocket. 0)]
    (.getLocalPort s)))

(defn pid-dmabuf-info [pid]
  (let [fds (try (.listFiles (io/file (str "/proc/" pid "/fd"))) (catch Exception _ nil))]
    (reduce (fn [acc fd]
              (let [link (try (str (java.nio.file.Files/readSymbolicLink (.toPath fd))) (catch Exception _ ""))]
                (cond
                  (str/includes? link "dmabuf") (update acc :dmabufs inc)
                  (str/includes? link "/dev/video") (update acc :video-fds conj link)
                  :else acc)))
            {:dmabufs 0 :video-fds []}
            (or fds []))))

(fs/create-dirs profile)
(def clip (str profile "/clip.mp4"))
(def html (str profile "/play.html"))
(def port (free-port))

(defn ffmpeg-cmd [& args]
  (if (fs/which "ffmpeg")
    (apply sh "ffmpeg" args)
    (apply sh "guix" "shell" "ffmpeg" "--" "ffmpeg" args)))

(try
  (let [ff (ffmpeg-cmd "-y" "-f" "lavfi" "-i" "testsrc2=size=640x360:rate=30:duration=4"
                       "-c:v" "libx264" "-profile:v" "high" "-pix_fmt" "yuv420p" "-movflags" "+faststart" clip)]
    (when-not (zero? (:exit ff))
      (throw (ex-info (str "ffmpeg failed: " (:err ff)) {}))))

  (spit html
        (str "<!doctype html><html><body>"
             "<video id=v autoplay loop muted playsinline width=640 height=360 src=\"clip.mp4\"></video>"
             "<pre id=out></pre>"
             "<script>"
             "const v = document.getElementById('v');"
             "setInterval(() => {"
             "  const q = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality() : {};"
             "  document.title = 'PLAY ' + (q.totalVideoFrames||0) + ' ' + v.currentTime.toFixed(2);"
             "}, 200);"
             "</script></body></html>"))

  (when-not (zero? (:exit (td "--size" "1280x800" "start")))
    (throw (ex-info "test-display failed to start" {})))
  (let [denv (display-env)
        extra-args (str "--user-data-dir=" profile
                        " --remote-debugging-port=" port
                        " --no-first-run --no-default-browser-check --disable-sync"
                        " --autoplay-policy=no-user-gesture-required"
                        (when (:features opts) (str " --enable-features=" (:features opts))))
        env (-> (session-env)
                (dissoc "DISPLAY" "SEGEL_SOCKET" "SEGEL_LISTEN_SOCKET" "SWAYSOCK")
                (merge (select-keys denv ["WAYLAND_DISPLAY" "XDG_SESSION_TYPE"]))
                (assoc "CHROME_UNIFIED_ARGS" extra-args
                       "XDG_STATE_HOME" (str tmp "/state")))
        _proc (p/process [(str root "/desktop/bin/chrome-unified") (str "file://" html)]
                         {:extra-env env :out :discard :err :discard})
        pages (wait-for #(let [ts (cdp-get port "/json/list")]
                           (when (some (fn [t] (str/starts-with? (str (:title t)) "PLAY ")) ts) ts))
                        20000)
        play-page (first (filter #(str/starts-with? (str (:title %)) "PLAY ") pages))]
    (check "isolated Chrome started and played H.264 test clip" (some? play-page) (str (:title play-page)))
    (Thread/sleep 2000)
    (let [pages2 (cdp-get port "/json/list")
          play2 (first (filter #(str/starts-with? (str (:title %)) "PLAY ") pages2))
          frames (some-> (re-find #"PLAY (\d+)" (str (:title play2))) second parse-long)
          pids (test-chrome-pids)
          gpu-pid (first (filter (fn [pid]
                                   (let [cmd (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))]
                                     (str/includes? cmd "--type=gpu-process")))
                                 pids))
          gpu-info (when gpu-pid (pid-dmabuf-info gpu-pid))
          gpu-cmd (when gpu-pid (str/replace (slurp (str "/proc/" gpu-pid "/cmdline")) "\u0000" " "))]
      (check "video decoded multiple frames without stall" (and frames (>= frames 10)) (str "frames=" frames " title=" (:title play2)))
      (let [decoder (some-> (:webSocketDebuggerUrl play2) cdp-media-decoder)]
        (check "Chrome picked VaapiVideoDecoder (AVD), not a software decoder"
               (= "VaapiVideoDecoder" decoder) (str "kVideoDecoderName=" decoder)))
      (check "Chrome GPU process stayed alive with AVD zero-copy flags"
             (and (some? gpu-pid) (str/includes? (str gpu-cmd) "AcceleratedVideoDecodeLinuxZeroCopyGL"))
             (str "gpu-pid=" gpu-pid))
      (check "Chrome GPU process holds dma-bufs and opened apple_avd (/dev/video*)"
             (and (pos? (:dmabufs gpu-info 0)) (boolean (seq (:video-fds gpu-info))))
             (pr-str gpu-info))
      (println "INFO gpu-process fd summary:" (pr-str gpu-info))))
  (finally
    (stop-test-chrome!)
    (td "stop")
    (when-not (:keep opts)
      (fs/delete-tree profile)
      (fs/delete-tree tmp))))

(System/exit (if (zero? @failures) 0 1))
