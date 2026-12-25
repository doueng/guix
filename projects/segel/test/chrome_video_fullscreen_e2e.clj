;; A page's video fullscreen in a chromeless Chrome window.
;;
;; Runs inside `segel --headless-eval`; test/chrome_video_fullscreen_e2e.bb
;; drives it and judges the result. The Google Chrome flatpak runs on segel's
;; socket under the desktop's rule for it (:chromeless, the tab rail beside
;; it) with the ext-reload helper extension, whose hub feeds segel. The driver's
;; page plays a video as YouTube does: a button and the F key both take the
;; video in and out of fullscreen, and Escape leaves it; /embed holds the same
;; page in another site's iframe. The page puts what it is showing in its title,
;; which segel reads. Writes CHROME_OUT/facts.edn: one step per action, with the
;; windows and rails.
;;
;; Chrome is killed by the pids that carry this run's profile dir, never by name.
(load-file "test/patience.clj")
(load-file "test/scratch.clj")

(ns chrome-video-fullscreen-e2e
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.main :as vm]
            [segel.patience :as patience]
            [segel.scratch :as scratch]
            [segel.state :as state]))

(def out (scratch/dir "CHROME_OUT"))
(def vkbd (or (System/getenv "VKBD") "build/vkbd_hold"))
(alter-var-root #'defaults/spawn! (constantly (fn [& _] nil)))

(defn step! [] (doseq [ev (core/step! 2)] (vm/handle-event! ev)))

(defn pump! [ms] (patience/for-ms step! ms))

(vm/set-rule! {:name "chrome-opaque" :class "^google-chrome" :glass false
               :chromeless true :chrome-rail-width 40})

(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path) "DISPLAY" ""})
(def wl-log (str out "/chrome.err"))
(def profile (System/getenv "CHROME_PROFILE"))

(def kb (p/process [vkbd] {:extra-env env :err :inherit}))
(def kb-ready (delay (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (:out kb))))))
;; a future starves while this loop never sleeps, so poll the pipe instead
(patience/until step! #(pos? (.available (:out kb))))

;; The hub writes to segel's socket, so it starts here, where that is known.
(def hub (p/process ["snabb" (System/getenv "EXT_RELOAD_BIN") "serve"]
                    {:extra-env env :out (str out "/hub.log") :err (str out "/hub.err")}))

;; Chrome's DevTools pipe on the driver's FIFOs, which loads the helper. With
;; --disable-gpu it draws in shared memory, which segel's software renderer
;; shows too: the pixels are judged.
(def chrome
  (p/process ["bash" "-c" "d=$1; shift; exec \"$@\" 3<>\"$d/in\" 4<>\"$d/out\"" "chrome-pipe" (System/getenv "CHROME_DEVTOOLS_DIR")
              "flatpak" "run" "--env=WAYLAND_DEBUG=1" "com.google.Chrome"
              "--ozone-platform=wayland" (str "--user-data-dir=" profile)
              "--no-first-run" "--no-default-browser-check" "--disable-features=Translate" "--disable-gpu"
              "--remote-debugging-pipe" "--enable-unsafe-extension-debugging" (System/getenv "PAGE_URL")]
             {:extra-env env :out (str out "/chrome.out") :err wl-log}))

(defn wl-lines [] (if (fs/exists? wl-log) (count (str/split-lines (slurp wl-log))) 0))
(defn window [] (first (filter #(re-find #"(?i)chrome" (str (:class %))) (vm/windows))))
(defn title [] (str (:title (window))))

(def facts (atom {:steps []}))
(defn shoot! [path] (core/screenshot! path) (core/render-now!) (pump! 200))
(defn green-below?
  "The screenshot's bottom middle is the video's green."
  [path]
  (let [px (fs/read-all-bytes path)
        w (parse-long (second (re-find #"^P6\s+(\d+)" (String. px 0 32 "ISO-8859-1"))))
        i (- (alength px) (* 3 (quot w 2)))
        [r g b] (map #(bit-and 0xff (aget px (+ i %))) (range 3))]
    (and (< r 60) (> g 150) (< b 60))))
(defn settle!
  "Wait for what the driver will judge: the page's own view is MODE at its
  window's size, and in fullscreen the video is drawn. A wait that runs out is
  no error here: the driver says what is missing."
  [mode]
  (try
    (let [settled? #(let [{:keys [w h fullscreen]} (first (core/scene-windows))]
                      (and (= fullscreen (= mode "FS"))
                           (str/starts-with? (title) (str mode " " w "x" h " "))))]
      (patience/until step! settled?)
      ;; Chrome may still give up the window's own fullscreen state a second or
      ;; two later, and segel then gives it back.
      (pump! 2500)
      (patience/until step! settled?))
    (when (= mode "FS")
      (patience/until #(pump! 300) #(let [path (str out "/settle.ppm")] (shoot! path) (green-below? path))))
    (catch clojure.lang.ExceptionInfo e (println "never settled:" mode (ex-message e)))))
(defn record! [what]
  (let [path (str out "/" (name what) ".ppm")]
    (shoot! path)
    (swap! facts update :steps conj
           {:step what :wl (wl-lines) :shot path :title (title)
            :windows (core/scene-windows)
            :rails (:chrome-rails (state/solve-active @vm/wm))})))

(defn click-button! []
  (let [{:keys [x y w h]} (first (core/scene-windows))]
    (core/inject-pointer! (double (+ x (quot w 2))) (double (+ y h -60)))
    (pump! 80)
    (core/inject-button! 272 true) (pump! 60) (core/inject-button! 272 false)))
(defn key! [code] (core/inject-key! 0 code true) (pump! 40) (core/inject-key! 0 code false))

(patience/until step! #(str/includes? (title) "playing"))
;; The hub sent Chrome's tabs: the helper is in and connected.
(patience/until step! #(seq (:tabs @vm/chrome-tabs)))
(pump! 2500)
(swap! facts assoc :output (core/output-size))
(record! :page)
;; KEY_ESC 1, KEY_F 33, KEY_G 34, which goes to /embed.
(doseq [[what mode act!] [[:button "FS" click-button!] [:button-esc "page" #(key! 1)]
                          [:f-key "FS" #(key! 33)] [:f-key-off "page" #(key! 33)]
                          [:again "FS" #(key! 33)] [:navigate "page" #(key! 34)]
                          [:embed "FS" click-button!] [:embed-esc "page" #(key! 1)]]]
  (act!)
  (settle! mode)
  (record! what))

(spit (str out "/facts.edn") (pr-str @facts))
(p/destroy-tree chrome)
(pump! 300)
(doseq [pid (str/split-lines (:out (p/sh "pgrep" "-f" profile)))]
  (when (seq pid) (p/sh "kill" pid)))
(p/destroy kb)
(p/destroy-tree hub)
(pump! 300)
(println "chrome video fullscreen scenario done:" out)
