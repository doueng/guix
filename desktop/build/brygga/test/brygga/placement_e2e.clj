(ns brygga.placement-e2e
  "Rex's windows come back where they were (T225, W377), end to end: the
  windows-mode hub with brygga-panes against a throwaway Rex server, on the
  hidden test display (test-display's headless sway, T200).

  The day: Rex's windows on workspace 2, a stand-in for Chrome focused on
  workspace 1. Then Rex restarts twice while the person stays on Chrome:
  - restart: the hub and the pane windows die and the hub starts again;
  - reboot: the Rex server dies too and comes back on its saved state
    (Program Resume, T234), then the hub.
  After each, every Rex window is on workspace 2, the focus is still on
  Chrome and workspace 1 is still shown.

    bb verify:placement [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "brygga-placement")
(def class "dev.engstrand.RexPane")
(def chrome "test.chrome")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") name (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn- out [{:keys [out err]}] (str/trim (str out err)))

;; ---- the window manager ----

(defn- in-display [& argv] (apply p/sh "test-display" "--name" display "exec" "--" argv))

(defn- sway-wm
  "test-display's sway: each window is {:id :class :ws :focused}."
  []
  (in-display "true")
  (let [wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        sock (str/trim (:out (in-display "sh" "-c" "printf %s \"$SWAYSOCK\"")))
        msg (fn [& args] (apply in-display "swaymsg" args))]
    {:name "sway"
     :env {"WAYLAND_DISPLAY" wd "SWAYSOCK" sock "BRYGGA_WM" "sway"}
     :windows (fn []
                (let [t (json/parse-string (:out (msg "-t" "get_tree")) true)]
                  (vec (for [ws (tree-seq map? :nodes t) :when (= "workspace" (:type ws))
                             n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) ws) :when (:app_id n)]
                         {:id (str (:id n)) :class (:app_id n) :ws (:name ws) :focused (:focused n)}))))
     :shown-ws (fn [] (some #(when (:focused %) (:name %)) (json/parse-string (:out (msg "-t" "get_workspaces")) true)))
     :move! (fn [w ws] (msg (str "[con_id=" (:id w) "] move container to workspace number " ws)))
     :show-ws! (fn [ws] (msg (str "workspace number " ws)))
     :focus! (fn [w] (msg (str "[con_id=" (:id w) "] focus")))
     :spawn (fn [argv env] (apply p/process {:out :discard :err (or (get env "PLACEMENT_ERR") :discard) :extra-env (merge env {"WAYLAND_DISPLAY" wd})} argv))
     :stop! (fn [] (p/sh "test-display" "--name" display "stop"))}))

(defn- rex-windows [wm] (filter #(and (= class (:class %)) (not (str/starts-with? (str (:ws %)) "special"))) ((:windows wm))))
(defn- all-rex [wm] (filter #(= class (:class %)) ((:windows wm))))
(defn- focused [wm] (some #(when (:focused %) %) ((:windows wm))))

(defn- start-hub!
  "The hub as Super+Return starts it: bb windows from this
  checkout, its brygga-panes drawing the windows."
  [wm root env]
  ((:spawn wm) [(str (fs/which "snabb")) "--config" (str here "/bb.edn") "-Xmx32m" "windows"]
               (assoc env "BRYGGA_LOG" (str root "/hub-" (:name wm) ".log") "PLACEMENT_ERR" (str root "/hub-" (:name wm) ".err"))))

(defn- stop-hub!
  "The hub and its pane windows die, as at a crash or logout."
  [hub sock]
  (p/destroy-tree hub)
  (p/sh "pkill" "-f" (str "brygga-panes --open " sock))
  ;; Gone before the next hub asks: a dying one would take its first window.
  (wait-for 5000 #(not (zero? (:exit (p/sh "pgrep" "-f" (str "brygga-panes --open " sock)))))))

(defn- placed?
  "N Rex windows, shown or hidden."
  [wm n]
  (let [ws (all-rex wm)] (when (<= n (count ws)) ws)))

(defn- check-back! [wm what]
  (let [ws (wait-for 30000 #(placed? wm 3))
        f (focused wm)
        tag (str (:name wm) ": after " what)]
    (check! (str tag ", the three startup tabs have windows again") ws (pr-str (map (juxt :class :ws) (all-rex wm))))
    ;; Let the hub place them; a move after the windows map would show here.
    (Thread/sleep 2500)
    (let [ws (rex-windows wm)]
      (check! (str tag ", every shown Rex window is back on workspace 2")
              (and (seq ws) (every? #(= "2" (:ws %)) ws)) (pr-str (map (juxt :id :ws) (all-rex wm)))))
    (check! (str tag ", focus stays on Chrome") (= chrome (:class (focused wm))) (pr-str (select-keys (focused wm) [:class :ws])))
    (check! (str tag ", workspace 1 is still shown") (= "1" ((:shown-ws wm))) ((:shown-ws wm)))
    f))

(defn- run-on! [wm root]
  (let [bin (ts/stubs! (str root "/stubs-" (:name wm)))
        srv (str root "/srv-" (:name wm))
        s (atom (ts/start! {:root srv :restore true :path-prepend bin}))
        config (str root "/config-" (:name wm) ".edn")
        _ (v/config! @s config)
        sock (str root "/hub-" (:name wm) ".sock")
        env #(merge (ts/env @s)
                    {"PATH" (v/session-path (get (ts/env @s) "PATH")) "BRYGGA_CONFIG" config "BRYGGA_RENDER" (v/render-bin)}
                    {"BRYGGA_WINDOWS_SOCKET" sock "BRYGGA_PANES_MODE" "own"
                     "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))
                     "BRYGGA_PANES_LOG" (str root "/panes-" (:name wm) ".log")}
                    (:env wm))
        hub (atom (start-hub! wm root (env)))
        chrome-proc (atom nil)]
    (try
      (check! (str (:name wm) ": the hub opens a window per startup tab") (wait-for 30000 #(placed? wm 3))
              (pr-str ((:windows wm))))
      (Thread/sleep 1500)
      ;; Rex goes to workspace 2, by hand, as the person keeps it.
      (doseq [w (rex-windows wm)] ((:move! wm) w 2))
      (check! (str (:name wm) ": Rex's windows moved to workspace 2")
              (wait-for 5000 #(let [ws (rex-windows wm)] (and (seq ws) (every? (fn [w] (= "2" (:ws w))) ws)))) (pr-str (map (juxt :id :ws) (rex-windows wm))))
      ;; Chrome, focused on workspace 1.
      ((:show-ws! wm) 1)
      (reset! chrome-proc ((:spawn wm) ["ghostty" "--gtk-single-instance=false" (str "--class=" chrome) "-e" "sleep" "100000"] {}))
      (check! (str (:name wm) ": Chrome is focused on workspace 1")
              (wait-for 15000 #(let [f (focused wm)] (and (= chrome (:class f)) (= "1" (:ws f)))))
              (pr-str (focused wm)))
      (Thread/sleep 1500)
      ;; A restart: the hub and its windows die, a new hub starts.
      (stop-hub! @hub sock)
      (wait-for 10000 #(empty? (all-rex wm)))
      (reset! hub (start-hub! wm root (env)))
      (check-back! wm "a restart")
      ;; A reboot: the server dies too and comes back on its state.
      (stop-hub! @hub sock)
      (ts/kill! @s)
      (wait-for 10000 #(empty? (all-rex wm)))
      (reset! s (ts/start! {:root srv :restore true :path-prepend bin}))
      (reset! hub (start-hub! wm root (env)))
      (check-back! wm "a reboot")
      (finally
        (stop-hub! @hub sock)
        (some-> @chrome-proc p/destroy-tree)
        (try (ts/stop! @s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-placement-"}))]
    (println "placement run in" root)
    (let [wm (try (sway-wm)
                  (catch Throwable e (check! "sway: the window manager starts" false (ex-message e)) nil))]
      (when wm
        (try (run-on! wm root)
             (catch Throwable e (check! "sway: the run" false (or (ex-message e) (str e))))
             (finally ((:stop! wm))))))
    (let [failed (remove :ok @results)]
      (spit (str root "/results.edn") (pr-str @results))
      (println (format "placement: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
