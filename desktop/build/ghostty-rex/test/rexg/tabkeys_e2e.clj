(ns rexg.tabkeys-e2e
  "Cmd+1 to Cmd+9 pick Rex's tabs, Cmd+9 the last, as in Chrome (T225).
  Each Cmd+N goes through keyway's remaps (keyway sim with remap.edn, as
  desktop/build/keyway/e2e.bb does), which make it Ctrl+N, and what keyway
  would emit is typed with wtype into the focused Rex window on the hidden
  test display (T200), against a throwaway Rex server with four tabs. The
  sidecar's tab/select-N takes Ctrl+N. Checked in the one-window mode, a
  Ghostty running bb attach, and in the windows mode, the hub with rexg-panes
  drawing a window per pane, where the tab's window must take the focus too.

    bb verify:tabkeys [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "ghostty-rex-tabkeys")
(def app-id "dev.engstrand.Rex.tabkeys")
(def pane-class "dev.engstrand.RexPane")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "tabkeys: " name) (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn- in-display [& argv] (apply p/sh "test-display" "--name" display "exec" "--" argv))

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- session [s label] (some #(when (= label (:label %)) %) (:sessions (api s "session.list"))))
(defn- view [s sid] (api s "session.view" {:session_id sid}))
(defn- tab-ids [s sid] (mapv :window_id (:windows (view s sid))))
(defn- active [s sid] (:active_window_id (view s sid)))

(defn- keyway-bin
  "This checkout's keyway build, else the installed one; sim reads the remap
  file it is given, so either checks this checkout's remap.edn."
  []
  (let [local (str (fs/path checkout "desktop" "build" "keyway" "zig-out" "bin" "keyway"))]
    (if (fs/exists? local) local (some-> (fs/which "keyway") str))))

(def ^:private modifiers {"LCtrl" "ctrl" "RCtrl" "ctrl" "LShift" "shift" "RShift" "shift"
                          "LAlt" "alt" "RAlt" "altgr" "LGui" "logo" "RGui" "logo"})

(defn emitted
  "What keyway emits for the physical EVENTS (kanata-sim's text), as wtype
  arguments."
  [events]
  (let [{:keys [out err exit]} @(p/process [(keyway-bin) "sim" "-c" (str checkout "/desktop/configs/keybindings/remap.edn")]
                                           {:in events :out :string :err :string})]
    (when-not (zero? exit) (throw (ex-info (str "keyway sim: " err) {})))
    (vec (mapcat (fn [line]
                   (if-let [[_ ms] (re-matches #"t:(\d+)ms" line)]
                     (when (>= (parse-long ms) 5) ["-s" ms])
                     (when-let [[_ dir k] (re-matches #"out:(.)(.*)" line)]
                       (if-let [m (modifiers k)]
                         [(if (= dir "↓") "-M" "-m") m]
                         [(if (= dir "↓") "-P" "-p") (str/replace k #"^Kb" "")]))))
                 (str/split-lines out)))))

(defn- cmd!
  "Press Cmd+N on the keyboard, as keyway would pass it on. Returns the wtype args."
  [n]
  (let [args (emitted (str "d:lmet t:10 d:" n " t:10 u:" n " t:10 u:lmet t:100"))]
    (apply in-display "wtype" "-k" "Shift_L" "-s" "150" args)
    args))

(defn- sway-windows []
  (let [t (json/parse-string (:out (in-display "swaymsg" "-t" "get_tree")) true)]
    (vec (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (:app_id n)]
           {:app (:app_id n) :title (:name n) :focused (:focused n)}))))

(defn- focused [] (some #(when (:focused %) %) (sway-windows)))

(defn- presses!
  "Cmd+2, Cmd+4, Cmd+2 and Cmd+9 with four tabs; each must show its tab, and
  WINDOW?, when given, must hold for the tab's number and the focused window."
  [s sid mode window?]
  (let [ids (tab-ids s sid)]
    (check! (str mode ": the session has four tabs") (= 4 (count ids)) (pr-str ids))
    (doseq [[n want what] [[2 2 "Cmd+2 shows tab 2"] [4 4 "Cmd+4 shows tab 4"]
                           [2 2 "Cmd+2 again"] [9 4 "Cmd+9 shows the last tab, 4"]]]
      (let [args (cmd! n)
            ok (wait-for 4000 #(and (= (get ids (dec want)) (active s sid))
                                    (or (nil? window?) (window? want (focused)))))]
        (check! (str mode ": " what) ok
                (pr-str {:keyway args :active (active s sid) :want (get ids (dec want)) :focused (:title (focused))}))))))

(defn- moves!
  "Alt+Space t H and t L (T293): Hyprland's leader submap runs rex -C
  ghostty-rex do mx.leader.t_shift_h or t_shift_l, which must move the shown
  tab one place in Rex's order, keep it shown, and leave the windows' tab
  numbers in order: the moved tab's window is numbered by its new place."
  [s sid]
  (let [[a b c d] (tab-ids s sid)
        do! (fn [action] (let [{:keys [exit err]} (ts/rex! s "-C" "ghostty-rex" "do" action)]
                           (when-not (zero? exit) (str action ": " err))))
        titled? (fn [n] (wait-for 5000 #(str/starts-with? (str (:title (focused))) (str n " "))))
        numbers #(sort (keep (fn [w] (when (= pane-class (:app w)) (re-find #"^\d+" (str (:title w))))) (sway-windows)))]
    (do! "mx.tab.select_2")
    (wait-for 4000 #(= b (active s sid)))
    (doseq [[action want n what] [["mx.leader.t_shift_l" [a c b d] 3 "t L moves tab 2 to 3"]
                                  ["mx.leader.t_shift_l" [a c d b] 4 "t L again moves it last"]
                                  ["mx.leader.t_shift_l" [a c d b] 4 "t L on the last tab leaves the order"]
                                  ["mx.leader.t_shift_h" [a c b d] 3 "t H moves it back to 3"]
                                  ["mx.leader.t_shift_h" [a b c d] 2 "t H moves it to 2"]
                                  ["mx.leader.t_shift_h" [b a c d] 1 "t H moves it first"]
                                  ["mx.leader.t_shift_h" [b a c d] 1 "t H on the first tab leaves the order"]]]
      (let [err (do! action)
            ok (wait-for 5000 #(and (= want (tab-ids s sid)) (= b (active s sid))))]
        (check! (str "windows: " what) (and (nil? err) ok (titled? n) (= (map str (range 1 5)) (numbers)))
                (pr-str {:err err :tabs (tab-ids s sid) :want want :active (active s sid)
                         :focused (:title (focused)) :numbers (numbers)}))))))

(defn- one-window! [s root config]
  (let [script (with-redefs [v/display display] (v/attach-script! s root config))
        win (p/process {:out (str root "/ghostty.log") :err (str root "/ghostty.log")}
                       "test-display" "--name" display "exec" "--"
                       "ghostty" "--config-default-files=false" (str "--config-file=" checkout "/desktop/configs/ghostty-rex/ghostty")
                       "--gtk-single-instance=false" (str "--class=" app-id) "--font-size=11" "--window-decoration=false"
                       "-e" script)]
    (try
      (let [sid (:session_id (wait-for 30000 #(session s "main")))]
        (check! "one window: the client makes the startup session" sid)
        (wait-for 15000 #(= 3 (count (tab-ids s sid))))
        (wait-for 15000 #(some (fn [w] (= app-id (:app w))) (sway-windows)))
        (Thread/sleep 1500)
        (let [{:keys [exit err]} (ts/rex! s "-C" "ghostty-rex" "do" "mx.tab.new")]
          (check! "one window: rex do mx.tab.new opens a fourth tab"
                  (and (zero? exit) (wait-for 10000 #(= 4 (count (tab-ids s sid))))) err))
        (in-display "swaymsg" (str "[app_id=\"" app-id "\"] focus"))
        (Thread/sleep 800)
        (presses! s sid "one window" nil)
        sid)
      (finally
        (p/destroy-tree win) (deref win 3000 nil)
        (in-display "pkill" "-f" (str "class=" app-id))
        (Thread/sleep 1000)))))

(defn- start-hub! [root env]
  (let [f (str root "/hub.sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec '" (fs/which "bb") "' -Xmx32m windows 2>>'" root "/hub.err'\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/hub.out") :err (str root "/hub.out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- windows-mode! [s root config]
  (let [wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        env (merge (with-redefs [v/display display] (v/client-env s root config))
                   {"WAYLAND_DISPLAY" wd "GHOSTTY_REX_WINDOWS_SOCKET" (str root "/hub.sock") "GHOSTTY_REX_WM" "sway"
                    "REXG_LOG" (str root "/hub.log") "GHOSTTY_REX_PANES" "own" "REXG_PANES_LOG" (str root "/panes.log")
                    "REXG_PANES" (str (fs/path (fs/parent (v/render-bin)) "rexg-panes"))})
        hub (start-hub! root env)
        panes #(filter (fn [w] (= pane-class (:app w))) (sway-windows))]
    (try
      (let [sid (:session_id (wait-for 30000 #(session s "main")))]
        (check! "windows: the hub makes the startup session" sid)
        (check! "windows: a window per startup tab" (wait-for 30000 #(= 3 (count (panes)))) (pr-str (map :title (panes))))
        (Thread/sleep 1500)
        (let [{:keys [exit err]} (ts/rex! s "-C" "ghostty-rex" "do" "mx.tab.new")]
          (check! "windows: rex do mx.tab.new opens a fourth tab and its window"
                  (and (zero? exit) (wait-for 15000 #(= 4 (count (panes))))) (str exit " " err " " (pr-str (map :title (panes))))))
        (Thread/sleep 1000)
        (let [{:keys [exit err]} (ts/rex! s "-C" "ghostty-rex" "do" "mx.tab.select_1")]
          (check! "windows: tab 1's window has the focus" (wait-for 5000 #(str/starts-with? (:title (focused)) "1 "))
                  (str exit " " err " " (pr-str (focused)))))
        (Thread/sleep 500)
        (presses! s sid "windows" (fn [n w] (and (= pane-class (:app w)) (str/starts-with? (str (:title w)) (str n " ")))))
        (moves! s sid))
      (finally
        (p/destroy-tree hub)
        (in-display "pkill" "-f" (str "class=" pane-class))
        (in-display "pkill" "-f" "rexg-panes --open")))))

(defn- phase!
  "Run F with a Rex server of its own, logs in ROOT/TAG: a client that went
  stays in Rex's client list a while, and rex -C ghostty-rex then names two."
  [root tag f]
  (let [dir (str root "/" tag)
        _ (fs/create-dirs dir)
        bin (ts/stubs! (str dir "/stubs"))
        s (ts/start! {:path-prepend bin})
        config (str dir "/config.edn")]
    (try
      (v/config! s config)
      (f s dir config)
      (catch Throwable e (check! (str tag ": no exception") false (or (ex-message e) (str e))))
      (finally (try (ts/stop! s) (catch Exception _ nil))))))

(defn run! [root]
  (when-not (keyway-bin) (throw (ex-info "keyway not found: make build NAME=keyway, or install it" {})))
  (p/sh "test-display" "--name" display "--size" "1200x800" "start")
  (try
    (phase! root "one-window" one-window!)
    (phase! root "windows" windows-mode!)
    (finally (p/sh "test-display" "--name" display "stop")))
  (every? :ok @results))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-tabkeys-"}))
        ok (run! root)]
    (spit (str root "/results.edn") (pr-str @results))
    (println (format "tabkeys: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
