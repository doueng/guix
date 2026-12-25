#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[segel-ipc :as segel])

(def youtube-class-re #"(^|\.)chrome-www\.youtube\.com__-Default$")

(defn live-socket []
  (or (not-empty (System/getenv "SEGEL_SOCKET"))
      (let [s (str (System/getenv "XDG_RUNTIME_DIR") "/segel-wayland-0.sock")]
        (when (fs/exists? s) s))
      "/tmp/segel.sock"))

(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(binding [segel/*socket* (live-socket)]
  (let [w (first (filter #(re-find youtube-class-re (str (:class %))) (segel/clients)))]
    (when-not w
      (println "SKIP no YouTube window is open (press Cmd+O first)")
      (System/exit 2))
    (println "window" (:address w) (pr-str (:class w)))
    (let [rule (edn/read-string (segel/ctl (list 'segel.state/match-rule '(:rules @segel.main/wm) {:class (:class w)})))]
      (check "segel's youtube-browser rule matches the window's real class"
             (and (= 5 (:workspace rule)) (:fullscreen rule) (false? (:glass rule))) (pr-str rule)))
    (check "it is on workspace 5" (= 5 (get-in w [:workspace :id])) (pr-str (:workspace w)))
    (check "it is fullscreen" (pos? (or (:fullscreen w) 0)) (pr-str (select-keys w [:fullscreen :at :size])))))

(println (if (zero? @failures) "yt-play live: all passed" (str "yt-play live: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
