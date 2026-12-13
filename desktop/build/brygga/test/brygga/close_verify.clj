(ns brygga.close-verify
  "Closing in the windows mode (T438), on the hidden display against a
  throwaway Rex server (restored across a restart, as the real one is).

  Alt+W in a pane window runs Tabs: close (segel's app route, mx.tab.close):
  the tab goes from Rex and from its saved session, every program in it ends,
  one that ignores SIGHUP too, the tab to its right takes the focus and the
  tabs number 1..N again. A tab running an editor or a working agent asks
  first; Keep leaves it. A window closed by the compositor rather than Alt+W
  closes its tab the same way, asking first for the editor and opening the
  window again on Keep (T482), so no program runs on without a window;
  windows lost when brygga-panes dies close no tab and open again. Alt+Space w d (Panes: close,
  mx.leader.w_d) closes one pane with no error notification (o7535)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.verify :as v]
            [brygga.windows-verify :as wv]
            [rexmux.testserver :as ts]))

(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "close: " name) (if detail (str "- " detail) ""))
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
(defn- tab-ids [s sid] (mapv :window_id (:windows (view s sid))))
(defn- blocks-of [s sid w]
  (vec (for [x (:windows (view s sid)) :when (= w (:window_id x)) l (:layers x) b (:blocks l)] (:block_id b))))
(defn- alive? [pid] (zero? (:exit (p/sh "kill" "-0" (str pid)))))
(defn- slurp? [f] (try (slurp f) (catch Exception _ "")))

(defn- errors
  "The echoes since FROM that read as Rex errors: a call that failed."
  [echo from]
  (filterv #(re-find #"\((not_found|bad_request|conflict)\)|not found|not in the session" %)
           (str/split-lines (subs (slurp? echo) (min from (count (slurp? echo)))))))

(defn run! [root]
  (let [bin (ts/stubs! (str root "/stubs"))
        ;; An editor in the foreground: a sleep named nvim.
        _ (fs/copy (fs/which "sleep") (str bin "/nvim") {:replace-existing true})
        s (ts/start! {:path-prepend bin :restore true})
        config (str root "/config.edn")
        _ (v/config! s config)
        _ (in-display "true")
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        answer (str root "/answer.txt")
        pick (str root "/pick.bb")
        _ (spit pick (str "(require '[clojure.edn :as edn] '[clojure.string :as str])\n"
                          "(let [o (edn/read-string (slurp *in*)) want (str/trim (slurp " (pr-str answer) "))]\n"
                          "  (spit " (pr-str (str root "/picks.edn")) " (str (pr-str o) \"\\n\") :append true)\n"
                          "  (println (:value (first (filter #(str/includes? (:label %) want) (:entries o))))))\n"))
        _ (spit answer "Keep")
        echo (str root "/echo.txt")
        env (merge (v/client-env s root config)
                   {"WAYLAND_DISPLAY" wd "BRYGGA_WINDOWS_SOCKET" (str root "/hub.sock") "BRYGGA_WM" "sway"
                    "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_PICK_CMD" (str "bb " pick) "BRYGGA_ECHO_FILE" echo
                    "BRYGGA_PANES_MODE" "own" "BRYGGA_PANES_LOG" (str root "/panes.log")
                    "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))})
        do! (fn [& args] (apply ts/rex! s "-C" "brygga" "do" args))
        hub (start-hub! root env)]
    (try
      (let [sid (:session_id (wait-for 20000 #(some (fn [x] (when (= "main" (:label x)) x)) (:sessions (api s "session.list")))))
            _ (wait-for 20000 #(= 3 (count (windows))))
            [t1 t2 t3] (tab-ids s sid)
            focus-tab! (fn [w] (api s "session.focus_window" {:session_id sid :window_id w}) (Thread/sleep 600))]
        (check! "the startup tabs open three windows" (= 3 (count (windows))) (pr-str (map :title (windows))))
        ;; Tab 1 gets two more panes; one runs a program that ignores SIGHUP.
        (focus-tab! t1)
        ;; The hub refuses commands until its engine has loaded them.
        (doseq [n [2 3]]
          (wait-for 20000 #(or (= n (count (blocks-of s sid t1)))
                               (do (do! "mx.pane.split_right") (wait-for 3000 (fn [] (= n (count (blocks-of s sid t1)))))))))
        (check! "tab 1 holds three panes" (= 3 (count (blocks-of s sid t1))) (pr-str (blocks-of s sid t1)))
        (wait-for 10000 #(= 5 (count (windows))))
        (let [[b1 b2 b3] (blocks-of s sid t1)
              pidf (str root "/hup.pid")]
          (ts/rex! s "send" "-s" sid "-b" b2 (str "sh -c 'trap \"\" HUP; echo $$ > " pidf "; while :; do sleep 1; done'\r"))
          (wait-for 8000 #(fs/exists? pidf))
          ;; Alt+Space w d closes the focused pane, b3, with no error notification.
          (Thread/sleep 1500)
          (let [from (count (slurp? echo))]
            (api s "session.focus_block" {:session_id sid :block_id b3})
            (Thread/sleep 500)
            (do! "mx.leader.w_d")
            (check! "Alt+Space w d closes the focused pane" (wait-for 8000 #(= [b1 b2] (blocks-of s sid t1))) (pr-str (blocks-of s sid t1)))
            (Thread/sleep 3000)
            (check! "and no error notification follows (o7535)" (empty? (errors echo from)) (pr-str (subs (slurp? echo) (min from (count (slurp? echo)))))))
          ;; Alt+W: segel's route runs mx.tab.close in the focused pane's tab.
          (let [pid (parse-long (str/trim (slurp pidf)))
                from (count (slurp? echo))]
            (check! "the HUP-ignoring program runs" (alive? pid))
            (api s "session.focus_block" {:session_id sid :block_id b2})
            (Thread/sleep 500)
            (do! "mx.tab.close")
            (check! "Alt+W closes the whole tab in Rex" (wait-for 8000 #(= [t2 t3] (tab-ids s sid))) (pr-str (tab-ids s sid)))
            (check! "every program in it ends, a SIGHUP-ignoring one too" (wait-for 5000 #(not (alive? pid))) (str "pid " pid))
            (check! "the tab to its right takes the focus" (wait-for 5000 #(= t2 (:active_window_id (view s sid)))) (pr-str (view s sid)))
            (check! "its windows close and two remain, numbered 1 and 2"
                    (wait-for 8000 #(= 2 (count (windows))))
                    (pr-str (map :title (windows))))
            (check! "the tab bar reads 1 and 2" (wait-for 5000 #(= #{"1" "2"} (set (map (fn [w] (re-find #"^\d+" (str (:title w)))) (windows)))))
                    (pr-str (map :title (windows))))
            (Thread/sleep 2000)
            (check! "and no error notification follows" (empty? (errors echo from)) (pr-str (subs (slurp? echo) (min from (count (slurp? echo))))))))
        ;; A new tab running an editor asks first.
        (do! "mx.tab.new")
        (let [t4 (wait-for 8000 #(let [ids (tab-ids s sid)] (when (= 3 (count ids)) (last ids))))
              b (first (blocks-of s sid t4))
              fg #(get-in (api s "block.method" {:session_id sid :block_id b :method "process"}) [:foreground :name])]
          (wait-for 8000 #(= t4 (:active_window_id (view s sid))))
          (Thread/sleep 1500)
          (ts/rex! s "send" "-s" sid "-b" b "nvim 1000\r")
          (check! "nvim runs in the new tab" (wait-for 8000 #(= "nvim" (fg))) (pr-str (fg)))
          (Thread/sleep 1000)
          (spit answer "Keep")
          (do! "mx.tab.close")
          (check! "Alt+W on a tab running an editor asks first"
                  (wait-for 5000 #(str/includes? (slurp? (str root "/picks.edn")) "end nvim")) (slurp? (str root "/picks.edn")))
          (Thread/sleep 1500)
          (check! "Keep leaves the tab and its editor" (and (= [t2 t3 t4] (tab-ids s sid)) (= "nvim" (fg))) (pr-str (tab-ids s sid)))
          ;; T482: the window closed by the compositor, not Alt+W, asks the same.
          (let [asked (count (re-seq #"end nvim" (slurp? (str root "/picks.edn"))))]
            (in-display "swaymsg" "[title=\"^3 \"] kill")
            (check! "a closed window whose tab runs an editor asks first"
                    (wait-for 5000 #(< asked (count (re-seq #"end nvim" (slurp? (str root "/picks.edn"))))))
                    (slurp? (str root "/picks.edn")))
            (check! "Keep opens its window again, the editor still running"
                    (wait-for 8000 #(and (= 3 (count (windows))) (= [t2 t3 t4] (tab-ids s sid)) (= "nvim" (fg))))
                    (pr-str (map :title (windows)) (tab-ids s sid))))
          (spit answer "Close")
          (do! "mx.tab.close")
          (check! "Close it closes the tab" (wait-for 8000 #(= [t2 t3] (tab-ids s sid))) (pr-str (tab-ids s sid))))
        ;; T482: windows lost without the person closing them (brygga-panes killed)
        ;; close no tab: they open again.
        (Thread/sleep 1500)
        (p/sh "pkill" "-KILL" "-f" (str "brygga-panes --open " root "/hub.sock"))
        (check! "brygga-panes killed: no tab closes" (do (Thread/sleep 2000) (= [t2 t3] (tab-ids s sid))) (pr-str (tab-ids s sid)))
        (check! "and both windows open again" (wait-for 15000 #(= 2 (count (windows)))) (pr-str (map :title (windows))))
        ;; T482: a window closed by the compositor closes its tab; nothing runs on unseen.
        (Thread/sleep 1500)
        (in-display "swaymsg" "[title=\"^2 \"] kill")
        (check! "a closed window closes its tab in Rex" (wait-for 8000 #(= [t2] (tab-ids s sid))) (pr-str (tab-ids s sid)))
        (check! "and its window stays closed" (do (Thread/sleep 1500) (= 1 (count (windows)))) (pr-str (map :title (windows))))
        ;; The closed tabs stay closed after Rex restarts.
        (p/destroy-tree hub)
        (ts/rex! s "server" "stop")
        (let [s2 (ts/start! {:root (:root s) :path-prepend bin :restore true})]
          (try (check! "a Rex restart brings no closed tab back" (= [t2] (tab-ids s2 sid)) (pr-str (tab-ids s2 sid)))
               (finally (ts/rex! s2 "server" "stop") (p/destroy-tree (:proc s2))))))
      (finally
        (p/destroy-tree hub)
        (in-display "pkill" "-f" "brygga-panes --open")
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-close-"}))]
    (println "close run in" root)
    (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))
    (p/sh "test-display" "--name" wv/display "stop")
    (let [failed (remove :ok @results)]
      (println (format "close: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
