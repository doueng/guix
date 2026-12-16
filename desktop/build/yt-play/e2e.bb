#!/usr/bin/env snabb
;; The YouTube workspace end to end (T489), never on your Chrome, segel, hub or
;; speakers: every mpv runs with --ao=null, every Chrome with --mute-audio, and
;; the videos are local clips (~/.cache/avd-bench/vp9-1080p.webm).
;;
;; workspace  a nested segel in its own test-display with your segel config.
;;            A stand-in browser (an mpv with the YouTube app's app id, holding
;;            the browser's FIFOs as Chrome would) stands for the real one, which
;;            needs the network. yt-play workspace starts it and an idle mpv,
;;            both land on workspace 5, the browser a third on the left and mpv
;;            two thirds on the right, both without glass; yt-play send plays a
;;            video in that mpv (same process and window) on the AVD (hwdec
;;            vaapi) into dmabuf-wayland, the next one replaces it and the first
;;            keeps its place (watch later), a page with no video plays nothing,
;;            a second workspace starts nothing new, and once mpv quits a send
;;            starts it again in its place.
;; chain      the same segel, a test hub (ext-reload serve on its own port and
;;            helper dir) and a headless, muted Chrome of its own with vimium-cljs
;;            and youtube-quiet loaded over its DevTools pipe. On a watch page M
;;            plays the page's video in mpv from the page's time; on a feed page M
;;            plays the hovered link; gm then a hint plays the hinted link.
;;            vimium-cljs's hubPort points it at the test hub.
;;
;;   snabb desktop/build/yt-play/e2e.bb [workspace|chain]... [--shots DIR]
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

(def shots (second (drop-while #(not= "--shots" %) *command-line-args*)))
(def parts (set (or (seq (remove #{"--shots" shots} *command-line-args*)) ["workspace" "chain"])))
(def home (System/getProperty "user.home"))
(def clip (str home "/.cache/avd-bench/vp9-1080p.webm"))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def failures (atom 0))
(def browser-class "chrome-www.youtube.com__-Default")
(def player-class "dev.engstrand.YtPlayer")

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

(defn script! [path body]
  (spit path (str "#!/usr/bin/env bash\n" body "\n"))
  (fs/set-posix-file-permissions path "rwxr-xr-x")
  path)

(def watch-html
  "<!doctype html><meta name=vimium-cljs-test><title>Clip - YouTube</title>
<video id=v class=html5-main-video autoplay muted width=320 height=180></video>
<script>
const c = document.createElement('canvas'); c.width = 64; c.height = 36;
const g = c.getContext('2d'); let n = 0;
setInterval(() => { g.fillStyle = n++ % 2 ? '#f00' : '#00f'; g.fillRect(0, 0, 64, 36); }, 40);
document.getElementById('v').srcObject = c.captureStream(25);
</script>")

(def feed-html
  "<!doctype html><html data-yt-quiet=on><meta name=vimium-cljs-test><title>Subscriptions - YouTube</title>
<body style='height:4000px;margin:0'>
<a id=one href=/watch?v=BBBBBBBBBBB style='display:block;width:400px;height:150px'>a thumbnail</a>
<a id=two href=/watch?v=CCCCCCCCCCC style='display:block;width:400px;height:150px'>another</a>
<a href=/feed/history>History</a>
<input id=search type=text style='display:block;margin:20px'>
</body></html>")

(def section-html
  (fn [title]
    (str "<!doctype html><html data-yt-quiet=on><meta name=vimium-cljs-test><title>" title " - YouTube</title><body><h1>" title "</h1></body></html>")))

(defn serve!
  "The fake YouTube pages, on 127.0.0.1, which YT_PLAY_HOSTS makes YouTube."
  []
  (let [html (fn [body] {:status 200 :headers {"Content-Type" "text/html"} :body body})
        s (httpkit/run-server (fn [{:keys [uri query-string]}]
                                (cond (= uri "/watch") (html watch-html)
                                      (= uri "/feed") (html feed-html)
                                      (= uri "/") (html (section-html "Home"))
                                      (= uri "/feed/history") (html (section-html "History"))
                                      (and (= uri "/playlist") (= query-string "list=WL")) (html (section-html "Watch later"))
                                      :else {:status 404 :body ""}))
                              {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    {:stop #(httpkit/server-stop! s) :origin (str "http://127.0.0.1:" (httpkit/server-port s))}))

(defn own-pids
  "The processes whose command line names DIR: this test's, never yours."
  [dir]
  (filter #(str/includes? (str/join " " (.orElse (.arguments (.info %)) (into-array String []))) dir)
          (iterator-seq (.iterator (java.lang.ProcessHandle/allProcesses)))))

;; ------------------------------------------------------------------ setup

(let [tmp (str (fs/create-temp-dir {:prefix "yt-e2e-"}))
      display (str "yt-e2e-" pid)
      _ (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
      v (nested/start! tmp display (str root "/desktop/configs/segel") {"HOME" home "SEGEL_NO_AUTOSTART" "1"
                                                                        "YT_PLAY_BIN" (str root "/desktop/bin/yt-play")})
      vkbd-bin (or (not-empty (System/getenv "VKBD")) (str home "/projects/segel/build/vkbd_hold"))
      vkbd (when (fs/executable? vkbd-bin)
             (let [proc (p/process [vkbd-bin] {:extra-env (nested/env v true) :in :pipe :out :pipe :err :inherit})
                   rd (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))]
               (when (= "ready" (.readLine rd)) proc)))
      {:keys [origin stop]} (serve!)
      ;; What yt-play's watch URL for a video becomes here: the clip, under the video's id.
      vids (str tmp "/v")
      _ (do (fs/create-dirs vids)
            (doseq [id ["AAAAAAAAAAA" "BBBBBBBBBBB" "CCCCCCCCCCC" "DDDDDDDDDDD"]]
              (fs/create-sym-link (str vids "/" id ".webm") clip)))
      quiet-mpv (script! (str tmp "/mpv") (str "exec " mpv " --ao=null --mute=yes \"$@\""))
      bpipe (str tmp "/browser-pipe")
      stand-in (script! (str tmp "/browser")
                        (str "d=" bpipe "; mkdir -p $d; rm -f $d/in $d/out; mkfifo -m 600 $d/in $d/out\n"
                             "setsid -f " quiet-mpv " --no-config --wayland-app-id=" browser-class
                             " --idle=yes --force-window=yes --title=YouTube 3<>$d/in 4<>$d/out </dev/null >/dev/null 2>&1"))
      yenv (merge (nested/env v true)
                  {"YT_PLAY_MPV" quiet-mpv "YT_PLAY_SOCKET" (str tmp "/mpv.sock") "YT_PLAY_STATE" (str tmp "/state")
                   "YT_PLAY_DATA" (str tmp "/data") "XDG_STATE_HOME" (str tmp "/xdg-state")
                   "YT_PLAY_CHROME" stand-in "YT_PLAY_BROWSER_PIPE" bpipe
                   "YT_PLAY_WATCH_URL" (str vids "/%s.webm") "YT_PLAY_HOSTS" "127.0.0.1"})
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
      player (fn [] (first (by-class player-class)))
      browser (fn [] (first (by-class browser-class)))
      ws (fn [c] (get-in c [:workspace :id]))
      width (fn [c] (first (:size c)))
      out-w (fn [] (let [m (first (json/parse-string (str (ctl [:hyprctl "monitors"])) true))]
                     (long (/ (:width m) (or (:scale m) 1)))))
      status (fn [] (edn/read-string (:out (yt "status"))))
      split? (fn [] (let [p (player) b (browser)]
                      (when (and p b (< (first (:at b)) (first (:at p))))
                        (near? (/ (double (width b)) (+ (width b) (width p))) (/ 1.0 3) 0.02))))
      playing (fn [id] (wait-for 15000 #(let [s (status)] (when (and (str/includes? (str (:path s)) (str "/v/" id)) (number? (:time s))) s))))]
  (try
    ;; ---------------------------------------------------------------- workspace
    ;; Cmd+O shows workspace 5, then runs yt-play workspace (your installed one, so here by hand).
    (let [label (ctl '(some #(when (= "SUPER+O" (:chord %)) (:label %)) (:bindings @segel.main/keyreg)))]
      (check "Cmd+O is bound to the YouTube workspace" (= "Workspace 5 (YouTube)" label) (pr-str label)))
    (ctl '(segel.main/switch-workspace! 5))
    (when (parts "workspace")
      (yt "workspace")
      (check "yt-play workspace starts the browser and an idle player"
             (wait-for 30000 #(and (browser) (player))) (pr-str (map :class (clients))))
      (check "both on workspace 5" (wait-for 5000 #(= [5 5] [(ws (browser)) (ws (player))]))
             (pr-str [(:workspace (browser)) (:workspace (player))]))
      (check "the browser a third on the left, mpv two thirds on the right" (wait-for 5000 split?)
             (pr-str {:browser (select-keys (browser) [:at :size]) :player (select-keys (player) [:at :size]) :out (out-w)}))
      (doseq [c [browser-class player-class]]
        (let [rule (ctl (list 'segel.state/match-rule '(:rules @segel.main/wm) {:class c}))]
          (check (str c ": segel's rule puts it on 5 without glass") (and (false? (:glass rule)) (= 5 (:workspace rule))) (pr-str rule))))
      (check "the player waits idle" (let [s (status)] (and s (nil? (:path s)))) (pr-str (status)))
      (Thread/sleep 1000)
      (shot! "workspace-empty")
      (let [idle-pid (:pid (status))
            r (yt "send" "https://www.youtube.com/watch?v=AAAAAAAAAAA" "--start" "3")
            s (playing "AAAAAAAAAAA")]
        (check "send plays the video in that mpv, its window and process" (and s (= idle-pid (:pid s))) (pr-str [idle-pid s (:out r) (:err r)]))
        (check "from the time sent" (and s (>= (:time s) 2.9)) (pr-str (:time s)))
        ;; Unified YouTube workspace keys from mpv: Space pauses, l/h seek, f/j/k/u/d jump to browser.
        (let [routes (ctl '(mapv (fn [r] [(:class r) (:mods r) (:keycode r)]) (:app-routes @segel.main/keyreg)))
              has-route? (fn [cls mods code] (some #{[cls mods code]} routes))]
          (check "segel routes f/j/k/u/d and Ctrl+H/R/W on mpv and Ctrl+H/R/W on YouTube browser"
                 (and (every? #(has-route? player-class 0 %) [33 36 37 22 32])
                      (every? #(has-route? player-class 2 %) [35 19 17])
                      (every? #(has-route? browser-class 2 %) [35 19 17]))
                 (pr-str routes)))
        (let [focus-win! (fn [c] (ctl (list 'segel.main/focus! (segel/id (:address c)))))
              tap! (fn [mods code]
                     (ctl (list 'segel.core/inject-key! mods code true))
                     (ctl (list 'segel.core/inject-key! mods code false)))]
          (focus-win! (player))
          (wait-for 3000 #(= (segel/id (:address (player))) (ctl '(segel.main/focused))))
          (if vkbd
            (do
              (tap! 0 57) ; SPACE -> pause mpv
              (check "in mpv, Space pauses playback" (wait-for 3000 #(true? (:paused (status)))) (pr-str (status)))
              ;; Test l/h seeks while paused so playback drift cannot mask them.
              (let [t0 (:time (status))]
                (tap! 0 38) ; l -> seek +10
                (check "in mpv, l scrubs forward" (wait-for 3000 #(> (:time (status)) (+ t0 7.0))) (pr-str [t0 (:time (status))]))
                (let [t1 (:time (status))]
                  (tap! 0 35) ; h -> seek -10
                  (check "in mpv, h scrubs backward" (wait-for 3000 #(< (:time (status)) (- t1 7.0))) (pr-str [t1 (:time (status))]))))
              (tap! 0 57) ; SPACE -> resume mpv
              (check "in mpv, Space resumes playback" (wait-for 3000 #(false? (:paused (status)))) (pr-str (status))))
            (skip "in mpv, Space/h/l key input" (str "no " vkbd-bin)))
          (doseq [[nm code] [["f" 33] ["j" 36] ["k" 37] ["u" 22] ["d" 32]]]
            (focus-win! (player))
            (wait-for 2000 #(= (segel/id (:address (player))) (ctl '(segel.main/focused))))
            (tap! 0 code)
            (check (str "in mpv, " nm " focuses the YouTube browser")
                   (wait-for 2000 #(= (segel/id (:address (browser))) (ctl '(segel.main/focused))))
                   (pr-str [(ctl '(segel.main/focused)) (segel/id (:address (browser)))]))))
        (let [s (wait-for 10000 #(let [s (status)] (when (= "vaapi" (:hwdec s)) s)))]
          (check "on the AVD (hwdec vaapi), into dmabuf-wayland" (and (= "vaapi" (:hwdec s)) (= "vp9" (:codec s)) (= "dmabuf-wayland" (:vo s))) (pr-str s)))
        (skip "the overlay plane" (str "a nested segel has no DRM planes; :video-plane " (pr-str (ctl '(:video-plane (segel.main/perf))))))
        (check "the layout holds with a video" (split?))
        (Thread/sleep 1500)
        (shot! "workspace-playing")
        (Thread/sleep 1500)
        (let [r (yt "send" "https://www.youtube.com/feed/subscriptions" "--hovered" "https://www.youtube.com/watch?v=BBBBBBBBBBB")
              s (playing "BBBBBBBBBBB")]
          (check "a feed page with a hovered link: that video replaces the first, same process" (and s (= idle-pid (:pid s))) (pr-str [(:out r) s]))
          (check "one player window still" (= 1 (count (by-class player-class)))))
        (check "the first video keeps its place for next time (mpv's watch later)"
               (wait-for 5000 #(seq (fs/list-dir (str tmp "/xdg-state/mpv/watch_later"))))
               (pr-str (try (map str (fs/list-dir (str tmp "/xdg-state/mpv"))) (catch Exception e (str e)))))
        (let [r (yt "send" "https://www.youtube.com/feed/subscriptions")]
          (check "a page with no video plays nothing and says so"
                 (and (= 1 (:exit r)) (str/includes? (:out r) "Not a video") (str/includes? (str (:path (status))) "BBBBBBBBBBB"))
                 (pr-str [(:exit r) (:out r)]))))
      (yt "workspace")
      (Thread/sleep 1500)
      (check "a second workspace starts nothing new" (= [1 1] [(count (by-class browser-class)) (count (by-class player-class))]))
      (yt "stop")
      (check "stop: mpv goes, the browser takes the workspace"
             (wait-for 10000 #(and (nil? (player)) (>= (width (browser)) (- (out-w) 40)))) (pr-str (select-keys (browser) [:size])))
      (yt "send" "https://www.youtube.com/watch?v=AAAAAAAAAAA")
      (check "a send with no player starts one, back in its place" (and (playing "AAAAAAAAAAA") (wait-for 8000 split?))
             (pr-str {:browser (select-keys (browser) [:at :size]) :player (select-keys (player) [:at :size])})))
    ;; ---------------------------------------------------------------- chain
    (when (parts "chain")
      (when-not (player) (yt "workspace") (wait-for 15000 player))
      (when-not (and (fs/exists? (str root "/desktop/build/chrome/vimium-cljs/ext/js/bg.js")))
        (check "vimium-cljs is built (cd desktop/build/chrome/vimium-cljs && snabb build)" false))
      (let [hub-port (+ 18357 (rand-int 1000))
            hub (apply p/process {:out (str tmp "/hub.log") :err :out}
                           (concat ["test-display" "--name" display "exec" "--" "env"]
                                   (for [[k val] (merge yenv {"EXT_RELOAD_PORT" (str hub-port)
                                                              "EXT_RELOAD_HELPER_DIR" (str tmp "/helper")})]
                                     (str k "=" val))
                                   [(str root "/desktop/bin/ext-reload") "serve"]))
            chrome-tmp (str home "/.var/app/com.google.Chrome/yt-e2e-" pid)
            profile (str chrome-tmp "/profile")
            pipe (str tmp "/chrome-pipe")
            _ (do (fs/create-dirs profile) (devtools/prepare! pipe))
            chrome (p/process (devtools/wrap ["flatpak" "run" "--no-documents-portal" (str "--filesystem=" root "/desktop/build/chrome:ro")
                                              "com.google.Chrome" "--headless=new" (str "--user-data-dir=" profile)
                                              "--no-first-run" "--no-default-browser-check" "--disable-sync" "--mute-audio"
                                              "--autoplay-policy=no-user-gesture-required" "--window-size=1200,800"
                                              "--remote-debugging-pipe" "--enable-unsafe-extension-debugging" "about:blank"] pipe)
                              {:out :string :err :string})
            call (fn [m params & opts] (apply devtools/call! pipe m params :timeout-ms 10000 opts))
            targets (fn [] (get-in (call "Target.getTargets" {}) [:result :targetInfos]))
            attach (fn [tid] (get-in (call "Target.attachToTarget" {:targetId tid :flatten true}) [:result :sessionId]))
            js (fn [sid expr] (get-in (call "Runtime.evaluate" {:expression expr :returnByValue true :awaitPromise true} :session sid)
                                      [:result :result :value]))
            key! (fn [sid k]
                   (let [space? (= k " ")
                         code (if space? "Space" (str "Key" (str/upper-case k)))
                         vk (if space? 32 (int (first (str/upper-case k))))
                         mods (if (and (not space?) (= k (str/upper-case k))) 8 0)]
                     (doseq [t ["keyDown" "keyUp"]]
                       (call "Input.dispatchKeyEvent" (cond-> {:type t :key k :code code
                                                               :windowsVirtualKeyCode vk :modifiers mods}
                                                        (= t "keyDown") (assoc :text k)) :session sid))))]
        (try
          (check "the test Chrome answers on its pipe" (wait-for 30000 #(call "Browser.getVersion" {} :timeout-ms 3000)))
          (let [vim (devtools/load-unpacked! pipe (str root "/desktop/build/chrome/vimium-cljs/ext"))
                quiet (devtools/load-unpacked! pipe (str root "/desktop/build/chrome/youtube-quiet"))]
            (check "vimium-cljs and youtube-quiet load" (and (:id vim) (:id quiet)) (pr-str [vim quiet]))
            ;; Until hubPort is set, M would go to your hub on 7357: no key is pressed before it is.
            (check "vimium-cljs points at the test hub (hubPort)"
                   (wait-for 30000 #(when-let [sw (first (filter (fn [t] (and (= "service_worker" (:type t)) (str/includes? (:url t) (:id vim)))) (targets)))]
                                      (= hub-port (js (attach (:targetId sw))
                                                      (str "chrome.storage.local.set({hubPort: " hub-port "}).then(() => chrome.storage.local.get('hubPort')).then(r => r.hubPort)")))))))
          (when (pos? @failures) (throw (ex-info "chain: not set up; no key pressed" {})))
          (check "the test hub listens" (wait-for 15000 #(str/includes? (slurp (str tmp "/hub.log")) "hub on")))
          (let [page! (fn [path]
                        (let [tid (get-in (call "Target.createTarget" {:url (str origin path)}) [:result :targetId])
                              sid (attach tid)]
                          (call "Page.bringToFront" {} :session sid)
                          (wait-for 10000 #(= "complete" (js sid "document.readyState")))
                          (Thread/sleep 1500)
                          {:tid tid :sid sid}))
                {wtid :tid w :sid} (page! "/watch?v=DDDDDDDDDDD&t=1")
                t (js w "document.getElementById('v').currentTime")]
            (key! w "M")
            (let [s (playing "DDDDDDDDDDD")]
              (check "watch page, M: mpv plays the page's video" s (slurp (str tmp "/hub.log")))
              (check "from the page's time" (and s (number? t) (> t 0.5) (>= (:time s) (- (Math/floor t) 0.1))) (pr-str [t (:time s)])))
            (call "Target.closeTarget" {:targetId wtid})
            (let [{f :sid} (page! "/feed")]
              (call "Input.dispatchMouseEvent" {:type "mouseMoved" :x 100 :y 60} :session f)
              (Thread/sleep 300)
              (key! f "M")
              (check "feed page, M over a thumbnail: mpv plays the hovered video" (playing "BBBBBBBBBBB")
                     (slurp (str tmp "/hub.log")))
              (call "Input.dispatchMouseEvent" {:type "mouseMoved" :x 900 :y 700} :session f)
              (key! f "g") (key! f "m")
              (let [hints (wait-for 5000 #(not-empty (js f "[...document.querySelectorAll('[data-vimium-cljs-hint]')].map(a => [a.getAttribute('href'), a.getAttribute('data-vimium-cljs-hint')])")))]
                ;; 127.0.0.1 is no YouTube host to vimium-cljs, so it hints every link here; on
                ;; YouTube only the video links (video_test.cljs).
                (check "gm hints the links" (every? (set (map first hints)) ["/watch?v=BBBBBBBBBBB" "/watch?v=CCCCCCCCCCC"]) (pr-str hints))
                (doseq [c (second (first (filter #(= "/watch?v=CCCCCCCCCCC" (first %)) hints)))] (key! f (str c)))
                (check "gm and its hint: mpv plays the hinted video" (playing "CCCCCCCCCCC") (slurp (str tmp "/hub.log"))))
              ;; Unified keys in the YouTube browser (data-yt-quiet="on"): Space pauses mpv
              ;; without scrolling, h/l scrub mpv (tested while paused so playback drift
              ;; cannot mask seeks), j/k/d/u scroll Chrome, f starts hints, and typing in an
              ;; input still receives h/l/Space untouched.
              (let [y0 (js f "window.scrollY")]
                (key! f " ")
                (check "in YouTube browser, Space pauses mpv without scrolling Chrome"
                       (and (wait-for 5000 #(true? (:paused (status)))) (= y0 (js f "window.scrollY")))
                       (pr-str [(status) (js f "window.scrollY")]))
                (let [t0 (:time (status))]
                  (key! f "l")
                  (check "in YouTube browser, l scrubs mpv forward" (wait-for 5000 #(> (:time (status)) (+ t0 7.0)))
                         (pr-str [t0 (:time (status))]))
                  (let [t1 (:time (status))]
                    (key! f "h")
                    (check "in YouTube browser, h scrubs mpv backward" (wait-for 5000 #(< (:time (status)) (- t1 7.0)))
                           (pr-str [t1 (:time (status))]))))
                (key! f " ")
                (check "in YouTube browser, Space resumes mpv" (wait-for 5000 #(false? (:paused (status)))) (pr-str (status))))
              (key! f "j")
              (let [yj (wait-for 3000 #(let [y (js f "window.scrollY")] (when (> y 0) y)))]
                (check "in YouTube browser, j scrolls down" (and yj (> yj 0)) (pr-str yj))
                (key! f "d")
                (let [yd (wait-for 3000 #(let [y (js f "window.scrollY")] (when (> y (+ (or yj 0) 100)) y)))]
                  (check "in YouTube browser, d scrolls down more than j" (and yd (> yd (+ (or yj 0) 100))) (pr-str [yj yd]))
                  (key! f "u")
                  (check "in YouTube browser, u scrolls back up"
                         (wait-for 3000 #(< (js f "window.scrollY") (- (or yd 0) 100))) (pr-str [(js f "window.scrollY") yd])))
                (key! f "k")
                (check "in YouTube browser, k scrolls up"
                       (wait-for 3000 #(= 0 (js f "window.scrollY"))) (pr-str (js f "window.scrollY"))))
              (key! f "f")
              (check "in YouTube browser, f activates Vimium link hints"
                     (wait-for 3000 #(pos? (js f "document.querySelectorAll('[data-vimium-cljs-hint]').length"))))
              (call "Input.dispatchKeyEvent" {:type "keyDown" :key "Escape" :code "Escape" :windowsVirtualKeyCode 27} :session f)
              (call "Input.dispatchKeyEvent" {:type "keyUp" :key "Escape" :code "Escape" :windowsVirtualKeyCode 27} :session f)
              ;; Typing in a text field must NOT trigger mpv pause/seek.
              (js f "document.getElementById('search').focus()")
              (let [paused0 (:paused (status))]
                (doseq [ch "hl "] (key! f (str ch)))
                (check "in a text field, h/l/Space type text and leave mpv alone"
                       (and (= "hl " (js f "document.getElementById('search').value"))
                            (= paused0 (:paused (status))))
                       (pr-str [(js f "document.getElementById('search').value") (:paused (status))])))
              ;; yt-play goto history / home / watch-later over the browser's DevTools pipe.
              (let [goto! (fn [sec]
                            (p/sh {:continue true
                                   :extra-env (merge yenv {"YT_PLAY_BROWSER_PIPE" pipe "YT_PLAY_ORIGIN" origin})}
                                  (str root "/desktop/bin/yt-play") "goto" sec))
                    href (fn [] (js f "location.pathname + location.search"))]
                (doseq [[sec expected] [["history" "/feed/history"] ["home" "/"] ["watch-later" "/playlist?list=WL"]]]
                  (let [r (goto! sec)]
                    (check (str "yt-play goto " sec " navigates to " expected)
                           (and (zero? (:exit r)) (wait-for 5000 #(= expected (href))))
                           (pr-str [(:exit r) (:err r) (href)])))))
              (Thread/sleep 1000)
              (shot! "chain-playing")))
          (finally
            (try (call "Browser.close" {} :timeout-ms 3000) (catch Exception _ nil))
            (doseq [ph (own-pids profile)] (.destroy ph))
            (p/destroy-tree chrome)
            (p/destroy-tree hub)
            (Thread/sleep 500)
            (fs/delete-tree chrome-tmp)))))
    (finally
      (when vkbd (try (p/destroy-tree vkbd) (catch Exception _ nil)))
      (try (yt "stop") (catch Exception _ nil))
      (doseq [ph (own-pids tmp)] (.destroy ph))
      (stop)
      (nested/stop! v)
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree tmp))))

(println (if (zero? @failures) "yt-play e2e: all passed" (str "yt-play e2e: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
