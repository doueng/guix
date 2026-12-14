(ns brygga.scrollback-verify
  "Alt+Space e, the pane's scrollback in the editor, closes silently (T490),
  in the windows mode on the hidden display against a throwaway Rex server.

  The scrollback opens in a float that closes with its editor. Closing it,
  with the text unchanged and with it edited, leaves the pane's tab as it
  was, its text untouched, and sends no error notification: before T490 each
  close showed 'block not found: block:<the float> (not_found)'."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.verify :as v]
            [brygga.windows-verify :as wv]
            [rexmux.testserver :as ts]))

(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "scrollback: " name) (if detail (str "- " detail) ""))
  ok)

(def ^:private in-display #'wv/in-display)
(def ^:private windows #'wv/windows)
(def ^:private wait-for #'wv/wait-for)
(def ^:private start-hub! #'wv/start-hub!)

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- view [s sid] (api s "session.view" {:session_id sid}))
(defn- layers [s sid w] (vec (for [x (:windows (view s sid)) :when (= w (:window_id x)) l (:layers x)] l)))
(defn- capture [s sid block] (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim")))
(defn- slurp? [f] (try (slurp f) (catch Exception _ "")))

(defn- echoes-since [echo from]
  (let [t (slurp? echo)] (subs t (min from (count t)))))

(defn- editor-stub!
  "A tern in BIN that records the file it was given, holds the float open
  until ROOT/editor-quit appears, and appends a line first when ROOT/edit
  exists, as an edit the person made."
  [bin root]
  (let [f (str bin "/tern")]
    (spit f (str "#!" (fs/which "snabb") "\n"
                 "(require '[babashka.fs :as fs])\n"
                 "(let [file (last *command-line-args*) root " (pr-str root) "]\n"
                 "  (spit (str root \"/editor-file\") (slurp file))\n"
                 "  (when (fs/exists? (str root \"/edit\")) (spit file \"an edit\\n\" :append true))\n"
                 "  (loop [n 0] (when (and (< n 300) (not (fs/exists? (str root \"/editor-quit\")))) (Thread/sleep 100) (recur (inc n))))\n"
                 "  (fs/delete-if-exists (str root \"/editor-quit\")))\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")))

(defn run! [root]
  (let [bin (ts/stubs! (str root "/stubs"))
        _ (editor-stub! bin root)
        s (ts/start! {:path-prepend bin :restore true})
        config (str root "/config.edn")
        _ (v/config! s config)
        _ (in-display "true")
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        echo (str root "/echo.txt")
        env (merge (v/client-env s root config)
                   {"WAYLAND_DISPLAY" wd "BRYGGA_WINDOWS_SOCKET" (str root "/hub.sock") "BRYGGA_WM" "sway"
                    "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_ECHO_FILE" echo "EDITOR" "tern"
                    "BRYGGA_PANES_MODE" "own" "BRYGGA_PANES_LOG" (str root "/panes.log")
                    "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))})
        do! (fn [& args] (apply ts/rex! s "-C" "brygga" "do" args))
        hub (start-hub! root env)]
    (try
      (let [sid (:session_id (wait-for 20000 #(some (fn [x] (when (= "main" (:label x)) x)) (:sessions (api s "session.list")))))
            _ (wait-for 20000 #(= 3 (count (windows))))
            t1 (:window_id (first (:windows (view s sid))))
            _ (api s "session.focus_window" {:session_id sid :window_id t1})
            pane (get-in (view s sid) [:windows 0 :focused_block_id])
            _ (ts/rex! s "send" "-s" sid "-b" pane "echo scrollback-marker\r")
            _ (wait-for 5000 #(str/includes? (capture s sid pane) "scrollback-marker"))
            before (capture s sid pane)]
        (Thread/sleep 1500)
        (doseq [[what edit?] [["unchanged" false] ["edited" true]]]
          (fs/delete-if-exists (str root "/editor-file"))
          (if edit? (spit (str root "/edit") "") (fs/delete-if-exists (str root "/edit")))
          (let [from (count (slurp? echo))]
            ;; The hub refuses commands until its engine has loaded them.
            (wait-for 20000 #(or (fs/exists? (str root "/editor-file"))
                                 (do (do! "mx.leader.e") (wait-for 3000 (fn [] (fs/exists? (str root "/editor-file")))))))
            (check! (str "Alt+Space e opens the scrollback in the editor (" what ")")
                    (str/includes? (slurp? (str root "/editor-file")) "scrollback-marker"))
            (check! (str "the float opens over the tab (" what ")")
                    (wait-for 5000 #(= 2 (count (layers s sid t1)))) (pr-str (layers s sid t1)))
            (Thread/sleep 1500)
            (spit (str root "/editor-quit") "")
            (check! (str "closing the editor closes the float (" what ")")
                    (wait-for 8000 #(= 1 (count (layers s sid t1)))) (pr-str (layers s sid t1)))
            (Thread/sleep 3000)
            (check! (str "the pane's text is untouched (" what ")")
                    (= before (capture s sid pane)) (pr-str (capture s sid pane)))
            (check! (str "and no notification follows (" what ")")
                    (str/blank? (echoes-since echo from)) (pr-str (echoes-since echo from)))))
        (check! "no scrollback file is left behind"
                (empty? (filter #(str/includes? (slurp? (str %)) "scrollback-marker")
                                (fs/glob "/tmp" "rexmux-scrollback-*.txt")))))
      (finally
        (p/destroy-tree hub)
        (in-display "pkill" "-f" (str "brygga-panes --open " root "/hub.sock"))
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-scrollback-"}))]
    (println "scrollback run in" root)
    (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))
    (p/sh "test-display" "--name" wv/display "stop")
    (let [failed (remove :ok @results)]
      (println (format "scrollback: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
