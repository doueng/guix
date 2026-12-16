(ns rex-chrome
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [session]
            [segel-ipc :as segel]))

(def program "rex-chrome")

(defn runtime-dir [] (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir")))

(defn claims-dir [] (or (System/getenv "REX_CHROME_CLAIMS") (str (runtime-dir) "/rex-chrome")))

(defn state-dir []
  (or (System/getenv "REX_CHROME_STATE") (str (System/getenv "HOME") "/.local/state/rex-chrome")))

(defn claim-file [dir block]
  (str dir "/" (str/replace (str block) #"[^A-Za-z0-9_.:-]" "_") ".edn"))

(defn new-state-file [] (str (state-dir) "/" (quot (System/currentTimeMillis) 1000) "-" (rand-int 100000) ".edn"))

(defn read-edn [f] (try (edn/read-string (slurp f)) (catch Exception _ nil)))

(defn write-edn! [f x]
  (fs/create-dirs (fs/parent f))
  (let [tmp (str f ".tmp")]
    (spit tmp (pr-str x))
    (fs/move tmp f {:replace-existing true :atomic-move true})))

(defn alive? [pid] (boolean (some-> pid long (java.lang.ProcessHandle/of) (.orElse nil) (.isAlive))))

(defn claims [dir]
  (if (fs/exists? dir)
    (vec (for [f (fs/glob dir "*.edn") :let [c (read-edn (str f))] :when (and (map? c) (alive? (:pid c)))] c))
    []))

(defn urls-of [w] (mapv :url (:tabs w)))

(defn adoptable [windows claimed saved]
  (let [free (remove #(or (:incognito %) (claimed (:id %)) (not= "normal" (:type % "normal"))) windows)]
    (or (some #(when (= (:window saved) (:id %)) %) free)
        (when (seq (:urls saved))
          (some #(when (= (:urls saved) (urls-of %)) %) free)))))

(defn new-address [before after title]
  (let [old (set (map :address before))
        fresh (remove #(old (:address %)) after)]
    (cond (= 1 (count fresh)) (:address (first fresh))
          (and (seq fresh) (seq title)) (let [m (filter #(str/starts-with? (str (:title %)) title) fresh)]
                                          (when (= 1 (count m)) (:address (first m)))))))

(defn active-title [w] (or (some #(when (:active %) (:title %)) (:tabs w)) ""))

(defn pane-title [w]
  (let [t (str/trim (str/replace (active-title w) #"[\x00-\x1f\x7f]" ""))]
    (if (str/blank? t) "Chrome" (subs t 0 (min 120 (count t))))))

(defn osc-title [t] (str "\u001b]2;" t "\u001b\\"))

(defn screen [{:keys [status window]}]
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

(def hub-port (parse-long (or (System/getenv "EXT_RELOAD_PORT") "7357")))

(defn hub! [m]
  (try (let [r (-> (http/post (str "http://127.0.0.1:" hub-port "/command")
                              {:headers {"x-ext-reload" "1" "content-type" "application/json"}
                               :body (json/generate-string m) :timeout 10000})
                   :body (json/parse-string true))]
         (when (:ok r) r))
       (catch Exception _ nil)))

(defn chrome-windows [] (:windows (hub! {:op "windows"})))

(defn session-env []
  (let [env (into {} (System/getenv))
        found (when-not (or (get env "SEGEL_SOCKET") (get env "SWAYSOCK"))
                (session/wayland-env))]
    (into {} (remove (comp nil? val))
          {"SWAYSOCK" (get env "SWAYSOCK")
           "SEGEL_SOCKET" (or (get env "SEGEL_SOCKET") (get found "SEGEL_SOCKET"))
           "WAYLAND_DISPLAY" (or (get env "WAYLAND_DISPLAY") (get found "WAYLAND_DISPLAY"))})))

(def env (delay (session-env)))

(defn wm-kind []
  (cond (= "none" (System/getenv "REX_CHROME_WM")) nil
        (get @env "SWAYSOCK") :sway
        (get @env "SEGEL_SOCKET") :segel))

(defn- wm-sh [& args] (apply p/sh {:extra-env @env} args))

(defn- sway-leaves [n]
  (if (seq (concat (:nodes n) (:floating_nodes n)))
    (mapcat sway-leaves (concat (:nodes n) (:floating_nodes n)))
    [n]))

(defn wm-chrome-windows []
  (try
    (case (wm-kind)
      :segel (binding [segel/*socket* (get @env "SEGEL_SOCKET")]
              (vec (for [c (segel/clients) :when (= "google-chrome" (:class c))]
                     {:address (:address c) :title (:title c)})))
      :sway (vec (for [n (sway-leaves (json/parse-string (:out (wm-sh "swaymsg" "-t" "get_tree")) true))
                       :when (and (:pid n) (re-find #"(?i)chrome" (str (:app_id n))))]
                   {:address (str (:id n)) :title (:name n) :focused (:focused n)}))
      [])
    (catch Exception _ [])))

(defn wm-focused-chrome []
  (try
    (case (wm-kind)
      :segel (binding [segel/*socket* (get @env "SEGEL_SOCKET")]
              (let [a (segel/active-window)]
                (when (= "google-chrome" (:class a)) (:address a))))
      :sway (some #(when (:focused %) (:address %)) (wm-chrome-windows))
      nil)
    (catch Exception _ nil)))

(defn start-chrome! []
  (when-not (chrome-windows)
    (p/process [(or (System/getenv "REX_CHROME_LAUNCHER") "chrome-unified")] {:out :discard :err :discard :extra-env @env})
    (loop [i 0]
      (when (and (< i 150) (nil? (chrome-windows)))
        (Thread/sleep 200)
        (recur (inc i))))))

(defn rex-up? []
  (let [addr (or (not-empty (System/getenv "REX_SERVER")) (str (runtime-dir) "/rex/server.sock"))
        path (str/replace addr #"^unix://" "")]
    (try (with-open [_ (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of path))] true)
         (catch Exception _ false))))

(defn address-of! [w before]
  (when (wm-kind)
   (or (loop [i 0]
        (or (new-address before (wm-chrome-windows) (active-title w))
            (when (< i 25) (Thread/sleep 200) (recur (inc i)))))
      (do (hub! {:op "window-focus" :windowId (:id w)})
          (loop [i 0]
            (Thread/sleep 150)
            (or (wm-focused-chrome) (when (< i 10) (recur (inc i)))))))))

(defn open! [saved start?]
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
        cur (atom {:status :opening})
        ask (atom nil)
        done (atom false)
        show! (fn [m] (when (not= m @cur) (reset! cur m) (out (screen m))))
        forget! (fn [] (fs/delete-if-exists state) (some-> claim fs/delete-if-exists))]
    (out (str (osc-title "Chrome") (screen @cur)))
    ;; Wait briefly before probing rex-up?: Rex sends SIGHUP on both pane close and server stop.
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
            (nil? ws) (recur (assoc s :w nil :start? false))
            (and (nil? now) (adoptable ws (set (keep :window (claims (claims-dir)))) (assoc saved :window nil)))
            (recur (assoc s :w nil :start? false))
            (nil? now) (do (log "window closed" (:id w))
                           (reset! done true)
                           (forget!)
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
