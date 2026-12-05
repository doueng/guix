(ns rexg.shell-verify
  "Every new Rex tab and pane runs cljsh (T328), on the hidden test display
  (test-display, a headless sway) against a throwaway Rex server whose HOME
  has the login profile Guix Home ships: its PATH, then
  desktop/build/home/rex-cljsh.bash_profile, which modules/engstrand/features/
  shell.scm adds to ~/.bash_profile.

  Rex starts a tab that asks for no shell in the account's login shell, bash,
  whatever its $SHELL says; ghostty-rex asks for its :shell, cljsh, but the
  Rex phone app, rex new and rex api do not. Checks, with the shipped config's
  windows-mode hub on the display: the startup shell tab, a new tab (Alt+Space
  t n, rex -C ghostty-rex do mx.leader.t_n), a split (Alt+Space w v), a tab
  that rex api's session.new_window opens in the shown session without a
  shell, as the phone app does, and which the hub opens a window for, and a
  session that rex new makes, each run cljsh.

    bb verify:shell [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rexg.names :as names]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "ghostty-rex-shell")
(def class "dev.engstrand.RexPane")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "shell: " name) (if detail (str "- " detail) ""))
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
(defn- blocks [s sid]
  (set (keep :block_id (tree-seq coll? seq (:windows (api s "session.view" {:session_id sid}))))))
(defn- program
  "The program in BLOCK's foreground as a person names it: cljsh by its
  argv0, since Rex's name for it is fbb."
  [s sid block]
  (names/program (:foreground (api s "block.method" {:session_id sid :block_id block :method "process"}))))

(defn- windows []
  (let [t (json/parse-string (:out (in-display "swaymsg" "-t" "get_tree")) true)]
    (vec (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (= class (:app_id n))]
           (:name n)))))

(def fragment (str (fs/path checkout "desktop" "build" "home" "rex-cljsh.bash_profile")))

(defn home-profile!
  "Server S's HOME gets the login profile Home ships: PATH with the stubs and
  the Home profile's bin (where cljsh is), then the Rex fragment when this
  checkout has it."
  [s]
  (let [bin (str (fs/parent (fs/which "cljsh")))]
    (spit (str (fs/path (:root s) ".bash_profile"))
          (str "export PATH=" (:path-prepend s) ":" bin ":$PATH\n"
               (when (fs/exists? fragment) (slurp fragment))))))

(defn- new-block
  "The block of session SID that BEFORE lacks, once it runs a program."
  [s sid before]
  (wait-for 10000 #(first (remove before (blocks s sid)))))

(defn- runs-cljsh! [what s sid block]
  (check! (str what " runs cljsh")
          (and block (wait-for 15000 #(= "cljsh" (program s sid block))))
          (when block (str "runs " (try (program s sid block) (catch Exception e (ex-message e)))))))

(defn run! [root]
  (let [bin (ts/stubs! (str root "/stubs"))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        shipped (v/config! s config)
        _ (home-profile! s)
        _ (in-display "true")
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        env (merge (v/client-env s root config)
                   {"WAYLAND_DISPLAY" wd "GHOSTTY_REX_WINDOWS_SOCKET" (str root "/hub.sock") "GHOSTTY_REX_WM" "sway"
                    "REXG_LOG" (str root "/hub.log") "GHOSTTY_REX_PANES" "own" "REXG_PANES_LOG" (str root "/panes.log")
                    "REXG_PANES" (str (fs/path (fs/parent (v/render-bin)) "rexg-panes"))})
        hub-sh (str root "/hub.sh")
        _ (spit hub-sh (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                            "\ncd '" here "' && exec '" (fs/which "bb") "' -Xmx32m windows 2>>'" root "/hub.err'\n"))
        _ (fs/set-posix-file-permissions hub-sh "rwxr-xr-x")
        hub (p/process {:out (str root "/hub.out") :err (str root "/hub.out")}
                       "test-display" "--name" display "exec" "--" "dbus-run-session" "--" hub-sh)
        do! (fn [& args] (apply ts/rex! s "-C" "ghostty-rex" "do" args))]
    (check! (str "the shipped config's :shell is cljsh") (= "cljsh" (:shell shipped)) (pr-str (:shell shipped)))
    (try
      (let [sid (:session_id (wait-for 20000 #(session s "main")))
            _ (check! "the hub makes the startup session" sid)
            _ (wait-for 20000 #(= 3 (count (windows))))
            first-tab (get-in (api s "session.view" {:session_id sid}) [:windows 0 :focused_block_id])]
        (runs-cljsh! "the startup shell tab" s sid first-tab)
        (let [before (blocks s sid)]
          (do! "mx.leader.t_n")
          (runs-cljsh! "a new tab (Alt+Space t n)" s sid (new-block s sid before)))
        (let [before (blocks s sid)]
          (do! "mx.leader.w_v")
          (runs-cljsh! "a split (Alt+Space w v)" s sid (new-block s sid before)))
        (let [before (blocks s sid)
              n (count (windows))]
          ;; As the Rex phone app opens a tab: a shell block with no options.
          (api s "session.new_window" {:session_id sid :label "phone"
                                        :layout {:block {:flavor "com.superlogical.terminal.shell"}}})
          (runs-cljsh! "a tab rex api opens with no shell, as the phone app does" s sid (new-block s sid before))
          (check! "the hub opens a window for it" (wait-for 10000 #(> (count (windows)) n)) (pr-str (windows))))
        (in-display "grim" (str root "/tabs.png"))
        (let [{:keys [out]} (ts/rex! s "new" "cli" "--json")
              sid2 (:session_id (json/parse-string out true))]
          (runs-cljsh! "a session rex new makes" s sid2 (first (blocks s sid2)))))
      (finally
        (p/destroy-tree hub)
        (in-display "pkill" "-f" "rexg-panes --open")
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-shell-"}))]
    (println "shell run in" root)
    (p/sh "test-display" "--name" display "--size" "1400x900" "start")
    (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))
    (p/sh "test-display" "--name" display "stop")
    (let [failed (remove :ok @results)]
      (println (format "shell: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
