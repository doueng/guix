(ns chrome-screen
  "A workspace that holds one Chrome app window of its own (own profile, no
  tabs or toolbar), started and focused by one key: yt-play, gemini-app.
  A screen is {:app :tool :rule :workspace :url :class :profile :pipe :log
  :ext-profile :chrome}."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [chrome-devtools :as devtools]
            [clojure.string :as str]
            [segel-ipc :as segel]))

(defn notify! [{:keys [app tool]} msg]
  (binding [*out* *err*] (println (str tool ":") msg))
  (try (p/sh "notify-send" "-a" app tool msg) (catch Exception _ nil)))

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

;; Flatpak Chrome 159 names app windows com.google.Chrome.flextop.<class> (T585).
(defn classes [{:keys [class]}] [class (str "com.google.Chrome.flextop." class)])

(defn class? [screen c] (boolean (some #{c} (classes screen))))

(defn- window [{:keys [class]}]
  (first (filter #(let [c (str (:class %))] (or (= c class) (str/ends-with? c (str "." class)))) (segel/clients))))

;; Share the default Chrome browser/GPU process when :profile is nil (normal
;; desktop), or launch an isolated --user-data-dir + DevTools pipe when set (tests).
(defn chrome-env [{:keys [profile url pipe ext-profile]}]
  (if profile
    (cond-> {"CHROME_UNIFIED_ARGS" (str/join " " [(str "--user-data-dir=" profile)
                                                  (str "--app=" url) "--test-type"
                                                  "--no-first-run" "--no-default-browser-check"])}
      pipe (assoc "CHROME_DEVTOOLS_DIR" pipe)
      ext-profile (assoc "EXT_RELOAD_PROFILE" ext-profile))
    {"CHROME_UNIFIED_ARGS" (str/join " " ["--profile-directory=Default"
                                          (str "--app=" url)
                                          "--no-first-run" "--no-default-browser-check"])}))

(defn running? [{:keys [pipe] :as screen}]
  (if pipe
    (devtools/held? pipe)
    (boolean (and (not-empty (System/getenv "SEGEL_SOCKET"))
                  (window screen)))))

(defn start! [{:keys [profile log chrome] :as screen}]
  (when profile (fs/create-dirs profile))
  (fs/create-dirs (fs/parent log))
  (p/process [chrome] {:extra-env (chrome-env screen) :in "" :out :write :out-file (fs/file log) :err :out}))

(defn ensure-started!
  "Autostart: start the screen's app when it is not running, without switching
  workspace or focus (segel's window rule places it)."
  [screen]
  (when-not (running? screen) (start! screen)))

(defn show!
  "Switch to the screen's workspace and give it its window: start it when it is
  not running, pull it back when it was moved, and focus it."
  [{:keys [app rule workspace] :as screen}]
  (let [segel? (some? (not-empty (System/getenv "SEGEL_SOCKET")))
        _ (when segel? (segel/ctl (list 'segel.main/switch-workspace! workspace)))
        running? (running? screen)]
    (when-not running? (start! screen))
    (when segel?
      (when-let [w (wait-for (if running? 3000 30000) #(window screen))]
        (let [id (segel/id (:address w))]
          (when (not= workspace (get-in w [:workspace :id]))
            (segel/ctl (list 'segel.main/move-window-to-workspace! id workspace)))
          (segel/ctl (list 'segel.main/focus! id))
          (when-not (class? screen (:class w))
            (notify! screen (str "Chrome renamed the " app " window to " (:class w)
                                 "; segel's " rule " rule (workspace " workspace ", fullscreen) no longer matches it."))))))))
