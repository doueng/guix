#!/usr/bin/env snabb
;; Video fullscreen in a chromeless Chrome window: segel tells such a
;; window it is fullscreen so that Chrome hides its toolbar, and a video that
;; then went fullscreen stayed beside the tab rail, inside the gaps. Runs
;; headless segel with test/chrome_video_fullscreen_e2e.clj, which plays a
;; video in the real Google Chrome flatpak with this checkout's ext-reload
;; helper and hub, and judges each step by segel's layout, by the page's own
;; view (its title) and by the pixels:
;;
;;   the page starts beside the rail, without Chrome's toolbar
;;   the page's button and its F key each cover the whole output with the
;;     video: no rail, no gaps, video at every corner and edge
;;   F, Escape and going to another page bring it back beside the rail
;;   the same for a video in another site's iframe, as an embedded player is
;;
;; Usage: bb test/chrome_video_fullscreen_e2e.bb  (SEGEL_BIN, default
;; build/segel; VKBD, default build/vkbd_hold). Exits 77 when the
;; com.google.Chrome flatpak is missing. Chrome runs on its own throwaway
;; profile, and the helper on a hub of its own, never the user's.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[org.httpkit.server :as server])

(def desktop (str (fs/canonicalize "../../desktop")))
(babashka.classpath/add-classpath (str desktop "/lib"))
(require '[chrome-devtools :as devtools]
         '[test-env :as test-env])

(def segel-bin (str (fs/absolutize (or (System/getenv "SEGEL_BIN") "build/segel"))))
(def vkbd (str (fs/absolutize (or (System/getenv "VKBD") "build/vkbd_hold"))))
(def scenario (str (fs/absolutize "test/chrome_video_fullscreen_e2e.clj")))
(def dir (str (fs/create-temp-dir {:prefix "segel-chrome-video-"})))
;; Under the flatpak's own data, which its sandbox can read.
(def chrome-dir (str (fs/home) "/.var/app/com.google.Chrome/segel-video-e2e-" (.pid (java.lang.ProcessHandle/current))))
(def helper-src (str chrome-dir "/helper-src"))
(def helper-dir (str chrome-dir "/helper"))
(def pipe (str dir "/pipe"))

(when-not (and (fs/which "flatpak")
               (zero? (:exit (p/sh "flatpak" "info" "com.google.Chrome"))))
  (println "skip: no com.google.Chrome flatpak")
  (System/exit 77))
(when-not (fs/exists? vkbd)
  (println "no" vkbd "(bazel build //projects/segel:vkbd_hold builds it)")
  (System/exit 2))

(def failures (atom []))
(defn gate! [ok? what & [detail]]
  (println (if ok? "  ok  " "  FAIL") what (if (and (not ok?) detail) (pr-str detail) ""))
  (when-not ok? (swap! failures conj what)))

;; The video is a canvas's stream, solid green: a pixel of the screen is green
;; wherever the video covers it. As on YouTube the player goes fullscreen, not the
;; bare video, over which Chrome would draw its own controls.
(def player
  "<!doctype html><title>boot</title>
<style>body{margin:0;background:#202020}#player{margin:120px;width:640px;height:400px}
#player:fullscreen{margin:0;width:100%;height:100%}video{display:block;width:100%;height:100%;object-fit:fill}
button{position:fixed;left:0;right:0;bottom:0;height:200px;width:100%}</style>
<div id=player><video muted autoplay playsinline></video></div><button>Fullscreen</button>
<script>
const c=document.createElement('canvas');c.width=640;c.height=400;const g=c.getContext('2d');
setInterval(()=>{g.fillStyle='#00c800';g.fillRect(0,0,640,400)},40);
const v=document.querySelector('video');v.srcObject=c.captureStream(25);
const toggle=()=>document.fullscreenElement?document.exitFullscreen():document.querySelector('#player').requestFullscreen();
document.querySelector('button').onclick=toggle;
addEventListener('keydown',e=>{if(e.key==='f')toggle();if(e.key==='g')location.href='/embed'});
setInterval(()=>{document.title=(document.fullscreenElement?'FS ':'page ')+innerWidth+'x'+innerHeight+(v.currentTime>0?' playing':'')},50);
</script>")

(defn embed [port]
  (str "<!doctype html><title>boot</title><style>body{margin:0}iframe{border:0;width:100vw;height:100vh;display:block}</style>
<iframe allow='fullscreen; autoplay' src='http://localhost:" port "/'></iframe>
<script>setInterval(()=>{document.title=(document.fullscreenElement?'FS ':'page ')+innerWidth+'x'+innerHeight+' embed'},50)</script>"))

(defn page-handler [{:keys [uri server-port]}]
  {:status 200 :headers {"content-type" "text/html"}
   :body (if (= uri "/embed") (embed server-port) player)})

(defn read-ppm [path]
  (let [bs (fs/read-all-bytes path)
        [tokens end] (loop [i 0 toks [] cur ""]
                       (let [ch (char (bit-and 0xff (aget bs i)))]
                         (if (Character/isWhitespace ch)
                           (let [toks (if (seq cur) (conj toks cur) toks)]
                             (if (= 4 (count toks)) [toks (inc i)] (recur (inc i) toks "")))
                           (recur (inc i) toks (str cur ch)))))
        [_ w h _] tokens]
    {:w (parse-long w) :h (parse-long h) :px bs :off end}))

(defn pixel [{:keys [w px off]} [x y]]
  (mapv #(bit-and 0xff (aget px (+ off % (* 3 (+ x (* y w)))))) (range 3)))

(defn video? [[r g b]] (and (< r 60) (> g 150) (< b 60)))

(defn edge-points
  "The corners, the middles of the edges and the center, 2 px in."
  [{:keys [w h]}]
  (for [x [2 (quot w 2) (- w 3)] y [2 (quot h 2) (- h 3)]] [x y]))

(def hub-port (test-env/free-port))
(def page-port (test-env/free-port))
(def page-server (server/run-server page-handler {:ip "127.0.0.1" :port page-port}))

(fs/copy-tree (str desktop "/build/chrome/ext-reload/reloader") helper-src)
(let [bg (str helper-src "/bg.js")
      text (slurp bg)
      own (str/replace text "127.0.0.1:7357" (str "127.0.0.1:" hub-port))]
  (when (= text own) (println "the helper no longer names its hub's port") (System/exit 2))
  (spit bg own))
(devtools/prepare! pipe)

(def helper-load
  (future
    (loop [left 240]
      (cond (and (devtools/held? pipe) (fs/exists? (str helper-dir "/manifest.json")))
            (devtools/load-unpacked! pipe helper-dir :timeout-ms 60000)
            (pos? left) (do (Thread/sleep 250) (recur (dec left))) ; test-hygiene: ok, polls a real Chrome's start
            :else {:error "Chrome never opened its DevTools pipe"}))))

(let [r (p/sh {:continue true
               :extra-env {"WAYLAND_DISPLAY" "" "SEGEL_SOCKET" "" "HYPRLAND_INSTANCE_SIGNATURE" ""
                           "RODER_SOCKET" (str dir "/roder.sock")
                           "SEGEL_PATIENCE_MS" (or (System/getenv "SEGEL_PATIENCE_MS") "60000")
                           "CHROME_OUT" dir "VKBD" vkbd "CHROME_PROFILE" (str chrome-dir "/profile")
                           "CHROME_DEVTOOLS_DIR" pipe "PAGE_URL" (str "http://127.0.0.1:" page-port "/")
                           "EXT_RELOAD_BIN" (str desktop "/bin/ext-reload") "EXT_RELOAD_PORT" (str hub-port)
                           "EXT_RELOAD_HELPER_SRC" helper-src "EXT_RELOAD_HELPER_DIR" helper-dir}}
              "timeout" "600" segel-bin "--headless-eval" (str "(load-file " (pr-str scenario) ")"))
      facts (let [f (str dir "/facts.edn")] (when (fs/exists? f) (edn/read-string (slurp f))))
      steps (into {} (map (juxt :step identity)) (:steps facts))
      [ow oh] (:output facts)
      windowed? (fn [{:keys [windows rails title]}]
                  (let [{:keys [x y w h fullscreen]} (first windows)]
                    (and (= 1 (count rails)) (not fullscreen) (pos? x) (pos? y) (< w ow) (< h oh)
                         ;; Chrome's toolbar would leave the page less than its window.
                         (str/starts-with? title (str "page " w "x" h " ")))))]
  (println "evidence:" dir)
  ;; Chrome does this in some runs only, and then segel must give the state back.
  (when (fs/exists? (str dir "/chrome.err"))
    (println "  Chrome gave up its fullscreen state"
             (count (re-seq #"unset_fullscreen\(" (slurp (str dir "/chrome.err")))) "time(s)"))
  (when-not (zero? (:exit r)) (println (:out r) (:err r)))
  (gate! (zero? (:exit r)) "the scenario ran" (:exit r))
  (gate! (:id @helper-load) "Chrome loaded the ext-reload helper" @helper-load)
  (gate! (some-> (:page steps) windowed?) "the page starts beside the tab rail" (:page steps))
  (when-let [{:keys [windows title]} (:page steps)]
    ;; innerHeight is the whole window's: Chrome shows no toolbar.
    (gate! (str/includes? title (str "x" (:h (first windows)) " ")) "Chrome shows no toolbar" title))
  (doseq [[on off how] [[:button :button-esc "the page's button"] [:f-key :f-key-off "the F key"]
                        [:again :navigate "the F key, then going to another page"]
                        [:embed :embed-esc "an embedded player's button"]]]
    (let [{:keys [windows rails title shot] :as s} (steps on)
          img (some-> shot read-ppm)
          bare (when img (vec (remove #(video? (pixel img %)) (edge-points img))))]
      (gate! (some-> title (str/starts-with? "FS ")) (str how " put the video in fullscreen in the page") title)
      (gate! (and s (= [0 0 ow oh] ((juxt :x :y :w :h) (first windows))) (:fullscreen (first windows)) (empty? rails))
             (str how " made segel give the window the whole output, without the rail") (select-keys s [:windows :rails]))
      (gate! (some-> title (str/includes? (str ow "x" oh))) (str how " gave the page the whole output") title)
      (gate! (= [] bare) (str how " showed the video at every corner and edge of the screen") {:not-video bare :shot shot}))
    (gate! (some-> (steps off) windowed?) (str "after " how ", leaving brings the page back beside the rail") (steps off)))
  (page-server)
  (fs/delete-tree chrome-dir)
  (if (seq @failures)
    (do (println "FAIL:" (count @failures) "gate(s); evidence in" dir) (System/exit 1))
    (do (println "chrome video fullscreen e2e: all gates pass") (fs/delete-tree dir))))
