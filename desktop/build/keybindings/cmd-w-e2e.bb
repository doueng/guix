#!/usr/bin/env snabb
;; Cmd+W closes one Chrome tab and never the window (T624), end to end: a headless segel
;; (`segel --headless`, the installed segel-native, or SEGEL_BIN) with the repo's segel config, a real Chrome (flatpak, throwaway profile) with
;; four tabs, a Kaj-class foot window, and a stand-in for the user's roder that records the
;; focus segel pushes.
;; The bug it guards: roder picks Cmd+W's chord from the last `focus CLASS` it heard, and a
;; second segel started without RODER_SOCKET (another check's or Worker's test segel) talked to
;; /run/roder.sock too. Its Kaj window made roder think a terminal had the focus, so Cmd+W in
;; Chrome went out as Ctrl+Shift+W and closed the window. Here that second segel runs in a user
;; and mount namespace whose /run/roder.sock is the stand-in, so the user's roder never hears it.
;; Each physical press goes through the real roder (`roder sim` on the
;; repo's remap.edn, in the app segel last pushed), and the chord it emits is injected into
;; segel as the keyboard would send it. After each press Chrome's window must still be up
;; (DevTools /json/list and segel's windows), and Cmd+W must have closed exactly one tab.
;; Last, Option+W does close the window; close-window-e2e.bb covers Kaj's.
;;   snabb desktop/build/keybindings/cmd-w-e2e.bb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[test-env :as te])

(def remap (str root "/desktop/configs/keybindings/remap.edn"))
(def roder-bin (or (System/getenv "RODER_BIN") "roder"))
(def segel-bin (or (System/getenv "SEGEL_BIN") (some-> (fs/which "segel") str)))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def port (te/free-port))
(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200)))))) ; test-hygiene: ok, poll interval of a bounded wait on real processes

(defn roder-listen!
  "Stand in for roder's socket at PATH: answer each `focus CLASS` line, recording CLASS."
  [path pushes]
  (let [ss (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
             (.bind (java.net.UnixDomainSocketAddress/of path)))]
    (future
      (while (.isOpen ss)
        (try
          (with-open [ch (.accept ss)]
            (let [buf (java.nio.ByteBuffer/allocate 512)]
              (.read ch buf)
              (doseq [l (str/split-lines (String. (.array buf) 0 (.position buf)))
                      :let [[_ cls] (re-matches #"focus (.*)" l)] :when cls]
                (swap! pushes conj cls))
              (.write ch (java.nio.ByteBuffer/wrap (.getBytes "ok\n")))))
          (catch Exception _ nil))))
    ss))

(def apps (:apps (edn/read-string (slurp remap))))

(defn emitted
  "Key events roder emits for sim EVENTS while CLASS has the focus."
  [cls events]
  (let [app (get apps cls)
        f (str (fs/create-temp-file {:suffix ".sim"}))]
    (try
      (spit f (str (when app (str "ls:" (name app) " ")) events))
      (->> (:out (p/sh roder-bin "sim" "-c" remap f)) str/split-lines
           (keep #(second (re-matches #"out:(.*)" %))))
      (finally (fs/delete-if-exists f)))))

(defn profile-pids
  "PIDS of the test Chrome: processes whose command line names PROFILE (unique to this run),
  and their descendants. flatpak hands Chrome to bwrap, so destroying `flatpak run` misses it."
  [profile]
  (let [all (for [f (.listFiles (java.io.File. "/proc"))
                  :when (re-matches #"\d+" (.getName f))
                  :let [pid (parse-long (.getName f))
                        cmd (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))
                        stat (try (slurp (str "/proc/" pid "/stat")) (catch Exception _ ""))]]
              {:pid pid :cmd cmd :ppid (some-> (re-find #"\) \S+ (\d+)" stat) second parse-long)})]
    (loop [seen (set (map :pid (filter #(str/includes? (:cmd %) profile) all)))]
      (let [nxt (into seen (keep #(when (seen (:ppid %)) (:pid %)) all))]
        (if (= nxt seen) seen (recur nxt))))))

(defn stop-profile! [profile]
  (doseq [sig ["-TERM" "-KILL"] :while (seq (profile-pids profile))]
    (doseq [pid (profile-pids profile)] (p/sh "kill" sig (str pid)))
    (wait-for 10000 #(empty? (profile-pids profile)))))

(def mod-bits {"LShift" 1 "RShift" 1 "LCtrl" 2 "RCtrl" 2 "LAlt" 4 "RAlt" 4 "LGui" 8 "RGui" 8})

(defn chords
  "[mods evdev-W] for every W roder presses in EVENTS (segel's mod bits)."
  [events]
  (:out (reduce (fn [{:keys [held] :as acc} e]
                  (let [[_ dir k] (re-matches #"(↓|↑)(\S+)" e)]
                    (cond (mod-bits k) (update acc :held (if (= dir "↓") conj disj) k)
                          (and (= k "W") (= dir "↓")) (update acc :out conj [(reduce bit-or 0 (map mod-bits held)) 17])
                          :else acc)))
                {:held #{} :out []} events)))

(let [tmp (str (fs/create-temp-dir {:prefix "cmd-w-e2e-"}))
      pushes (atom [])
      socket (str tmp "/segel.sock")
      roder-sock (roder-listen! (str tmp "/roder.sock") pushes)
      _ (fs/create-dirs (str tmp "/cfg/segel"))
      rt (str tmp "/rt")
      _ (fs/create-dirs rt {:posix-file-permissions "rwx------"})
      _ (fs/copy (str root "/desktop/configs/segel/init.clj") (str tmp "/cfg/segel/init.clj"))
      segel (p/process {:out (str tmp "/segel.out") :err (str tmp "/segel.out")
                        :extra-env {"WAYLAND_DISPLAY" "" "SEGEL_SOCKET" "" "HYPRLAND_INSTANCE_SIGNATURE" ""
                                    "XDG_RUNTIME_DIR" rt "XDG_CONFIG_HOME" (str tmp "/cfg") "XDG_STATE_HOME" (str tmp "/state")
                                    "SEGEL_LISTEN_SOCKET" socket "RODER_SOCKET" (str tmp "/roder.sock")
                                    "SEGEL_NO_AUTOSTART" "1" "KEYLOG_FILE" "/dev/null"}}
                       "timeout" "240" segel-bin "--headless")
      wayland (wait-for 20000 #(second (re-find #"WAYLAND_DISPLAY=(\S+)" (slurp (str tmp "/segel.out")))))
      run-env {"WAYLAND_DISPLAY" (str rt "/" wayland) "SEGEL_SOCKET" socket "DISPLAY" ""}
      spawn (fn [log & args] (apply p/process {:out log :err log :extra-env run-env} args))
      ctl (fn [form]
            (let [s (str/trim (str (:out (p/sh {:extra-env {"SEGEL_SOCKET" socket}} segel-bin "ctl" (pr-str form)))))]
              (try (edn/read-string s) (catch Exception _ s))))
      windows (fn [] (ctl '(mapv #(select-keys % [:id :class :title]) (segel.main/windows))))
      chrome-win (fn [] (some #(when (= "google-chrome" (:class %)) %) (windows)))
      profile (str (fs/home) "/.var/app/com.google.Chrome/cmd-w-e2e-" pid)
      tabs (fn [] (try (->> (json/parse-string (:body (http/get (str "http://127.0.0.1:" port "/json/list"))) true)
                            (filter #(= "page" (:type %))) count)
                       (catch Exception _ 0)))
      press! (fn [what events]
               (let [cls (last @pushes)
                     before (tabs)
                     cs (chords (emitted cls events))]
                 (doseq [[mods code] cs]
                   (ctl (list 'segel.core/inject-key! mods code true))
                   (ctl (list 'segel.core/inject-key! mods code false)))
                 (wait-for 3000 #(not= before (tabs)))
                 {:what what :roder-app (get apps cls :base) :chords cs}))
      stray (atom nil) stray-term (atom nil)
      chrome (atom nil) term (atom nil)]
  (try
    (check "headless segel starts with this init.clj"
           (and wayland (wait-for 5000 #(true? (ctl '(some? (resolve (quote user.config/open-chrome-palette!)))))))
           (slurp (str tmp "/segel.out")))
    (fs/create-dirs profile)
    (reset! term (spawn (str tmp "/foot.log") "foot" "--config=/dev/null" "--app-id=dev.engstrand.KajPane" "--title=kaj-pane-window"))
    (reset! chrome (spawn (str tmp "/chrome.log") "flatpak" "run" "--no-documents-portal" "--nosocket=x11"
                          (str "--filesystem=" rt) (str "--env=WAYLAND_DISPLAY=" rt "/" wayland)
                          (str "--filesystem=" profile) "com.google.Chrome" "--ozone-platform=wayland"
                          (str "--user-data-dir=" profile) (str "--remote-debugging-port=" port)
                          "--no-first-run" "--no-default-browser-check" "--disable-sync"
                          "data:text/html,<title>t1</title>1" "data:text/html,<title>t2</title>2"
                          "data:text/html,<title>t3</title>3" "data:text/html,<title>t4</title>4"))
    (check "Chrome opens a google-chrome window with four tabs"
           (wait-for 30000 #(and (chrome-win) (= 4 (tabs)))) (pr-str (windows) (tabs)))
    (let [kaj (wait-for 15000 #(some (fn [w] (when (= "dev.engstrand.KajPane" (:class w)) w)) (windows)))
          cw (chrome-win)
          alive? (fn [] (and (chrome-win) (pos? (tabs))))
          focus! (fn [w] (ctl (list 'segel.main/focus! (:id w))) (wait-for 3000 #(= (:id w) (ctl '(segel.main/focused)))))]
      (check "a Kaj pane window is up" kaj (pr-str (windows)))
      (focus! cw)
      (check "segel tells roder Chrome has the focus" (wait-for 3000 #(= "google-chrome" (last @pushes))) (pr-str @pushes))
      (let [before (tabs) r (press! :cmd-w "d:lmet t:30 d:w t:80 u:w t:30 u:lmet")]
        (check "Cmd+W in Chrome closes exactly one tab" (= (dec before) (tabs)) (pr-str r (tabs)))
        (check "Cmd+W in Chrome leaves its window up" (alive?) (pr-str r (windows))))
      ;; The popup case: a Kaj pane over Chrome takes the focus, is closed, and the focus goes
      ;; back to Chrome. roder must hear about it, or Cmd+W goes out as the terminal's
      ;; Ctrl+Shift+W, which closes Chrome's window.
      (when (alive?)
        (focus! kaj)
        (check "segel tells roder the Kaj pane has the focus" (wait-for 3000 #(= "dev.engstrand.KajPane" (last @pushes))) (pr-str @pushes))
        (ctl (list 'segel.core/close! (:id kaj)))
        (check "closing the Kaj pane gives Chrome the focus back, and roder hears it"
               (wait-for 5000 #(= "google-chrome" (last @pushes))) (pr-str @pushes (windows)))
        (let [before (tabs) r (press! :cmd-w-after-popup "d:lmet t:30 d:w t:80 u:w t:30 u:lmet")]
          (check "Cmd+W right after the pane closed closes exactly one tab" (= (dec before) (tabs)) (pr-str r (tabs)))
          (check "and leaves Chrome's window up" (alive?) (pr-str r (windows)))))
      ;; A stray test segel: RODER_SOCKET unset, /run/roder.sock is the stand-in, and a Kaj
      ;; window takes its focus while the user's Chrome keeps theirs.
      (when (check "/run/roder.sock exists to stand in for (roder is running)" (fs/exists? "/run/roder.sock"))
        (let [n (count @pushes)
              srt (str tmp "/stray-rt")
              _ (fs/create-dirs srt {:posix-file-permissions "rwx------"})
              _ (reset! stray (p/process {:out (str tmp "/stray.out") :err (str tmp "/stray.out")
                                          :extra-env {"WAYLAND_DISPLAY" "" "SEGEL_SOCKET" ""
                                                      "XDG_RUNTIME_DIR" srt "XDG_CONFIG_HOME" (str tmp "/stray-cfg")
                                                      "XDG_STATE_HOME" (str tmp "/stray-state") "SEGEL_NO_AUTOSTART" "1"
                                                      "SEGEL_LISTEN_SOCKET" (str tmp "/stray.sock") "KEYLOG_FILE" "/dev/null"}}
                                         "unshare" "-rm" "sh" "-c"
                                         (str "mount --bind " tmp "/roder.sock /run/roder.sock && unset RODER_SOCKET && exec timeout 120 "
                                              (fs/canonicalize segel-bin) " --headless")))
              sway (wait-for 20000 #(second (re-find #"WAYLAND_DISPLAY=(\S+)" (slurp (str tmp "/stray.out")))))]
          (check "a stray test segel starts beside the session" sway (slurp (str tmp "/stray.out")))
          (when sway
            (reset! stray-term (p/process {:out (str tmp "/stray-term.log") :err (str tmp "/stray-term.log")
                                           :extra-env {"WAYLAND_DISPLAY" (str srt "/" sway) "DISPLAY" ""}}
                                          "foot" "--config=/dev/null" "--app-id=dev.engstrand.KajPane" "--title=stray-kaj"))
            (check "the stray segel focuses its Kaj window"
                   (wait-for 15000 (fn []
                                     (let [q (fn [form] (edn/read-string (str/trim (str (:out (p/sh {:extra-env {"SEGEL_SOCKET" (str tmp "/stray.sock")}}
                                                                                                    segel-bin "ctl" (pr-str form)))))))]
                                       (= "dev.engstrand.KajPane"
                                          (q '(let [f (segel.main/focused)] (some (fn [w] (when (= f (:id w)) (:class w))) (segel.main/windows))))))))
                   (slurp (str tmp "/stray-term.log")))
            (wait-for 2000 #(not= n (count @pushes)))
            (check "the stray segel tells the user's roder nothing" (= n (count @pushes)) (pr-str (subvec @pushes n)))
            (let [before (tabs) r (press! :cmd-w-beside-stray "d:lmet t:30 d:w t:80 u:w t:30 u:lmet")]
              (check "Cmd+W in Chrome beside a stray test segel closes exactly one tab" (= (dec before) (tabs)) (pr-str r (tabs)))
              (check "and leaves Chrome's window up" (alive?) (pr-str r (windows)))))))
      ;; Option is next to Cmd: a thumb on both must not close Chrome's window either.
      (doseq [[what events] [[:cmd-option-w "d:lmet t:20 d:lalt t:30 d:w t:80 u:w u:lalt u:lmet"]
                             [:option-cmd-w "d:lalt t:20 d:lmet t:30 d:w t:80 u:w u:lmet u:lalt"]]
              :while (alive?)]
        (focus! (chrome-win))
        (let [before (tabs) r (press! what events)]
          (check (str (name what) " never closes Chrome's window") (alive?) (pr-str r (windows)))
          (check (str (name what) " closes at most one tab") (<= (dec before) (tabs)) (pr-str r (tabs)))))
      ;; Option alone asks for the window.
      (when (alive?)
        (focus! (chrome-win))
        (let [r (press! :option-w "d:lalt t:30 d:w t:80 u:w t:30 u:lalt")]
          (check "Option+W closes Chrome's window" (wait-for 5000 #(nil? (chrome-win))) (pr-str r (windows))))))
    (catch Exception e (check "the run" false (ex-message e)))
    (finally
      (doseq [pr [@chrome @term @stray-term @stray] :when pr] (te/stop! pr))
      (stop-profile! profile)
      (te/stop! segel)
      (.close roder-sock)
      (when (pos? @failures) (println (slurp (str tmp "/chrome.log"))))
      (fs/delete-tree tmp)
      (fs/delete-tree profile)))
  (if (pos? @failures)
    (do (println @failures "failed") (System/exit 1))
    (println "cmd-w e2e: all pass")))
