(ns brygga.tabkeys-e2e
  "Cmd+1 to Cmd+9 pick Rex's tabs, Cmd+9 the last, as in Chrome (T225).
  Each Cmd+N goes through roder's remaps (roder sim with remap.edn, as
  desktop/build/roder/e2e.bb does), which make it Ctrl+N, and what roder
  would emit is typed with wtype into the focused Rex window on the hidden
  test display (T200), against a throwaway Rex server with four tabs. The
  sidecar's tab/select-N takes Ctrl+N. Checked in the one-window mode, a
  Ghostty running bb attach, and in the windows mode, the hub with brygga-panes
  drawing a window per pane, where the tab's window must take the focus too.
  There, Super+Return (desktop/bin/mux-tab 1) from another app must go back
  to the tab left with no other tab focused or active on the way, a trace of
  sway's focus events and Rex's active_window_changed events, which hold
  every change however brief, and select tab 1 from Rex (T301).

    bb verify:tabkeys [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.verify :as v]
            [rexdrive :as rd]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "brygga-tabkeys")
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

(defn- roder-bin
  "This checkout's roder build, else the installed one; sim reads the remap
  file it is given, so either checks this checkout's remap.edn."
  []
  (let [local (str (fs/path checkout "desktop" "build" "roder" "zig-out" "bin" "roder"))]
    (if (fs/exists? local) local (some-> (fs/which "roder") str))))

(def ^:private modifiers {"LCtrl" "ctrl" "RCtrl" "ctrl" "LShift" "shift" "RShift" "shift"
                          "LAlt" "alt" "RAlt" "altgr" "LGui" "logo" "RGui" "logo"})

(defn emitted
  "What roder emits for the physical EVENTS (kanata-sim's text), as wtype
  arguments."
  [events]
  (let [{:keys [out err exit]} @(p/process [(roder-bin) "sim" "-c" (str checkout "/desktop/configs/keybindings/remap.edn")]
                                           {:in events :out :string :err :string})]
    (when-not (zero? exit) (throw (ex-info (str "roder sim: " err) {})))
    (vec (mapcat (fn [line]
                   (if-let [[_ ms] (re-matches #"t:(\d+)ms" line)]
                     (when (>= (parse-long ms) 5) ["-s" ms])
                     (when-let [[_ dir k] (re-matches #"out:(.)(.*)" line)]
                       (if-let [m (modifiers k)]
                         [(if (= dir "↓") "-M" "-m") m]
                         [(if (= dir "↓") "-P" "-p") (str/replace k #"^Kb" "")]))))
                 (str/split-lines out)))))

(defn- cmd!
  "Press Cmd+N on the keyboard, as roder would pass it on. Returns the wtype args."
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
                (pr-str {:roder args :active (active s sid) :want (get ids (dec want)) :focused (:title (focused))}))))))

(defn- moves!
  "Alt+Space t H and t L (T293): the Rex leader tree runs rex -C
  brygga do mx.leader.t_shift_h or t_shift_l, which must move the shown
  tab one place in Rex's order, keep it shown, and leave the windows' tab
  numbers in order: the moved tab's window is numbered by its new place."
  [s sid]
  (let [[a b c d] (tab-ids s sid)
        do! (fn [action] (let [{:keys [exit err]} (ts/rex! s "-C" "brygga" "do" action)]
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

(defn- focus-trace!
  "Record sway's window focus events on the test display, in order, into
  an atom; returns [atom stop!]. Read from sway's IPC socket itself, as
  brygga.place/events! does: swaymsg -m holds its events in a pipe's buffer."
  []
  (let [sock (str/trim (:out (in-display "printenv" "SWAYSOCK")))
        ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock))
        out (java.nio.channels.Channels/newOutputStream ch)
        in (java.io.DataInputStream. (java.nio.channels.Channels/newInputStream ch))
        le (fn [n] (let [b (java.nio.ByteBuffer/allocate 4)] (.order b java.nio.ByteOrder/LITTLE_ENDIAN) (.putInt b (int n)) (.array b)))
        payload (.getBytes "[\"window\"]" "UTF-8")
        seen (atom [])]
    (.write out (.getBytes "i3-ipc" "US-ASCII"))
    (.write out ^bytes (le (alength payload)))
    (.write out ^bytes (le 2))
    (.write out payload)
    (.flush out)
    (future
      (try
        (loop []
          (let [hdr (byte-array 14)
                _ (.readFully in hdr)
                n (.getInt (doto (java.nio.ByteBuffer/wrap hdr) (.order java.nio.ByteOrder/LITTLE_ENDIAN)) 6)
                body (byte-array n)]
            (.readFully in body)
            (let [ev (json/parse-string (String. body "UTF-8") true)]
              (when (= "focus" (:change ev))
                (swap! seen conj {:app (get-in ev [:container :app_id]) :title (get-in ev [:container :name])})))
            (recur)))
        (catch Exception _ nil)))
    [seen #(.close ch)]))

(defn- active-trace!
  "Record each tab Rex makes active, from its active_window_changed
  events, in order, however briefly: polling session.view misses a short
  flash of another tab. Returns [derefable stop!]; the trace starts with
  the tab active now."
  [s sid]
  (let [{:keys [events stop!]} (rd/events! s sid)
        now (active s sid)]
    [(delay (vec (dedupe (cons now (rd/active-windows @events))))) stop!]))

(defn- mux-tab!
  "Run desktop/bin/mux-tab N on the test display, as Super+Return (N 1)
  does, against server S and the hub's windows file beside SOCK."
  [s root n]
  (let [bin (str root "/mux-tab-bin")]
    (fs/create-dirs bin)
    (when-not (fs/exists? (str bin "/rex")) (fs/create-sym-link (str bin "/rex") (:bin s)))
    (apply in-display "env" "-u" "SEGEL_SOCKET"
           (str "PATH=" bin ":" (System/getenv "PATH")) (str "REX_SERVER=" (:address s))
           "BRYGGA_WM=sway" (str "BRYGGA_WINDOWS_SOCKET=" root "/hub.sock")
           [(str (fs/which "snabb")) (str checkout "/desktop/bin/mux-tab") (str n)])))

(defn- super-return!
  "Super+Return from another app (T301): with tab 2 shown and another app
  focused, mux-tab 1 goes back to tab 2 in one step. Rex's active tab must
  stay tab 2 throughout and every pane window that takes the focus must be
  tab 2's: a flash of tab 1 fails. Pressed again in Rex, it shows tab 1."
  [s sid root]
  (let [ids (tab-ids s sid)
        tab? (fn [n w] (and (= pane-class (:app w)) (str/starts-with? (str (:title w)) (str n " "))))
        other-app "dev.engstrand.T301Other"
        other (p/process {:out :discard :err :discard}
                         "test-display" "--name" display "exec" "--"
                         "ghostty" "--config-default-files=false" "--gtk-single-instance=false"
                         (str "--class=" other-app) "--window-decoration=false" "-e" "sleep" "600")]
    (try
      (ts/rex! s "-C" "brygga" "do" "mx.tab.select_2")
      (check! "Super+Return: tab 2 shown before leaving Rex"
              (wait-for 5000 #(and (= (get ids 1) (active s sid)) (tab? 2 (focused)))) (pr-str (focused)))
      (Thread/sleep 500)
      (in-display "swaymsg" (str "[app_id=\"" other-app "\"] focus"))
      (check! "Super+Return: another app has the focus" (wait-for 15000 #(= other-app (:app (focused)))) (pr-str (focused)))
      (Thread/sleep 800)
      (let [[focuses stop-f] (focus-trace!)
            [actives stop-a] (active-trace! s sid)
            _ (Thread/sleep 200)
            r (mux-tab! s root 1)
            landed (wait-for 4000 #(tab? 2 (focused)))
            _ (Thread/sleep 1500)
            _ (stop-a) _ (stop-f)
            panes (filter #(= pane-class (:app %)) @focuses)
            trace {:mux-tab (select-keys r [:exit :err]) :focus @focuses
                   :active (mapv #(inc (.indexOf ^java.util.List ids %)) @actives) :now (:title (focused))}]
        (spit (str root "/super-return-trace.edn") (pr-str trace))
        (check! "Super+Return from another app lands on tab 2, the tab left"
                (and landed (tab? 2 (focused)) (= (get ids 1) (active s sid))) (pr-str trace))
        (check! "Super+Return from another app shows no other tab on the way (focus and Rex's active tab)"
                (and (seq panes) (every? #(tab? 2 %) panes) (= [(get ids 1)] @actives)) (pr-str trace)))
      (mux-tab! s root 1)
      (check! "Super+Return again, in Rex, shows tab 1"
              (wait-for 4000 #(and (= (get ids 0) (active s sid)) (tab? 1 (focused))))
              (pr-str {:active (active s sid) :focused (focused)}))
      (finally
        (p/destroy-tree other) (deref other 3000 nil)
        (in-display "pkill" "-f" (str "class=" other-app))))))

(defn- past-the-end!
  "With the three startup tabs, tab 5 (rex do mx.tab.select_5, as Cmd+5
  and Alt+Space t 5 run it, then mux-tab 5) shows tab 3, the last, and
  focuses its window, with no notification: the hub writes what it would
  notify to BRYGGA_ECHO_FILE (T385)."
  [s sid root]
  (let [ids (tab-ids s sid)
        echo (str root "/echo.txt")
        on-3? #(and (= (peek ids) (active s sid)) (str/starts-with? (str (:title (focused))) "3 "))
        echoed #(if (fs/exists? echo) (slurp echo) "")]
    (check! "past the end: the session has three tabs" (= 3 (count ids)) (pr-str ids))
    (ts/rex! s "-C" "brygga" "do" "mx.tab.select_1")
    (wait-for 4000 #(= (first ids) (active s sid)))
    (let [before (echoed)
          {:keys [exit err]} (ts/rex! s "-C" "brygga" "do" "mx.tab.select_5")]
      (check! "past the end: tab 5 of three shows tab 3, with no notification"
              (and (zero? exit) (wait-for 4000 on-3?) (do (Thread/sleep 800) (= before (echoed))))
              (pr-str {:err err :active (active s sid) :focused (:title (focused)) :echoed (subs (echoed) (count before))})))
    (ts/rex! s "-C" "brygga" "do" "mx.tab.select_1")
    (wait-for 4000 #(str/starts-with? (str (:title (focused))) "1 "))
    (let [before (echoed)
          r (mux-tab! s root 5)]
      (check! "past the end: mux-tab 5 in Rex shows tab 3 and focuses its window, with no notification"
              (and (zero? (:exit r)) (wait-for 4000 on-3?) (do (Thread/sleep 800) (= before (echoed))))
              (pr-str {:err (:err r) :active (active s sid) :focused (:title (focused)) :echoed (subs (echoed) (count before))})))))

(defn- one-window! [s root config]
  (let [script (with-redefs [v/display display] (v/attach-script! s root config))
        win (p/process {:out (str root "/ghostty.log") :err (str root "/ghostty.log")}
                       "test-display" "--name" display "exec" "--"
                       "ghostty" "--config-default-files=false" (str "--config-file=" checkout "/desktop/configs/brygga/ghostty")
                       "--gtk-single-instance=false" (str "--class=" app-id) "--font-size=11" "--window-decoration=false"
                       "-e" script)]
    (try
      (let [sid (:session_id (wait-for 30000 #(session s "main")))]
        (check! "one window: the client makes the startup session" sid)
        (wait-for 15000 #(= 3 (count (tab-ids s sid))))
        (wait-for 15000 #(some (fn [w] (= app-id (:app w))) (sway-windows)))
        (Thread/sleep 1500)
        (let [{:keys [exit err]} (ts/rex! s "-C" "brygga" "do" "mx.tab.new")]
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
                 "\ncd '" here "' && exec '" (fs/which "snabb") "' -Xmx32m windows 2>>'" root "/hub.err'\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/hub.out") :err (str root "/hub.out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- windows-mode! [s root config]
  (let [wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        env (merge (with-redefs [v/display display] (v/client-env s root config))
                   {"WAYLAND_DISPLAY" wd "BRYGGA_WINDOWS_SOCKET" (str root "/hub.sock") "BRYGGA_WM" "sway"
                    "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_ECHO_FILE" (str root "/echo.txt") "BRYGGA_PANES_MODE" "own" "BRYGGA_PANES_LOG" (str root "/panes.log")
                    "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))})
        hub (start-hub! root env)
        panes #(filter (fn [w] (= pane-class (:app w))) (sway-windows))]
    (try
      (let [sid (:session_id (wait-for 30000 #(session s "main")))]
        (check! "windows: the hub makes the startup session" sid)
        (check! "windows: a window per startup tab" (wait-for 30000 #(= 3 (count (panes)))) (pr-str (map :title (panes))))
        (Thread/sleep 1500)
        (past-the-end! s sid root)
        (let [{:keys [exit err]} (ts/rex! s "-C" "brygga" "do" "mx.tab.new")]
          (check! "windows: rex do mx.tab.new opens a fourth tab and its window"
                  (and (zero? exit) (wait-for 15000 #(= 4 (count (panes))))) (str exit " " err " " (pr-str (map :title (panes))))))
        (Thread/sleep 1000)
        (let [{:keys [exit err]} (ts/rex! s "-C" "brygga" "do" "mx.tab.select_1")]
          (check! "windows: tab 1's window has the focus" (wait-for 5000 #(str/starts-with? (:title (focused)) "1 "))
                  (str exit " " err " " (pr-str (focused)))))
        (Thread/sleep 500)
        (presses! s sid "windows" (fn [n w] (and (= pane-class (:app w)) (str/starts-with? (str (:title w)) (str n " ")))))
        (super-return! s sid root)
        (moves! s sid))
      (finally
        (p/destroy-tree hub)
        (in-display "pkill" "-f" (str "class=" pane-class))
        (in-display "pkill" "-f" "brygga-panes --open")))))

(defn- phase!
  "Run F with a Rex server of its own, logs in ROOT/TAG: a client that went
  stays in Rex's client list a while, and rex -C brygga then names two."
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
  (when-not (roder-bin) (throw (ex-info "roder not found: make build NAME=roder, or install it" {})))
  (p/sh "test-display" "--name" display "--size" "1200x800" "start")
  (try
    (phase! root "one-window" one-window!)
    (phase! root "windows" windows-mode!)
    (finally (p/sh "test-display" "--name" display "stop")))
  (every? :ok @results))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-tabkeys-"}))
        ok (run! root)]
    (spit (str root "/results.edn") (pr-str @results))
    (println (format "tabkeys: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
