(ns rex-chrome
  "A Chrome window as a Rex pane (T240). The pane runs this program, which
  owns one window of the person's Chrome through the ext-reload helper
  (desktop/bin/ext-reload, its op window-open, windows, window-focus and
  window-close): it opens or adopts the window, writes a claim the ghostty-rex
  windows hub reads to put that window where the pane's window goes, titles
  the pane with the page, and keeps the window's URLs in a state file that
  `rex-chrome --resume FILE` opens again after a Rex restart or a reboot
  (OSC 7577, desktop/configs/rex/init.lua trusts it).

  The window closing ends the program, so Rex closes the pane. The pane
  closing (a hangup while the Rex server still answers) closes the window; a
  hangup because the server stops leaves both the window and the state, which
  the resumed program adopts again.

  Claim: $XDG_RUNTIME_DIR/rex-chrome/BLOCK.edn {:block :pid :window :address}.
  State: ~/.local/state/rex-chrome/ID.edn {:urls [..] :window :address}."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def program "rex-chrome")

;; ---- paths ----

(defn runtime-dir [] (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir")))

(defn claims-dir [] (or (System/getenv "REX_CHROME_CLAIMS") (str (runtime-dir) "/rex-chrome")))

(defn state-dir
  "Where the panes' state files live: under ~/.local/state, which the resume
  rule in desktop/configs/rex/init.lua names, whatever XDG_STATE_HOME says."
  []
  (or (System/getenv "REX_CHROME_STATE") (str (System/getenv "HOME") "/.local/state/rex-chrome")))

(defn claim-file
  "Where the claim of BLOCK lives in DIR: the block id with characters a file
  name cannot hold made safe."
  [dir block]
  (str dir "/" (str/replace (str block) #"[^A-Za-z0-9_.:-]" "_") ".edn"))

(defn new-state-file [] (str (state-dir) "/" (quot (System/currentTimeMillis) 1000) "-" (rand-int 100000) ".edn"))

(defn read-edn [f] (try (edn/read-string (slurp f)) (catch Exception _ nil)))

(defn write-edn! [f x]
  (fs/create-dirs (fs/parent f))
  (let [tmp (str f ".tmp")]
    (spit tmp (pr-str x))
    (fs/move tmp f {:replace-existing true :atomic-move true})))

(defn alive? [pid] (boolean (some-> pid long (java.lang.ProcessHandle/of) (.orElse nil) (.isAlive))))

(defn claims
  "Every live claim in DIR, a block's map each."
  [dir]
  (if (fs/exists? dir)
    (vec (for [f (fs/glob dir "*.edn") :let [c (read-edn (str f))] :when (and (map? c) (alive? (:pid c)))] c))
    []))

;; ---- the plan, pure ----

(defn urls-of [w] (mapv :url (:tabs w)))

(defn adoptable
  "The window of WINDOWS (the helper's list) to adopt for SAVED, the state
  file's map, when no live claim in CLAIMED (window ids) holds it: the one it
  had, while Chrome still runs, else one Chrome restored with the same tabs.
  Never an incognito window."
  [windows claimed saved]
  (let [free (remove #(or (:incognito %) (claimed (:id %)) (not= "normal" (:type % "normal"))) windows)]
    (or (some #(when (= (:window saved) (:id %)) %) free)
        (when (seq (:urls saved))
          (some #(when (= (:urls saved) (urls-of %)) %) free)))))

(defn new-address
  "The address of the Chrome window that opened, from the window manager's
  Chrome windows BEFORE and AFTER ([{:address :title :focused}]), or nil when
  none or several did; TITLE, the page's, settles a tie."
  [before after title]
  (let [old (set (map :address before))
        fresh (remove #(old (:address %)) after)]
    (cond (= 1 (count fresh)) (:address (first fresh))
          (and (seq fresh) (seq title)) (let [m (filter #(str/starts-with? (str (:title %)) title) fresh)]
                                          (when (= 1 (count m)) (:address (first m)))))))

(defn active-title [w] (or (some #(when (:active %) (:title %)) (:tabs w)) ""))

(defn pane-title
  "What the pane is titled for window W: its page, else Chrome."
  [w]
  (let [t (str/trim (str/replace (active-title w) #"[\x00-\x1f\x7f]" ""))]
    (if (str/blank? t) "Chrome" (subs t 0 (min 120 (count t))))))

(defn osc-title [t] (str "\u001b]2;" t "\u001b\\"))

(defn screen
  "What the pane's terminal shows: in windows mode no one sees it, in the
  one-window client it says where the page is."
  [{:keys [status window]}]
  (str "\u001b[H\u001b[2J"
       "Chrome pane (rex-chrome)\r\n\r\n"
       (case status
         :open (str (pane-title window) "\r\n"
                    (str/join "" (for [t (:tabs window)] (str (if (:active t) "> " "  ") (:url t) "\r\n")))
                    "\r\nEnter: focus the window")
         :no-chrome "Chrome is not running, or its ext-reload helper is not connected.\r\nEnter: start Chrome and open the window again"
         :opening "Opening a Chrome window ..."
         (str status))
       "\r\n"))

;; ---- I/O ----

(def hub-port (parse-long (or (System/getenv "EXT_RELOAD_PORT") "7357")))

(defn hub!
  "The ext-reload helper's answer to M, or nil when the hub or the helper is
  not there."
  [m]
  (try (let [r (-> (http/post (str "http://127.0.0.1:" hub-port "/command")
                              {:headers {"x-ext-reload" "1" "content-type" "application/json"}
                               :body (json/generate-string m) :timeout 10000})
                   :body (json/parse-string true))]
         (when (:ok r) r))
       (catch Exception _ nil)))

(defn chrome-windows [] (:windows (hub! {:op "windows"})))

(defn session-env
  "The desktop's variables, filled from the runtime directory when this runs
  without them, as a pane Rex resumes does under the server's environment:
  the oldest running Hyprland, the person's session rather than a nested
  test's."
  []
  (let [env (into {} (System/getenv))
        hypr (when-not (or (get env "HYPRLAND_INSTANCE_SIGNATURE") (get env "SWAYSOCK"))
               (try (first (sort-by :time (json/parse-string (:out (p/sh "hyprctl" "-j" "instances")) true)))
                    (catch Exception _ nil)))]
    (into {} (remove (comp nil? val))
          {"SWAYSOCK" (get env "SWAYSOCK")
           "HYPRLAND_INSTANCE_SIGNATURE" (or (get env "HYPRLAND_INSTANCE_SIGNATURE") (:instance hypr))
           "WAYLAND_DISPLAY" (or (get env "WAYLAND_DISPLAY") (:wl_socket hypr))})))

(def env (delay (session-env)))

(defn wm-kind
  "The window manager to ask for Chrome's windows; REX_CHROME_WM=none (tests)
  asks none."
  []
  (cond (= "none" (System/getenv "REX_CHROME_WM")) nil
        (get @env "SWAYSOCK") :sway
        (get @env "HYPRLAND_INSTANCE_SIGNATURE") :hyprland))

(defn- wm-sh [& args] (apply p/sh {:extra-env @env} args))

(defn- sway-leaves [n]
  (if (seq (concat (:nodes n) (:floating_nodes n)))
    (mapcat sway-leaves (concat (:nodes n) (:floating_nodes n)))
    [n]))

(defn wm-chrome-windows
  "Chrome's windows as the window manager has them: [{:address :title :focused}]."
  []
  (try
    (case (wm-kind)
      :hyprland (vec (for [c (json/parse-string (:out (wm-sh "hyprctl" "-j" "clients")) true)
                           :when (= "google-chrome" (:class c))]
                       {:address (:address c) :title (:title c)}))
      :sway (vec (for [n (sway-leaves (json/parse-string (:out (wm-sh "swaymsg" "-t" "get_tree")) true))
                       :when (and (:pid n) (re-find #"(?i)chrome" (str (:app_id n))))]
                   {:address (str (:id n)) :title (:name n) :focused (:focused n)}))
      [])
    (catch Exception _ [])))

(defn wm-focused-chrome []
  (try
    (case (wm-kind)
      :hyprland (let [a (json/parse-string (:out (wm-sh "hyprctl" "-j" "activewindow")) true)]
                  (when (= "google-chrome" (:class a)) (:address a)))
      :sway (some #(when (:focused %) (:address %)) (wm-chrome-windows))
      nil)
    (catch Exception _ nil)))

(defn start-chrome!
  "Start Chrome when its helper does not answer, and wait up to 30 s for it."
  []
  (when-not (chrome-windows)
    (p/process [(or (System/getenv "REX_CHROME_LAUNCHER") "chrome-unified")] {:out :discard :err :discard :extra-env @env})
    (loop [i 0]
      (when (and (< i 150) (nil? (chrome-windows)))
        (Thread/sleep 200)
        (recur (inc i))))))

(defn rex-up?
  "Whether the Rex server this pane belongs to still answers."
  []
  (let [addr (or (not-empty (System/getenv "REX_SERVER")) (str (runtime-dir) "/rex/server.sock"))
        path (str/replace addr #"^unix://" "")]
    (try (with-open [_ (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of path))] true)
         (catch Exception _ false))))

(defn address-of!
  "The window manager's address of Chrome window W, given the Chrome windows
  BEFORE it opened: the one that appeared, else the focused one after the
  helper focuses W."
  [w before]
  (when (wm-kind)
   (or (loop [i 0]
        (or (new-address before (wm-chrome-windows) (active-title w))
            (when (< i 25) (Thread/sleep 200) (recur (inc i)))))
      (do (hub! {:op "window-focus" :windowId (:id w)})
          (loop [i 0]
            (Thread/sleep 150)
            (or (wm-focused-chrome) (when (< i 10) (recur (inc i)))))))))

;; ---- the program ----

(defn open!
  "Adopt or open the window for SAVED, starting Chrome first when START?;
  returns [window address], or nil when Chrome's helper does not answer."
  [saved start?]
  (when start? (start-chrome!))
  (when-let [ws (chrome-windows)]
    (let [claimed (set (keep :window (claims (claims-dir))))
          known (set (map :address (wm-chrome-windows)))]
      (if-let [w (adoptable ws claimed saved)]
        [w (if (and (known (:address saved)) (= (:window saved) (:id w)))
             (:address saved)
             (address-of! w []))]
        (let [before (wm-chrome-windows)
              w (:window (hub! {:op "window-open" :urls (vec (:urls saved))}))]
          (when w [w (address-of! w before)]))))))

(defn parse-args [args]
  (loop [[a b & more :as as] args o {:urls []}]
    (cond (empty? as) o
          (= a "--state") (recur more (assoc o :state b))
          (= a "--resume") (recur more (assoc o :state b :resume true))
          :else (recur (rest as) (update o :urls conj a)))))

(defn log [& xs]
  (when-let [f (System/getenv "REX_CHROME_LOG")]
    (spit f (str (java.time.LocalTime/now) " " (str/join " " xs) "\n") :append true)))

(defn -main [& args]
  (Thread/setDefaultUncaughtExceptionHandler
   (reify Thread$UncaughtExceptionHandler (uncaughtException [_ _ e] (log "error" (ex-message e)))))
  (log "start" (pr-str args) (System/getenv "REX_BLOCK"))
  (let [opts (parse-args args)
        state (or (:state opts) (new-state-file))
        block (System/getenv "REX_BLOCK")
        claim (when block (claim-file (claims-dir) block))
        out (fn [s] (print s) (flush))
        ;; :status :opening, :open, :no-chrome; :window the helper's map.
        cur (atom {:status :opening})
        ask (atom nil)
        done (atom false)
        show! (fn [m] (when (not= m @cur) (reset! cur m) (out (screen m))))
        forget! (fn [] (fs/delete-if-exists state) (some-> claim fs/delete-if-exists))]
    (out (str (osc-title "Chrome") (screen @cur)))
    ;; A hangup: the pane closed, so close the window too, unless the Rex
    ;; server is going away, when the resumed pane adopts the window again.
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. (fn []
                                 (when-not @done
                                   (Thread/sleep 700)
                                   (log "hangup, rex up:" (rex-up?))
                                   (when (rex-up?)
                                     (when-let [id (some-> @cur :window :id)] (hub! {:op "window-close" :windowId id}))
                                     (forget!))))))
    (future (try (loop [] (when (read-line) (reset! ask :enter) (recur))) (catch Exception _ nil)))
    (loop [{:keys [w addr title saved start?] :as s}
           {:saved (merge (when (:resume opts) (read-edn state)) (when (seq (:urls opts)) {:urls (:urls opts)}))
            :start? true}]
      (if (nil? w)
        (let [start? (or start? (= :enter (first (reset-vals! ask nil))))]
          (if-let [[w addr] (open! saved start?)]
            (do (when claim (write-edn! claim {:block block :pid (.pid (java.lang.ProcessHandle/current)) :window (:id w) :address addr}))
                (recur (assoc s :w w :addr addr :title nil :start? false)))
            (do (show! {:status :no-chrome})
                (Thread/sleep 1000)
                (recur (assoc s :start? false)))))
        (let [ws (chrome-windows)
              now (some #(when (= (:id w) (:id %)) %) ws)]
          (cond
            ;; Chrome went away: wait for it, then adopt or open again.
            (nil? ws) (recur (assoc s :w nil :start? false))
            ;; Gone, but Chrome restarted between two looks and restored it
            ;; with its tabs under a new id: adopt that one.
            (and (nil? now) (adoptable ws (set (keep :window (claims (claims-dir)))) (assoc saved :window nil)))
            (recur (assoc s :w nil :start? false))
            ;; The helper answers and the window is gone: the person closed it.
            (nil? now) (do (log "window closed" (:id w))
                           (reset! done true)
                           (forget!)
                           ;; A resumed pane runs this from a shell, which would stay.
                           (when block (p/sh "rex" "--autostart=false" "--timeout" "3s" "block" "close" block))
                           (System/exit 0))
            :else
            (let [t (pane-title now)
                  sv {:urls (urls-of now) :window (:id now) :address addr}]
              (when (not= t title) (out (osc-title t)))
              (when (and (not= sv saved) (not (:incognito now))) (write-edn! state sv))
              (show! {:status :open :window now})
              (when (= :enter (first (reset-vals! ask nil))) (hub! {:op "window-focus" :windowId (:id now)}))
              (Thread/sleep 1000)
              (recur (assoc s :w now :title t :saved sv)))))))))
