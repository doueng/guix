#!/usr/bin/env snabb
;; yt-play end to end (T489), never on your Chrome or segel:
;;
;; segel  a nested segel in its own test-display, your segel config (the
;;        yt-player rule), an mpv standing in for Chrome (app id google-chrome)
;;        and yt-play's mpv on ~/.cache/avd-bench/vp9-1080p.webm: the player
;;        tiles beside "Chrome" on its workspace with glass off, decodes on the
;;        AVD (hwdec vaapi) into dmabuf-wayland, a second open reuses it, the
;;        fullscreen and split round trip, split-65 and back, and quitting
;;        gives "Chrome" its width back. segel's :video-plane counter is read in
;;        split and in fullscreen (a segel without T477 has none: SKIP).
;; chrome a headless flatpak Chrome with its own profile and DevTools pipe on a
;;        fake YouTube (a local server, taken for YouTube in-process): from-chrome's
;;        plan and pause on a watch page, the hovered link on a feed page, and the
;;        history sync back into the watch tab.
;;
;;   snabb desktop/build/yt-play/e2e.bb [segel|chrome]... [--shots DIR]   (both by default;
;;                                         DIR gets the split and fullscreen screens)
;;
;; SEGEL_BIN picks the segel (T477's for the plane counter); YT_PLAY_MPV the mpv.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[org.httpkit.server :as httpkit])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(classpath/add-classpath (str root "/desktop/build/brygga/test"))
(require '[chrome-devtools :as devtools]
         '[segel-ipc :as segel]
         '[brygga.nested-segel :as nested])
(load-file (str root "/desktop/bin/yt-play"))
(alias 'y 'yt-play)

(def shots (second (drop-while #(not= "--shots" %) *command-line-args*)))
(def parts (set (or (seq (remove #{"--shots" shots} *command-line-args*)) ["segel" "chrome"])))
(def home (System/getProperty "user.home"))
(def clip (str home "/.cache/avd-bench/vp9-1080p.webm"))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when detail (str " - " detail))))
  ok)

(defn skip [name why] (println (str "SKIP " name " - " why)))

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(def mpv
  (let [m (or (not-empty (System/getenv "YT_PLAY_MPV")) (some-> (fs/which "mpv") str)
              (str/trim (:out (p/sh "guix" "build" "mpv"))))]
    (if (str/ends-with? m "/bin/mpv") m (str m "/bin/mpv"))))

(defn near? [a b tol] (< (Math/abs (- (double a) (double b))) tol))

;; ------------------------------------------------------------------ segel

(defn segel-part []
  (let [tmp (str (fs/create-temp-dir {:prefix "yt-e2e-"}))
        display (str "yt-e2e-" pid)
        _ (p/sh "test-display" "--name" display "start")
        v (nested/start! tmp display (str root "/desktop/configs/segel")
                         {"HOME" home "SEGEL_NO_AUTOSTART" "1"})
        yenv (merge (nested/env v true)
                    {"YT_PLAY_MPV" mpv "YT_PLAY_SOCKET" (str tmp "/mpv.sock") "YT_PLAY_STATE" (str tmp "/state")
                     "YT_PLAY_DATA" (str tmp "/data") "XDG_STATE_HOME" (str tmp "/xdg-state")
                     "CHROME_DEVTOOLS_DIR" (str tmp "/no-chrome")})
        run (fn [& args]
              (apply p/sh {:continue true}
                    (concat ["test-display" "--name" display "exec" "--" "env"]
                            (for [[k val] yenv] (str k "=" val))
                            args)))
        yt (fn [& args] (apply run (str root "/desktop/bin/yt-play") args))
        shot! (fn [nm] (when shots (fs/create-dirs shots) (run "grim" (str shots "/" nm ".png"))))
        ctl (fn [form] (nested/ctl v form))
        clients (fn [] (json/parse-string (str (ctl [:hyprctl "clients"])) true))
        by-class (fn [c] (filter #(= c (:class %)) (clients)))
        player (fn [] (first (by-class "dev.engstrand.YtPlayer")))
        chrome (fn [] (first (by-class "google-chrome")))
        width (fn [c] (first (:size c)))
        out-w (fn [] (let [m (first (json/parse-string (str (ctl [:hyprctl "monitors"])) true))]
                       (long (/ (:width m) (or (:scale m) 1)))))
        status (fn [] (edn/read-string (:out (yt "status"))))
        halves? (fn [] (let [p (player) c (chrome)]
                         (and (< (first (:at c)) (first (:at p))) (near? (width p) (width c) 40))))
        planes (fn [] (ctl '(:video-plane (segel.main/perf))))
        stand-in (p/process {:out (str tmp "/chrome.log") :err :out}
                            "test-display" "--name" display "exec" "--" "env"
                            (str "WAYLAND_DISPLAY=" (:wayland v)) mpv "--no-config" "--wayland-app-id=google-chrome"
                            "--idle=yes" "--force-window=yes" (str "--input-ipc-server=" tmp "/chrome.sock"))]
    (try
      (check "the Chrome stand-in maps" (wait-for 15000 chrome))
      (ctl (list 'segel.main/focus! (segel/id (:address (chrome)))))
      (yt "open" clip "--start" "1")
      (check "yt-play opens one player window" (wait-for 15000 #(= 1 (count (by-class "dev.engstrand.YtPlayer")))))
      (check "it opens on Chrome's workspace" (= (get-in (player) [:workspace :id]) (get-in (chrome) [:workspace :id]))
             (pr-str [(:workspace (player)) (:workspace (chrome))]))
      (check "split by default: Chrome left, the player right, half each" (wait-for 5000 halves?)
             (pr-str {:chrome (select-keys (chrome) [:at :size]) :player (select-keys (player) [:at :size]) :out (out-w)}))
      (Thread/sleep 1500)
      (shot! "split")
      (let [rule (ctl '(segel.state/match-rule (:rules @segel.main/wm) {:class "dev.engstrand.YtPlayer"}))]
        (check "segel's rules give the player no glass" (false? (:glass rule)) (pr-str rule)))
      (let [s (wait-for 10000 #(let [s (status)] (when (= "vaapi" (:hwdec s)) s)))]
        (check "it decodes VP9 on the AVD (hwdec vaapi)" (and (= "vaapi" (:hwdec s)) (= "vp9" (:codec s))) (pr-str s))
        (check "into dmabuf-wayland" (= "dmabuf-wayland" (:vo s)) (pr-str (:vo s))))
      ;; T477's gpu.zig findVideo offers a video to a plane on a DRM output only;
      ;; a nested segel draws into a Wayland window, so the counter stays put here.
      ;; yt-play status shows it on the display, where measure.bb counts it.
      (skip "split: the overlay plane" (str "a nested segel has no DRM planes; :video-plane " (pr-str (planes))))
      (let [before (:pid (status))]
        (yt "open" clip "--start" "3")
        (Thread/sleep 1000)
        (check "a second open reuses the window" (= 1 (count (by-class "dev.engstrand.YtPlayer"))))
        (check "and the process" (and before (= before (:pid (status)))) (pr-str [before (:pid (status))])))
      (yt "toggle-fullscreen")
      (check "fullscreen: the player covers the output"
             (wait-for 5000 #(>= (width (player)) (- (out-w) 2)))
             (pr-str (select-keys (player) [:at :size :fullscreen])))
      (Thread/sleep 1000)
      (shot! "fullscreen")
      (skip "fullscreen: the overlay plane" (str "a nested segel has no DRM planes; :video-plane " (pr-str (planes))))
      (yt "toggle-fullscreen")
      (check "and back to the split" (wait-for 5000 halves?) (pr-str (select-keys (player) [:size])))
      (yt "layout" "split-65")
      (check "split-65: the player takes 65 %"
             (wait-for 5000 #(near? (/ (double (width (player))) (out-w)) 0.65 0.04))
             (pr-str [(width (player)) (out-w)]))
      (Thread/sleep 1000)
      (shot! "split-65")
      (yt "layout" "toggle")
      (check "toggle: back to halves" (wait-for 5000 halves?))
      (yt "layout" "split-65")
      (yt "stop")
      (check "stop: the player goes" (wait-for 10000 #(empty? (by-class "dev.engstrand.YtPlayer"))))
      (check "and Chrome gets the whole width back, the workspace its own layout"
             (wait-for 8000 #(and (>= (width (chrome)) (- (out-w) 40))
                                  (nil? (ctl (list 'get-in '@segel.main/wm [:ws-trees (get-in (chrome) [:workspace :id])])))))
             (pr-str {:chrome (select-keys (chrome) [:at :size]) :trees (ctl '(:ws-trees @segel.main/wm))
                      :layout (try (slurp (str tmp "/state/layout.edn")) (catch Exception _ :none))}))
      (check "mpv's unload reached yt-play with its position"
             (wait-for 5000 #(:pos (edn/read-string (slurp (str tmp "/state/unloaded.edn")))))
             (try (slurp (str tmp "/state/unloaded.edn")) (catch Exception e (str e))))
      (finally
        (p/destroy-tree stand-in)
        (nested/stop! v)
        (p/sh "test-display" "--name" display "stop")
        (fs/delete-tree tmp)))))

;; ------------------------------------------------------------------ chrome

(def watch-html
  "<!doctype html><title>Clip - YouTube</title>
<div id=movie_player><video class=html5-main-video muted autoplay loop></video></div>
<script>
const v = document.querySelector('video'), p = document.getElementById('movie_player');
// A blob, so the video seeks whatever the server says about ranges.
fetch('/clip.webm').then(r => r.blob()).then(b => { v.src = URL.createObjectURL(b); v.play(); });
let muted = false;
Object.assign(p, {seekTo: (s) => { v.currentTime = s; }, playVideo: () => v.play(), pauseVideo: () => v.pause(),
  mute: () => { muted = true; }, unMute: () => { muted = false; }, isMuted: () => muted});
window.state = () => ({t: v.currentTime, paused: v.paused, muted: muted});
</script>")

(def feed-html
  "<!doctype html><title>Subscriptions - YouTube</title>
<a id=one href=/watch?v=BBBBBBBBBBB style='display:block;width:400px;height:200px'><span>a thumbnail</span></a>")

(defn own-pids
  "The processes whose command line names DIR: the test Chrome's, never yours."
  [dir]
  (filter #(str/includes? (str/join " " (.orElse (.arguments (.info %)) (into-array String []))) dir)
          (iterator-seq (.iterator (java.lang.ProcessHandle/allProcesses)))))

(defn chrome-part []
  (let [tmp (str home "/.var/app/com.google.Chrome/yt-e2e-" pid)
        profile (str tmp "/profile")
        pipe (str (fs/create-temp-dir {:prefix "yt-e2e-pipe-"}))
        state (str tmp "/state")
        _ (do (fs/create-dirs profile) (devtools/prepare! pipe))
        html (fn [body] {:status 200 :headers {"Content-Type" "text/html"} :body body})
        stop-server (httpkit/run-server (fn [{:keys [uri]}]
                                          (case uri
                                            "/watch" (html watch-html)
                                            "/feed" (html feed-html)
                                            "/clip.webm" {:status 200 :headers {"Content-Type" "video/webm"} :body (fs/file clip)}
                                            {:status 404 :body ""}))
                                        {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        origin (str "http://127.0.0.1:" (httpkit/server-port stop-server))
        chrome (p/process (devtools/wrap ["flatpak" "run" "com.google.Chrome" "--headless=new" (str "--user-data-dir=" profile)
                                          "--no-first-run" "--no-default-browser-check" "--disable-sync"
                                          "--remote-debugging-pipe" "--autoplay-policy=no-user-gesture-required"
                                          (str origin "/watch?v=AAAAAAAAAAA&t=4")] pipe)
                          {:out :string :err :string})
        call (fn [m params & opts] (apply devtools/call! pipe m params opts))
        page (fn [part] (first (filter #(and (= "page" (:type %)) (str/includes? (:url %) part))
                                       (get-in (call "Target.getTargets" {}) [:result :targetInfos]))))
        sync! (fn [pos dur] (y/unloaded! "https://www.youtube.com/watch?v=AAAAAAAAAAA" pos dur))]
    (try
      (with-redefs [y/devtools-dir (constantly pipe)
                    y/youtube-hosts (constantly #{"127.0.0.1" "www.youtube.com"})
                    y/state-dir (constantly state)]
        (check "the test Chrome answers on its own pipe" (wait-for 30000 #(call "Browser.getVersion" {} :timeout-ms 3000)))
        (check "the fake watch page plays"
               (wait-for 20000 #(when-let [t (page "/watch")] (pos? (:t (y/eval-in! (:targetId t) "state()"))))))
        (let [w (page "/watch")
              tid (:targetId w)
              pl (edn/read-string (with-out-str (y/from-chrome! {:dry-run true})))]
          (check "from-chrome --dry-run: the watch tab's video, canonical, at the page's time, to sync back"
                 (and (= "https://www.youtube.com/watch?v=AAAAAAAAAAA" (:url pl)) (= tid (:target pl))
                      (number? (:start pl)) (pos? (:start pl)))
                 (pr-str pl))
          (check "a dry run leaves the video playing" (false? (:paused (y/eval-in! tid "state()"))))
          (let [{:keys [t]} (y/eval-in! tid (y/take-js true))]
            (check "taking it pauses the tab and says where it was"
                   (and (number? t) (pos? t) (:paused (y/eval-in! tid "state()"))) (pr-str t)))
          (y/write-state! "tabs.edn" {"AAAAAAAAAAA" {:target tid}})
          (let [r (sync! "7.500" "20.000") s (y/eval-in! tid "state()")]
            (check "history: mpv's position goes back into the paused watch tab"
                   (and (= "synced" r) (<= 7.4 (:t s) 10.5) (:paused s) (false? (:muted s))) (pr-str [r s])))
          (let [r (sync! "19.500" "20.000") s (y/eval-in! tid "state()")]
            (check "history: past 95 % it plays the tab's end, so YouTube counts it watched"
                   (and (= "watched" r) (>= (:t s) 16.9) (:paused s)) (pr-str [r s])))
          (check "history: a video with no watch tab is left alone"
                 (nil? (y/unloaded! "https://www.youtube.com/watch?v=CCCCCCCCCCC" "5" "20"))))
        (call "Target.createTarget" {:url (str origin "/feed")})
        (let [f (wait-for 15000 #(page "/feed"))
              _ (wait-for 10000 #(= "complete" (y/eval-in! (:targetId f) "document.readyState")))
              sid (get-in (call "Target.attachToTarget" {:targetId (:targetId f) :flatten true}) [:result :sessionId])
              _ (call "Input.dispatchMouseEvent" {:type "mouseMoved" :x 100 :y 50} :session sid)
              probe (merge f (y/eval-in! (:targetId f) y/probe-js))
              pl (y/plan probe nil)]
          (check "a feed page: the hovered video, nothing to sync back to"
                 (= {:url "https://www.youtube.com/watch?v=BBBBBBBBBBB" :start nil :id "BBBBBBBBBBB"} pl)
                 (pr-str [(:hovered probe) pl]))))
      (finally
        (doseq [ph (own-pids profile)] (.destroy ph))
        (p/destroy-tree chrome)
        (httpkit/server-stop! stop-server)
        (Thread/sleep 500)
        (fs/delete-tree tmp)
        (fs/delete-tree pipe)))))

(when (parts "segel")
  (if (fs/exists? clip) (segel-part) (check (str clip " exists (the AVD bench clip)") false)))
(when (parts "chrome") (chrome-part))
(println (if (zero? @failures) "yt-play e2e: all passed" (str "yt-play e2e: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
