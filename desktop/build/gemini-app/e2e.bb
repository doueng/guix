#!/usr/bin/env snabb
;; Cmd+A opens the Gemini workspace, end to end: the physical chord goes through the real roder
;; (`roder sim` on the repo's remap.edn), what it emits is injected into a nested segel with the
;; repo's config, and that starts the real flatpak Chrome through gemini-app on a scratch profile
;; (never yours). Needs the network: the window opens gemini.google.com.
;;   snabb desktop/build/gemini-app/e2e.bb [--shots DIR]
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[chrome-devtools :as devtools]
         '[segel-ipc :as segel]
         '[nested-segel :as nested]
         '[test-env :as te])

(def shots (second (drop-while #(not= "--shots" %) *command-line-args*)))
(def home (System/getProperty "user.home"))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn wait-for [ms f]
  (te/eventually #(try (f) (catch Exception _ nil)) ms))

(defn own-pids [dir]
  (filter #(str/includes? (str/join " " (.orElse (.arguments (.info %)) (into-array String []))) dir)
          (iterator-seq (.iterator (java.lang.ProcessHandle/allProcesses)))))

(def mod-bits {"LShift" 1 "RShift" 1 "LCtrl" 2 "RCtrl" 2 "LAlt" 4 "RAlt" 4 "LGui" 8 "RGui" 8})

(defn a-chords
  "[mods evdev-A] for each A that roder presses for EVENTS while APP has the focus."
  [app events]
  (let [f (str (fs/create-temp-file {:suffix ".sim"}))]
    (try
      (spit f (str (when app (str "ls:" app " ")) events))
      (->> (:out (p/sh (or (System/getenv "RODER_BIN") "roder") "sim"
                       "-c" (str root "/desktop/configs/keybindings/remap.edn") f))
           (re-seq #"out:(↓|↑)(\S+)")
           (reduce (fn [{:keys [held] :as acc} [_ dir k]]
                     (cond (mod-bits k) (update acc :held (if (= dir "↓") conj disj) k)
                           (and (= k "A") (= dir "↓")) (update acc :out conj [(reduce + (map mod-bits held)) 30])
                           :else acc))
                   {:held #{} :out []})
           :out)
      (finally (fs/delete-if-exists f)))))

(def cmd-a "d:lmet t:30 d:a t:80 u:a t:30 u:lmet")

(doseq [app [nil "terminal" "intellij"]]
  (check (str "roder leaves Cmd+A to segel in " (or app "other apps")) (= [[8 30]] (a-chords app cmd-a)) (pr-str (a-chords app cmd-a)))
  (let [shifted (a-chords app "d:lmet t:30 d:lsft t:250 d:a t:80 u:a t:30 u:lsft t:30 u:lmet")]
    (check (str "Cmd+Shift+A still arrives as Ctrl+Shift+A in " (or app "other apps")) (= [[3 30]] shifted) (pr-str shifted)))
  (let [caps (a-chords app "d:caps t:250 d:a t:80 u:a t:30 u:caps")]
    (check (str "Caps+A is Ctrl+A in " (or app "other apps")) (= [[2 30]] caps) (pr-str caps))))

(let [tmp (str (fs/create-temp-dir {:prefix "gemini-e2e-"}))
      display (str "gemini-e2e-" pid)
      ;; Flatpak Chrome can write only under its own ~/.var/app directory.
      profile (str home "/.var/app/com.google.Chrome/gemini-e2e-" pid)
      pipe (str tmp "/pipe")
      ;; nested-segel's private bus has no Flatpak portal, and Chrome exits without one.
      launcher (str tmp "/gemini-app")
      _ (spit launcher (str "#!/bin/sh\nexport DBUS_SESSION_BUS_ADDRESS='" (System/getenv "DBUS_SESSION_BUS_ADDRESS") "'\n"
                            "exec '" root "/desktop/bin/gemini-app' \"$@\"\n"))
      _ (fs/set-posix-file-permissions launcher "rwxr-xr-x")
      _ (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
      v (nested/start! tmp display (str root "/desktop/configs/segel")
                       {"HOME" home "SEGEL_NO_AUTOSTART" "1" "KEYLOG_FILE" "/dev/null"
                        "GEMINI_APP_BIN" launcher
                        "GEMINI_APP_PROFILE" profile "GEMINI_APP_PIPE" pipe})
      ctl (fn [form] (nested/ctl v form))
      press! (fn [] (doseq [[mods code] (a-chords nil cmd-a) down? [true false]]
                      (ctl (list 'segel.core/inject-key! mods code down?))))
      clients (fn [] (json/parse-string (str (ctl [:hyprctl "clients"])) true))
      browsers (fn [] (filter #(str/includes? (str (:class %)) "gemini.google.com") (clients)))
      browser (fn [] (first (browsers)))
      ws (fn [] (get-in (browser) [:workspace :id]))
      call (fn [m & [params sid]] (devtools/call! pipe m (or params {}) :session sid :timeout-ms 5000))
      page (fn [] (first (filter #(= "page" (:type %)) (get-in (call "Target.getTargets") [:result :targetInfos]))))
      body (fn [] (let [sid (get-in (call "Target.attachToTarget" {:targetId (:targetId (page)) :flatten true}) [:result :sessionId])]
                    (try (get-in (call "Runtime.evaluate" {:expression "document.body.innerText" :returnByValue true} sid) [:result :result :value])
                         (finally (call "Target.detachFromTarget" {:sessionId sid})))))]
  (try
    (ctl '(segel.main/switch-workspace! 1))
    (press!)
    (when-not (check "Cmd+A starts the Gemini app window" (wait-for 60000 browser) (pr-str (map :class (clients))))
      (throw (ex-info (str "no window: " (slurp (str tmp "/segel/state/gemini-app/browser.log"))) {})))
    (check "on workspace 6, which is the one shown"
           (wait-for 5000 #(= 6 (ws) (ctl '(segel.main/active-workspace)))) (pr-str (browser)))
    (check "focused and page fullscreen"
           (wait-for 5000 #(and (= (segel/id (:address (browser))) (ctl '(segel.main/focused)))
                                (pos? (or (:fullscreen (browser)) 0)))) (pr-str (browser)))
    (let [rule (ctl (list 'segel.state/match-rule '(:rules @segel.main/wm) {:class (:class (browser))}))]
      (check "the gemini-browser rule matches the class Chrome gave it"
             (and (= 6 (:workspace rule)) (:fullscreen rule) (false? (:glass rule))) (pr-str rule)))
    (check "it shows Gemini's page"
           (wait-for 45000 #(and (str/starts-with? (str (:url (page))) "https://gemini.google.com/")
                                 (str/includes? (str (body)) "Gemini")))
           (pr-str (:url (page))))
    (when shots
      (fs/create-dirs shots)
      (p/sh "test-display" "--name" display "exec" "--" "env" (str "WAYLAND_DISPLAY=" (:wayland v)) "grim" (str shots "/gemini.png")))
    (ctl (list 'segel.main/move-window-to-workspace! (segel/id (:address (browser))) 2))
    (wait-for 3000 #(= 2 (ws)))
    (ctl '(segel.main/switch-workspace! 1))
    (press!)
    (check "Cmd+A again pulls a moved window back to 6" (wait-for 8000 #(= 6 (ws))) (pr-str (browser)))
    (check "and starts no second one" (= 1 (count (browsers))) (pr-str (map :class (clients))))
    (finally
      (when (devtools/held? pipe) (try (call "Browser.close") (catch Exception _ nil)))
      (wait-for 5000 #(empty? (own-pids profile)))
      (doseq [ph (own-pids profile)] (.destroy ph))
      (wait-for 5000 #(empty? (own-pids profile)))
      (nested/stop! v)
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree tmp)
      (fs/delete-tree profile))))

(println (if (zero? @failures) "gemini-app e2e: all passed" (str "gemini-app e2e: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
