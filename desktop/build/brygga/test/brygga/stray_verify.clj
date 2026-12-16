(ns brygga.stray-verify
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def display "brygga-stray")
(def class "dev.engstrand.RexPane")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "stray: " name) (if (and detail (not ok)) (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn- in-display [& argv] (apply p/sh "test-display" "--name" display "exec" "--" argv))

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- session [s label] (some #(when (= label (:label %)) %) (:sessions (api s "session.list"))))
(defn- view [s sid] (api s "session.view" {:session_id sid}))

(defn- floating-blocks
  [s sid]
  (vec (for [w (:windows (view s sid)) l (:layers w) :when (= "floating" (:kind l)) b (:blocks l)]
         (:block_id b))))

(defn- pair-blocks
  [s sid]
  (vec (for [w (:windows (view s sid)) l (:layers w) b (:blocks l)
             :when (str/starts-with? (str (:label b)) "tern-pair:")]
         (:block_id b))))

(defn- first-tile
  [s sid]
  (first (for [w (:windows (view s sid)) l (:layers w) :when (not= "floating" (:kind l)) b (:blocks l)]
           (:block_id b))))

(defn- pair!
  [s sid owner]
  (ts/rex! s "--autostart=false" "split" "-s" sid "-b" owner "--split=below" "--ratio" "25" "--focus=false"
           "--shell=none" "--label" (str "tern-pair:11:" owner) "--json" "--" "tern" "--attach" "/nonexistent/pair.sock"))

(defn- windows
  []
  (let [t (json/parse-string (:out (in-display "swaymsg" "-t" "get_tree")) true)]
    (vec (sort (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (= class (:app_id n))]
                 (str (:name n)))))))

(defn- start-hub!
  [root env n]
  (let [f (str root "/hub" n ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec '" (fs/which "snabb") "' -Xmx32m windows 2>>'" root "/hub.err'\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/hub.out") :err (str root "/hub.out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- editor-stub!
  [bin]
  (let [f (str (fs/path bin "tern"))]
    (spit f (str "#!" (fs/which "snabb") "\n(println \"STUB tern\" (first *command-line-args*))\n(flush)\n(Thread/sleep 100000000)\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")))

(defn- save-and-stop!
  [s]
  (let [h (.toHandle ^Process (:proc (:proc s)))
        progs (mapv #(.pid ^java.lang.ProcessHandle %) (.toArray (.descendants h)))]
    (p/sh "kill" "-TERM" (str (.pid h)))
    (deref (:proc s) 10000 nil)
    (when (seq progs) (apply p/sh "kill" "-TERM" (map str progs)))))

(defn run! [root]
  (let [bin (doto (ts/stubs! (str root "/stubs")) editor-stub!)
        rules (#'v/rules)
        s0 (ts/start! {:root (str root "/srv") :restore true :path-prepend bin :config rules})
        config (str root "/config.edn")
        _ (v/config! s0 config)
        s (atom s0)
        env! (fn []
               (in-display "true")
               (let [wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
                     wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))]
                 (merge (v/client-env @s root config)
                        {"WAYLAND_DISPLAY" wd "BRYGGA_WINDOWS_SOCKET" (str root "/hub.sock") "BRYGGA_WM" "sway"
                         "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_PANES_MODE" "ghostty"
                         "BRYGGA_ECHO_FILE" (str root "/echo.txt")})))
        hub (atom (start-hub! root (env!) 1))]
    (try
      (let [sid (:session_id (wait-for 20000 #(session @s "main")))
            _ (check! "the hub makes the startup session" sid)
            tabs (wait-for 30000 #(let [w (windows)] (when (= 3 (count w)) w)))
            _ (check! "each startup tab opens a window" tabs (pr-str (windows)))
            _ (Thread/sleep 3000)
            want (windows)]
        (println "startup windows:" (pr-str want))
        (in-display "swaymsg" "[title=\"^1 \"] focus")
        (ts/rex! @s "-C" "brygga" "do" "mx.tab.select_1")
        (Thread/sleep 1000)
        (ts/rex! @s "-C" "brygga" "do" "mx.pane.scrollback")
        (let [float (wait-for 15000 #(first (floating-blocks @s sid)))]
          (check! "copy mode floats the scrollback helper" float)
          (check! "the float has a window of its own" (wait-for 15000 #(= (inc (count want)) (count (windows)))) (pr-str (windows)))
          (pair! @s sid (first-tile @s sid))
          (check! "a Tern pair's bottom pane is split" (wait-for 10000 #(seq (pair-blocks @s sid))) (pr-str (view @s sid)))
          (check! "the pair's pane has a window of its own" (wait-for 15000 #(= (+ 2 (count want)) (count (windows)))) (pr-str (windows)))
          (Thread/sleep 2000)
          (p/destroy-tree @hub)
          (p/sh "test-display" "--name" display "stop")
          (save-and-stop! @s)
          (reset! s (ts/start! {:root (:root @s) :restore true :path-prepend bin :config rules}))
          (reset! hub (start-hub! root (env!) 2))
          (check! "after the restart the startup tabs have windows again"
                  (wait-for 30000 #(= (count want) (count (windows)))) (pr-str (windows)))
          (let [seen (loop [t 0 most []] (if (< t 10000) (let [w (windows)] (Thread/sleep 250) (recur (+ t 250) (if (> (count w) (count most)) w most))) most))]
            (check! "no extra window maps while the hub settles" (<= (count seen) (count want)) (pr-str seen)))
          (check! "after the restart the windows are exactly the startup tabs" (wait-for 5000 #(= want (windows))) (pr-str {:want want :have (windows)}))
          (check! "the helper's restored float is gone from Rex" (empty? (floating-blocks @s sid)) (pr-str (floating-blocks @s sid)))
          (check! "the pair's restored pane is gone from Rex, not replaced"
                  (and (empty? (pair-blocks @s sid)) (= want (windows))) (pr-str {:pairs (pair-blocks @s sid) :windows (windows)}))))
      (catch Throwable e (check! "no exception" false (or (ex-message e) (str e))))
      (finally
        (p/destroy-tree @hub)
        (p/sh "test-display" "--name" display "stop")
        (try (ts/stop! @s) (catch Exception _ nil))))
    (every? :ok @results)))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-stray-"}))
        ok (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))]
    (println (format "stray: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
