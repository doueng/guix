#!/usr/bin/env snabb
;; The YouTube workspace on the real youtube.com (T489), for screenshots and a
;; look at what e2e.bb's stand-ins cannot show: the real Chrome --app window, its
;; extensions loaded the way chrome-unified loads them (ext-reload autoload with
;; EXT_RELOAD_PROFILE=youtube), youtube-quiet on YouTube's own pages, and M on a
;; real watch page reaching mpv. Needs the network. Never your Chrome, segel, hub
;; or speakers: a nested segel in a test-display, a throwaway browser profile
;; (signed out), a test hub on its own port, --mute-audio, and mpv on --ao=null
;; playing a local clip in place of the video (YT_PLAY_WATCH_URL).
;;
;;   snabb desktop/build/yt-play/live.bb --shots DIR
;;
;; DIR gets workspace-empty, browsing, watch-quiet and playing .png and live.edn. The test
;; display is the M1 Air's 2560x1600, which segel's 1.6 scale makes 1600 wide, as yours.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.pprint :refer [pprint]]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(classpath/add-classpath (str root "/desktop/build/brygga/test"))
(require '[chrome-devtools :as devtools]
         '[brygga.nested-segel :as nested])

(def shots (or (second (drop-while #(not= "--shots" %) *command-line-args*))
               (do (println "usage: live.bb --shots DIR") (System/exit 2))))
(def home (System/getProperty "user.home"))
(def clip (str home "/.cache/avd-bench/vp9-1080p.webm"))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def results (atom []))
(def browser-class "chrome-www.youtube.com__-Default")

(defn check [name ok & [detail]]
  (swap! results conj {:check name :ok (boolean ok) :detail detail})
  (println (str (if ok "PASS " "FAIL ") name (when detail (str " - " detail))))
  ok)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 250) (recur (+ t 250))))))

(defn script! [path body]
  (spit path (str "#!/usr/bin/env bash\n" body "\n"))
  (fs/set-posix-file-permissions path "rwxr-xr-x")
  path)

(def mpv (or (some-> (fs/which "mpv") str) (str home "/.guix-home/profile/bin/mpv")))

(defn own-pids [dir]
  (filter #(str/includes? (str/join " " (.orElse (.arguments (.info %)) (into-array String []))) dir)
          (iterator-seq (.iterator (java.lang.ProcessHandle/allProcesses)))))

(let [tmp (str (fs/create-temp-dir {:prefix "yt-live-"}))
      display (str "yt-live-" pid)
      _ (fs/create-dirs shots)
      _ (p/sh "test-display" "--name" display "--size" "2560x1600" "start")
      v (nested/start! tmp display (str root "/desktop/configs/segel") {"HOME" home "SEGEL_NO_AUTOSTART" "1"})
      profile (str home "/.var/app/com.google.Chrome/yt-live-" pid)
      bpipe (str tmp "/browser-pipe")
      quiet-mpv (script! (str tmp "/mpv") (str "exec " mpv " --ao=null --mute=yes \"$@\""))
      vids (str tmp "/v")
      ;; chrome-unified, as yt-play workspace runs it, but with this checkout's extensions readable
      ;; in the sandbox (Home grants ~/guix's) and no document portal.
      chrome-clj (str tmp "/chrome.clj")
      _ (spit chrome-clj
              (str "(load-file " (pr-str (str root "/desktop/bin/chrome-unified")) ")\n"
                   (pr-str `(let [~'d (System/getenv "CHROME_DEVTOOLS_DIR")
                                  ~'extra (str/split (System/getenv "CHROME_UNIFIED_ARGS") #" ")
                                  ~'argv (~'command [] {:plan :skip :devtools? true :extra ~'extra})
                                  ~'argv (vec (concat (take 2 ~'argv) [~(str "--filesystem=" root "/desktop/build/chrome:ro")] (drop 2 ~'argv)))]
                              (~'devtools/prepare! ~'d)
                              (babashka.process/process (~'devtools/wrap ~'argv ~'d) {:in "" :out :inherit :err :inherit})
                              (babashka.process/process ["setsid" "-f" ~(str root "/desktop/bin/ext-reload") "autoload"]
                                                        {:in "" :out :write :out-file (java.io.File. ~(str tmp "/autoload.log")) :err :out})
                              (Thread/sleep 3000)))))
      chrome (script! (str tmp "/chrome") (str "exec snabb " chrome-clj))
      hub-port (+ 19357 (rand-int 500))
      yenv (merge (nested/env v true)
                  {"YT_PLAY_MPV" quiet-mpv "YT_PLAY_SOCKET" (str tmp "/mpv.sock") "YT_PLAY_STATE" (str tmp "/state")
                   "YT_PLAY_DATA" (str tmp "/data") "XDG_STATE_HOME" (str tmp "/xdg-state")
                   "YT_PLAY_CHROME" chrome "YT_PLAY_BROWSER_PIPE" bpipe "YT_PLAY_BROWSER_PROFILE" profile
                   "YT_PLAY_WATCH_URL" (str vids "/%s.webm")
                   "EXT_RELOAD_PORT" (str hub-port) "EXT_RELOAD_HELPER_DIR" (str tmp "/helper")})
      run (fn [& args]
            (apply p/sh {:continue true}
                   (concat ["test-display" "--name" display "exec" "--" "env"] (for [[k val] yenv] (str k "=" val)) args)))
      yt (fn [& args] (apply run (str root "/desktop/bin/yt-play") args))
      shot! (fn [nm] (run "grim" (str shots "/" nm ".png")))
      ctl (fn [form] (nested/ctl v form))
      clients (fn [] (json/parse-string (str (ctl [:hyprctl "clients"])) true))
      by-class (fn [c] (first (filter #(= c (:class %)) (clients))))
      call (fn [m params & opts] (apply devtools/call! bpipe m params :timeout-ms 15000 opts))
      targets (fn [] (get-in (call "Target.getTargets" {}) [:result :targetInfos]))
      attach (fn [tid] (get-in (call "Target.attachToTarget" {:targetId tid :flatten true}) [:result :sessionId]))
      js (fn [sid expr] (get-in (call "Runtime.evaluate" {:expression expr :returnByValue true :awaitPromise true} :session sid)
                                [:result :result :value]))
      hub (apply p/process {:out (str tmp "/hub.log") :err :out}
                 (concat ["test-display" "--name" display "exec" "--" "env"] (for [[k val] yenv] (str k "=" val))
                         [(str root "/desktop/bin/ext-reload") "serve"]))]
  (try
    (fs/create-dirs vids)
    (fs/create-dirs profile)
    (ctl '(segel.main/switch-workspace! 5))
    (yt "workspace")
    (check "Cmd+O's yt-play workspace: the YouTube app window and an idle mpv"
           (wait-for 45000 #(and (by-class browser-class) (by-class "dev.engstrand.YtPlayer"))) (pr-str (map :class (clients))))
    (let [b (by-class browser-class) pl (by-class "dev.engstrand.YtPlayer")]
      (check "the browser a third on the left, mpv two thirds on the right"
             (wait-for 8000 #(let [b (by-class browser-class) pl (by-class "dev.engstrand.YtPlayer")]
                               (< (Math/abs (- (/ (double (first (:size b))) (+ (first (:size b)) (first (:size pl)))) (/ 1.0 3))) 0.02)))
             (pr-str {:browser (select-keys b [:at :size :title]) :player (select-keys pl [:at :size])})))
    (check "autoload gave the YouTube browser its extensions, youtube-quiet among them, and no helper"
           (wait-for 30000 #(let [l (slurp (str tmp "/autoload.log"))]
                              (and (str/includes? l "youtube-quiet loaded") (str/includes? l "vimium-cljs loaded")
                                   (not (str/includes? l "helper")))))
           (try (slurp (str tmp "/autoload.log")) (catch Exception e (str e))))
    (let [page (wait-for 20000 #(first (filter (fn [t] (and (= "page" (:type t)) (str/includes? (:url t) "youtube.com"))) (targets))))
          sid (attach (:targetId page))
          vim (wait-for 10000 #(first (filter (fn [t] (and (= "service_worker" (:type t)) (str/includes? (:url t) "ceeiidnmpnfgpgccdchgcladeoldljem"))) (targets))))]
      (when-not (check "vimium-cljs points at the test hub (hubPort), so M never reaches yours"
                       (wait-for 30000 #(= hub-port (js (attach (:targetId vim)) (str "chrome.storage.local.set({hubPort: " hub-port "}).then(() => chrome.storage.local.get('hubPort')).then(r => r.hubPort)")))))
        (throw (ex-info "no hubPort; no key pressed" {})))
      (check "navigator.webdriver is false in the app window (T494)" (false? (js sid "navigator.webdriver")))
      (Thread/sleep 8000)
      (shot! "workspace-empty")
      (call "Page.navigate" {:url "https://www.youtube.com/results?search_query=blender+open+movie"} :session sid)
      (Thread/sleep 8000)
      (let [thumb (js sid "(() => { const a = document.querySelector('ytd-video-renderer a#thumbnail'); if (!a) return null; const r = a.getBoundingClientRect(); return [r.x + r.width / 2, r.y + r.height / 2, a.href]; })()")]
        (when thumb
          (call "Input.dispatchMouseEvent" {:type "mouseMoved" :x (first thumb) :y (second thumb)} :session sid)
          (Thread/sleep 4000))
        (let [vids (js sid "[...document.querySelectorAll('video')].map(v => ({paused: v.paused, t: v.currentTime, shown: v.getClientRects().length > 0 && getComputedStyle(v).display !== 'none'}))")]
          (check "search results, hovering a thumbnail: no video plays or shows" (and thumb (every? #(and (:paused %) (not (:shown %))) vids))
                 (pr-str {:thumb thumb :videos vids})))
        (shot! "browsing")
        (call "Input.dispatchMouseEvent" {:type "mouseMoved" :x 5 :y 5} :session sid))
      (call "Page.navigate" {:url "https://www.youtube.com/watch?v=aqz-KE-bpKQ&t=42s"} :session sid)
      (Thread/sleep 9000)
      (let [st (js sid "JSON.stringify({quiet: document.documentElement.dataset.ytQuiet, title: document.title, videos: [...document.querySelectorAll('video')].map(v => ({paused: v.paused, t: v.currentTime, shown: getComputedStyle(v).display !== 'none'})), player: (() => { const p = document.querySelector('ytd-watch-flexy #player'); return p ? getComputedStyle(p).display : null; })(), comments: !!document.querySelector('ytd-comments, #comments')})")
            st (json/parse-string st true)]
        (check "a watch page: the player paused and hidden, the page's title and comments there"
               (and (= "on" (:quiet st)) (= "none" (:player st)) (every? #(and (:paused %) (not (:shown %))) (:videos st))) (pr-str st)))
      (shot! "watch-quiet")
      (fs/create-sym-link (str vids "/aqz-KE-bpKQ.webm") clip)
      (doseq [t ["keyDown" "keyUp"]]
        (call "Input.dispatchKeyEvent" (cond-> {:type t :key "M" :code "KeyM" :windowsVirtualKeyCode 77 :modifiers 8} (= t "keyDown") (assoc :text "M")) :session sid))
      (let [s (wait-for 20000 #(let [s (edn/read-string (:out (yt "status")))] (when (str/includes? (str (:path s)) "aqz-KE-bpKQ") s)))]
        (check "M on the watch page: mpv plays that video (a local clip stands in), from its t=42s, on the AVD"
               (and s (>= (:time s) 1.0) (= "vaapi" (:hwdec s)) (= "dmabuf-wayland" (:vo s)))
               (pr-str (select-keys s [:path :time :hwdec :vo :codec :segel])))
        (Thread/sleep 2500)
        (shot! "playing")
        (check "the hub let vimium-cljs in and ran yt-play send" (str/includes? (slurp (str tmp "/hub.log")) "play {:ok true")
               (last (str/split-lines (slurp (str tmp "/hub.log")))))))
    (finally
      (spit (str shots "/live.edn") (with-out-str (pprint @results)))
      (try (call "Browser.close" {} :timeout-ms 3000) (catch Exception _ nil))
      (try (yt "stop") (catch Exception _ nil))
      (doseq [ph (concat (own-pids profile) (own-pids tmp))] (.destroy ph))
      (p/destroy-tree hub)
      (nested/stop! v)
      (p/sh "test-display" "--name" display "stop")
      (Thread/sleep 500)
      (fs/delete-tree profile)
      (fs/delete-tree tmp))))

(let [bad (remove :ok @results)]
  (println (if (empty? bad) "yt-play live: all passed" (str "yt-play live: " (count bad) " failed")))
  (System/exit (if (empty? bad) 0 1)))
