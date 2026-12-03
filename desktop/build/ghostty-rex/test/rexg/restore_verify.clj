(ns rexg.restore-verify
  "Restore after a reboot, a crash or a power cut, end to end (T234): the
  client in a real Ghostty on the hidden test display (test-display) against
  a throwaway Rex server (rexmux.testserver, never yours). The day: the
  shipped startup session, a split of its shell tab made with Alt+Space w v
  and moved to a project directory, and a project session opened with
  Alt+Space p p. Then ends, each followed by a new server on the same state
  and a new client:
  - shutdown: SIGTERM reaches the panes' programs before the server, as when
    the system's last kill races Rex's final save;
  - power cut: everything dies by SIGKILL, the server first. Rex fsyncs its
    WAL after every change, so nothing it saved is unsynced; the files stay
    as the kill left them;
  - crash: kill -9 of the client and the server only, mid-use;
  - shutdown with rex-save (modules/engstrand/features/terminal-mux.scm),
    after an agent opened a pane through Rex's API, which the client did
    not make and so is not kept open: Rex gets its SIGTERM first.
  After each, every session, tab and pane is back in its place and
  directory, and each startup tab runs its program again.

    bb verify:restore [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") name (if (and detail (not ok)) (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 250) (recur (+ t 250))))))

(def ^:private api #'v/api)
(def ^:private td #'v/td)
(def ^:private start-window! #'v/start-window!)
(def ^:private stop-window! #'v/stop-window!)
(def ^:private resume-stubs! #'v/resume-stubs!)
(def ^:private desktop-stubs! #'v/desktop-stubs!)
(def ^:private rules #'v/rules)
(def ^:private capture #'v/capture)
(def ^:private view #'v/view)
(def ^:private keys! #'v/keys!)
(def ^:private window-rect #'v/window-rect)

(defn- sessions [s] (:sessions (api s "session.list")))

(defn- panes
  "Each tiled pane of window W: [label cwd]."
  [s sid w]
  (vec (for [b (get-in w [:layers 0 :blocks])]
         [(:label b) (get-in (api s "block.method" {:session_id sid :block_id (:block_id b) :method "process"}) [:child :cwd])])))

(defn shape
  "What must come back: each session's label, its tabs in order, each tab's
  label, split direction and panes with their directories."
  [s]
  (into (sorted-map)
        (for [{sid :session_id label :label} (sessions s)
              :let [vw (view s sid)]]
          [label (mapv (fn [w] [(:label w) (get-in w [:layers 0 :layout :split :direction]) (panes s sid w)])
                       (:windows vw))])))

(defn- tab-block [s sid label]
  (some #(when (= label (:label %)) (get-in % [:layers 0 :blocks 0 :block_id])) (:windows (view s sid))))

(defn- programs-back?
  "Whether each startup tab with a :command shows its program."
  [s startup]
  (let [sid (:session_id (some #(when (= "main" (:label %)) %) (sessions s)))]
    (every? (fn [{:keys [label command]}]
              (or (nil? command)
                  (when-let [b (tab-block s sid label)]
                    (str/includes? (str (capture s sid b)) (str "STUB " (first command))))))
            (:windows startup))))

(defn- program-pids
  "The pids of every program server S runs."
  [s]
  (mapv #(.pid ^java.lang.ProcessHandle %) (.toArray (.descendants (.toHandle ^Process (:proc (:proc s)))))))

(defn- sig! [sig pids] (when (seq pids) (apply p/sh "kill" (str "-" sig) (map str pids))))

(defn- shutdown!
  "The system's last kill, the programs' SIGTERM landing first."
  [s]
  (sig! "TERM" (program-pids s))
  (Thread/sleep 1000)
  (sig! "TERM" [(.pid ^Process (:proc (:proc s)))])
  (deref (:proc s) 10000 nil))

(defn- power-cut!
  "SIGKILL for all, the server first."
  [s]
  (ts/kill! s))

(defn- crash!
  "kill -9 of the server alone; its programs lose their terminals."
  [s]
  (sig! "KILL" [(.pid ^Process (:proc (:proc s)))])
  (deref (:proc s) 10000 nil))

(defn- rex-save-shutdown!
  "rex-save's stop, then the system's last kill: SIGTERM to the server, which
  saves and exits, and only then to what is left."
  [s]
  (let [progs (program-pids s)]
    (sig! "TERM" [(.pid ^Process (:proc (:proc s)))])
    (deref (:proc s) 10000 nil)
    (sig! "TERM" progs)))

(defn- setup!
  "The user's day, through the client: a split of the startup session's
  shell tab, moved to the project directory DEMO, and the project session."
  [s demo]
  (let [sid (:session_id (wait-for 20000 #(some (fn [x] (when (= "main" (:label x)) x)) (sessions s))))
        shell (wait-for 10000 #(tab-block s sid "shell"))
        tiles #(get-in (some (fn [w] (when (= "shell" (:label w)) w)) (:windows (view s sid))) [:layers 0 :blocks])]
    (wait-for 15000 window-rect)
    (Thread/sleep 1000)
    (keys! [:alt-space] "w" "v")
    (let [split (wait-for 8000 #(some (fn [b] (when (not= shell (:block_id b)) (:block_id b))) (tiles)))]
      (check! "Alt+Space w v splits the shell tab" split)
      (Thread/sleep 1500)
      (ts/rex! s "send" "-s" sid "-b" split (str "cd " demo "\n")))
    (keys! [:alt-space] "p" "p" "demo" [:key "Return"])
    (check! "Alt+Space p p opens the project session"
            (wait-for 15000 #(some (fn [x] (= "demo" (:label x))) (sessions s))))
    (keys! [:alt-space] [:key "Tab"] "`")
    sid))

(defn- agent-pane!
  "A pane an agent opens through Rex's API: Rex's default exit option."
  [s demo]
  (let [sid (:session_id (some #(when (= "main" (:label %)) %) (sessions s)))]
    (api s "session.new_window" {:session_id sid :window_label "agent" :focus false
                                 :layout {:block {:flavor "com.superlogical.terminal.shell" :label "agent"
                                                  :options {:shell (str (fs/which "bash")) :cwd demo}}}})))

(defn run!
  [root]
  (let [bin (doto (ts/stubs! (str root "/stubs")) (desktop-stubs! root))
        s0 (ts/start! {:root (str root "/srv") :restore true :path-prepend bin :config (rules)})
        _ (resume-stubs! bin (:root s0))
        config (str root "/ghostty-rex.edn")
        shipped (v/config! s0 config)
        startup (:startup shipped)
        demo (str (fs/path (:root s0) "projects" "demo"))
        s (atom s0)
        win (atom nil)]
    (td "--size" "1400x900" "start")
    (try
      (reset! win (start-window! @s root config))
      (setup! @s demo)
      (check! "before: every startup tab runs its program" (wait-for 20000 #(programs-back? @s startup)))
      ;; Long enough for anything that keeps the layout to see it.
      (Thread/sleep 6000)
      (doseq [[what end! before!] [["a shutdown that kills the programs first" shutdown!]
                                   ["a power cut" power-cut!]
                                   ["a crash of the client and the server" crash!]
                                   ["a shutdown with rex-save, an agent's pane too" rex-save-shutdown! agent-pane!]]]
        (when before! (before! @s demo) (Thread/sleep 3000))
        (let [want (shape @s)]
          (println "shape:" (pr-str want))
          (stop-window! @win)
          (end! @s)
          (reset! s (ts/start! {:root (:root @s) :restore true :path-prepend bin :config (rules)}))
          (reset! win (start-window! @s root config))
          (check! (str "after " what ": every session, tab and pane is back in place and directory")
                  (wait-for 30000 #(= want (shape @s))) (pr-str (try (shape @s) (catch Exception e (ex-message e)))))
          (check! (str "after " what ": every startup tab runs its program")
                  (wait-for 20000 #(programs-back? @s startup)))
          (Thread/sleep 6000)))
      (catch Throwable e (check! "no exception" false (ex-message e)))
      (finally
        (try (stop-window! @win) (catch Exception _))
        (td "stop")
        (try (ts/stop! @s) (catch Exception _))))
    (every? :ok @results)))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-restore-"}))
        ok (run! root)]
    (println (format "restore: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
