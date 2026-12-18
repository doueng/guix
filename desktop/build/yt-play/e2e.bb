#!/usr/bin/env snabb
;; Cmd+O end to end: a nested segel on a test display with the repo's segel config, and the real
;; flatpak Chrome that yt-play workspace starts through chrome-unified, on a scratch profile of its
;; own (never yours). Needs the network: the window opens youtube.com.
;;   snabb desktop/build/yt-play/e2e.bb [--shots DIR]
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[chrome-devtools :as devtools]
         '[segel-ipc :as segel]
         '[nested-segel :as nested])

(def shots (second (drop-while #(not= "--shots" %) *command-line-args*)))
(def home (System/getProperty "user.home"))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def failures (atom 0))
;; Flatpak Chrome 159 prefixes app windows with com.google.Chrome.flextop. (T585).
(def browser-classes ["chrome-www.youtube.com__-Default"
                      "com.google.Chrome.flextop.chrome-www.youtube.com__-Default"])

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn own-pids
  "Processes whose command line names DIR: only the Chrome this test started."
  [dir]
  (filter #(str/includes? (str/join " " (.orElse (.arguments (.info %)) (into-array String []))) dir)
          (iterator-seq (.iterator (java.lang.ProcessHandle/allProcesses)))))

(let [tmp (str (fs/create-temp-dir {:prefix "yt-e2e-"}))
      display (str "yt-e2e-" pid)
      _ (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
      v (nested/start! tmp display (str root "/desktop/configs/segel") {"HOME" home "SEGEL_NO_AUTOSTART" "1"
                                                                        "YT_PLAY_BIN" (str root "/desktop/bin/yt-play")})
      ;; Flatpak Chrome can write only under its own ~/.var/app directory.
      chrome-tmp (str home "/.var/app/com.google.Chrome/yt-e2e-" pid)
      profile (str chrome-tmp "/profile")
      pipe (str tmp "/pipe")
      yenv (merge (nested/env v true)
                  {"YT_PLAY_BROWSER_PROFILE" profile "YT_PLAY_BROWSER_PIPE" pipe
                   "XDG_STATE_HOME" (str tmp "/xdg-state")})
      run (fn [& args]
            (apply p/sh {:continue true}
                   (concat ["test-display" "--name" display "exec" "--" "env"]
                           (for [[k val] yenv] (str k "=" val))
                           args)))
      yt (fn [& args] (apply run (str root "/desktop/bin/yt-play") args))
      shot! (fn [nm] (when shots (fs/create-dirs shots) (run "grim" (str shots "/" nm ".png"))))
      ctl (fn [form] (nested/ctl v form))
      clients (fn [] (json/parse-string (str (ctl [:hyprctl "clients"])) true))
      browsers (fn [] (filter #(some #{(:class %)} browser-classes) (clients)))
      browser (fn [] (first (browsers)))
      ws (fn [c] (get-in c [:workspace :id]))
      out-w (fn [] (let [m (first (json/parse-string (str (ctl [:hyprctl "monitors"])) true))]
                     (long (/ (:width m) (or (:scale m) 1)))))
      call (fn [m params & opts] (apply devtools/call! pipe m params :timeout-ms 10000 opts))
      page (fn [] (first (filter #(and (= "page" (:type %)) (str/includes? (:url %) "youtube.com"))
                                 (get-in (call "Target.getTargets" {}) [:result :targetInfos]))))
      ;; :userGesture stands in for the click on a thumbnail, which lets Chrome play with sound.
      js (fn [sid expr] (get-in (call "Runtime.evaluate" {:expression expr :returnByValue true :awaitPromise true :userGesture true}
                                      :session sid)
                                [:result :result :value]))]
  (try
    (let [label (ctl '(some #(when (= "SUPER+O" (:chord %)) (:label %)) (:bindings @segel.main/keyreg)))]
      (check "Cmd+O is bound to the YouTube workspace" (= "Workspace 5 (YouTube)" label) (pr-str label)))
    (doseq [c browser-classes]
      (let [rule (ctl (list 'segel.state/match-rule '(:rules @segel.main/wm) {:class c}))]
        (check (str "segel's rule puts " c " on 5, fullscreen, without glass")
               (and (= 5 (:workspace rule)) (:fullscreen rule) (false? (:glass rule))) (pr-str rule))))
    (check "no mpv window rule or routes are left"
           (not (str/includes? (pr-str (ctl '[(:rules @segel.main/wm) (:app-routes @segel.main/keyreg)])) "YtPlayer")))
    (let [routes (ctl '(mapv (fn [r] [(:class r) (:mods r) (:keycode r)]) (:app-routes @segel.main/keyreg)))]
      (check "Ctrl+H/R/W are routed on the YouTube window"
             (every? (fn [c] (every? #(some #{[c 2 %]} routes) [35 19 17])) browser-classes) (pr-str routes)))
    (fs/create-dirs profile)
    (ctl '(segel.main/switch-workspace! 1))
    (yt "workspace")
    (check "yt-play workspace starts one app-mode Chrome on its own profile"
           (wait-for 60000 browser) (pr-str (map :class (clients))))
    (check "on workspace 5, which is the one shown"
           (wait-for 5000 #(and (= 5 (ws (browser))) (= 5 (ctl '(segel.main/active-workspace))))))
    (check "focused, and the whole workspace is the video window"
           (wait-for 5000 #(and (= (segel/id (:address (browser))) (ctl '(segel.main/focused)))
                                (>= (first (:size (browser))) (- (out-w) 40))))
           (pr-str [(select-keys (browser) [:at :size]) (out-w) (ctl '(segel.main/focused))]))
    (check "page fullscreen, whatever class Chrome gave it"
           (wait-for 5000 #(pos? (or (:fullscreen (browser)) 0)))
           (pr-str (select-keys (browser) [:class :fullscreen :at :size])))
    (let [args (str/join " " (mapcat #(.orElse (.arguments (.info %)) (into-array String [])) (own-pids profile)))]
      (check "Chrome runs with --app=https://www.youtube.com and without --mute-audio"
             (and (str/includes? args "--app=https://www.youtube.com") (not (str/includes? args "--mute-audio")))
             args))
    (check "its DevTools pipe answers" (wait-for 30000 #(call "Browser.getVersion" {} :timeout-ms 3000)))
    ;; Each loaded extension shows as its service worker or pages; the ids come from the manifests' keys.
    (let [vimium "ceeiidnmpnfgpgccdchgcladeoldljem" quiet "ineeampodcgckgipojlepfmnahgkogej"
          urls (fn [] (map :url (get-in (call "Target.getTargets" {}) [:result :targetInfos])))
          has? (fn [id] (some #(str/starts-with? (str %) (str "chrome-extension://" id "/")) (urls)))
          alog #(try (slurp (str tmp "/xdg-state/chrome-unified/autoload.log")) (catch Exception _ ""))
          ;; Flatpak Chrome reads only ~/guix/desktop/build/chrome (chrome-extensions.scm), so from a
          ;; jj workspace the load itself fails; autoload must still try Vimium and not youtube-quiet.
          granted? (= root (str (fs/canonicalize (str home "/guix"))))]
      (check "autoload gives it Vimium and no youtube-quiet"
             (and (wait-for 30000 #(if granted? (has? vimium) (str/includes? (alog) "vimium-cljs")))
                  (not (has? quiet)) (not (str/includes? (alog) "quiet")))
             (pr-str [(urls) (alog)])))
    (Thread/sleep 2000)
    (shot! "workspace")
    (yt "workspace")
    (Thread/sleep 1500)
    (check "a second Cmd+O starts nothing new" (= 1 (count (browsers))) (pr-str (map :class (clients))))
    (ctl (list 'segel.main/move-window-to-workspace! (segel/id (:address (browser))) 2))
    (wait-for 3000 #(= 2 (ws (browser))))
    (ctl '(segel.main/switch-workspace! 1))
    (yt "workspace")
    (check "Cmd+O pulls a moved window back to 5" (wait-for 5000 #(= 5 (ws (browser)))) (pr-str (:workspace (browser))))
    ;; Accept nothing: SOCS=CAI is YouTube's reject-all consent cookie, so no consent page covers the player.
    (call "Storage.setCookies" {:cookies [{:name "SOCS" :value "CAI" :domain ".youtube.com" :path "/" :secure true}]})
    (let [r (yt "goto" "https://www.youtube.com/watch?v=aqz-KE-bpKQ")]
      (check "yt-play goto opens a video in the window" (zero? (:exit r)) (pr-str r)))
    (let [sid (wait-for 15000 #(when-let [t (page)]
                                 (when (str/includes? (:url t) "aqz-KE-bpKQ")
                                   (get-in (call "Target.attachToTarget" {:targetId (:targetId t) :flatten true}) [:result :sessionId]))))
          state #(js sid "(() => { const v = document.querySelector('video.html5-main-video') || document.querySelector('video');
                                   return v ? {t: v.currentTime, muted: v.muted, paused: v.paused} : null })()")
          _ (when sid (wait-for 20000 #(js sid "(() => { const v = document.querySelector('video.html5-main-video');
                                                   if (!v) return false; v.muted = false; v.play().catch(() => {}); return true })()")))
          s1 (when sid (wait-for 30000 #(let [s (state)] (when (and s (> (:t s) 1.0)) s))))]
      (check "the video plays in the window itself, not muted" (and s1 (not (:muted s1)) (not (:paused s1))) (pr-str [sid s1 (state)]))
      (shot! "playing")
      (doseq [[sec expected] [["history" "/feed/history"] ["watch-later" "/playlist?list=WL"] ["home" "/"]]]
        (let [r (yt "goto" sec)]
          (check (str "yt-play goto " sec " navigates to " expected)
                 (and (zero? (:exit r))
                      (wait-for 10000 #(= expected (some-> (page) :url java.net.URI. (as-> u (str (.getPath u) (some->> (.getQuery u) (str "?"))))))))
                 (pr-str [(:exit r) (:err r) (:url (page))])))))
    (finally
      (try (call "Browser.close" {} :timeout-ms 3000) (catch Exception _ nil))
      (Thread/sleep 1000)
      (doseq [ph (own-pids profile)] (.destroy ph))
      (nested/stop! v)
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree tmp)
      (fs/delete-tree chrome-tmp))))

(println (if (zero? @failures) "yt-play e2e: all passed" (str "yt-play e2e: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
