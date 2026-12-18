#!/usr/bin/env snabb
;; Cmd+I over the Cmd+O YouTube workspace (T588): a nested segel on a test display with the repo's
;; segel config. A Ghostty window with the YouTube app's class goes fullscreen on workspace 5 by
;; segel's rule; then a Ghostty window with the varv popup's class (what Cmd+I opens) maps over it.
;; The YouTube window must stay fullscreen while the popup shows and after it closes.
;;   snabb desktop/build/yt-play/popup-e2e.bb [--shots DIR]
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[nested-segel :as nested])

(def shots (second (drop-while #(not= "--shots" %) *command-line-args*)))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def failures (atom 0))
(def yt-class "com.google.Chrome.flextop.chrome-www.youtube.com__-Default")
(def popup-class "dev.engstrand.VarvPopup")

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(let [tmp (str (fs/create-temp-dir {:prefix "yt-popup-e2e-"}))
      display (str "yt-popup-e2e-" pid)
      _ (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
      v (nested/start! tmp display (str root "/desktop/configs/segel") {"HOME" (System/getProperty "user.home")
                                                                         "SEGEL_NO_AUTOSTART" "1"})
      env (nested/env v true)
      spawn (fn [cls secs]
              (apply p/process {:out :discard :err :discard}
                         (concat ["test-display" "--name" display "exec" "--" "env"]
                                 (for [[k val] env] (str k "=" val))
                                 ["ghostty" "--gtk-single-instance=false" (str "--class=" cls)
                                  "--window-decoration=false" "--confirm-close-surface=false"
                                  "--wait-after-command=false" "-e" "sleep" (str secs)])))
      shot! (fn [nm] (when shots (fs/create-dirs shots)
                       (p/sh "test-display" "--name" display "exec" "--" "env" (str "WAYLAND_DISPLAY=" (:wayland v))
                             "grim" (str shots "/" nm ".png"))))
      ctl (fn [form] (nested/ctl v form))
      clients (fn [] (json/parse-string (str (ctl [:hyprctl "clients"])) true))
      by-class (fn [c] (first (filter #(= c (:class %)) (clients))))
      fs? (fn [] (pos? (or (:fullscreen (by-class yt-class)) 0)))
      state (fn [] (mapv #(select-keys % [:class :workspace :fullscreen :at :size]) (clients)))]
  (try
    (ctl '(segel.main/switch-workspace! 5))
    (spawn yt-class 60)
    (check "the YouTube-class window maps on workspace 5"
           (wait-for 20000 #(= 5 (get-in (by-class yt-class) [:workspace :id]))) (pr-str (state)))
    (check "it is fullscreen by segel's youtube-browser rule" (wait-for 5000 fs?) (pr-str (state)))
    (shot! "1-fullscreen")
    (let [popup (spawn popup-class 4)]
      (check "the varv popup (Cmd+I) maps on workspace 5"
             (wait-for 20000 #(= 5 (get-in (by-class popup-class) [:workspace :id]))) (pr-str (state)))
      (Thread/sleep 500)
      (shot! "2-popup")
      (check "the YouTube window stays fullscreen while the popup shows" (fs?) (pr-str (state)))
      (check "the popup is shown and focused over it"
             (let [pw (by-class popup-class)]
               (and (pos? (first (:size pw)))
                    (= (Long/parseLong (subs (:address pw) 2) 16) (ctl '(segel.main/focused)))))
             (pr-str [(state) (ctl '(segel.main/focused))]))
      (deref popup 20000 nil)
      (wait-for 5000 #(nil? (by-class popup-class)))
      (Thread/sleep 700) ;; past segel's close-ghost fade
      (shot! "3-closed")
      (check "the YouTube window is still fullscreen after the popup closes" (wait-for 2000 fs?) (pr-str (state))))
    (finally
      (nested/stop! v)
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree tmp))))

(println (if (zero? @failures) "yt-play popup e2e: all passed" (str "yt-play popup e2e: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
