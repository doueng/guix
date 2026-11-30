(ns rexg.chrome-verify
  "A Chrome pane in the windows mode end to end (T240), on the hidden test
  display: the hub (rexg.windows) against a throwaway Rex server, a throwaway
  flatpak Chrome with the ext-reload helper on a test port, and M-x Chrome:
  new pane, which splits the focused pane with desktop/bin/rex-chrome.

  Checks: the pane gets a Chrome window and no Ghostty window; its claim names
  that window; the pane is titled with the page; Rex focusing the pane focuses
  the Chrome window, and focusing another tab's pane leaves it; closing the
  Chrome window closes the pane. Screenshots in the run's directory. Sway only
  focuses (rexg.hypr); placement in Hyprland groups is rexg.external-test's.

    bb verify:chrome [--keep]   (from desktop/build/ghostty-rex)"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/normalize (fs/path here ".." ".." ".."))))
(def display "rex-chrome-windows")
(def pane-class "dev.engstrand.RexPane")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok)})
  (println (if ok "PASS" "FAIL") (str "chrome: " name) (if (and detail (not ok)) (str "- " detail) ""))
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
(defn- blocks [s sid] (set (for [w (:windows (view s sid)) l (:layers w) b (tree-seq map? #(some-> (:split %) ((juxt :before :after))) (:layout l)) :when (:block_id b)] (:block_id b))))
(defn- title [s sid block] (:title (api s "block.method" {:session_id sid :block_id block :method "title"})))

(defn- sway-windows []
  (let [t (json/parse-string (:out (in-display "swaymsg" "-t" "get_tree")) true)]
    (vec (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (:app_id n)]
           {:id (str (:id n)) :app (:app_id n) :title (:name n) :focused (:focused n)}))))

(defn- panes [] (filter #(= pane-class (:app %)) (sway-windows)))
(defn- chromes [] (filter #(re-find #"(?i)chrome" (:app %)) (sway-windows)))
(defn- focused [] (some #(when (:focused %) %) (sway-windows)))

(defn- start-hub! [root env]
  (let [f (str root "/hub.sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && '" (fs/which "bb") "' -Xmx32m windows 2>>'" root "/hub.err'\nsleep 100000\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/hub.out") :err (str root "/hub.out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- helper!
  "The ext-reload helper, pointed at PORT, and its hub; returns [dir hub]."
  [root port]
  (let [src (str root "/helper-src") dir (str root "/helper")]
    (fs/copy-tree (str checkout "/desktop/build/chrome/ext-reload/reloader") src)
    (spit (str src "/bg.js") (str/replace (slurp (str src "/bg.js")) "127.0.0.1:7357" (str "127.0.0.1:" port)))
    [dir (p/process {:extra-env {"EXT_RELOAD_PORT" (str port) "EXT_RELOAD_HELPER_SRC" src "EXT_RELOAD_HELPER_DIR" dir}
                     :out (str root "/ext-reload.log") :err (str root "/ext-reload.log")}
                    "bb" (str checkout "/desktop/bin/ext-reload") "serve")]))

(defn- helpers [port]
  (try (:helpers (json/parse-string (:body (babashka.http-client/get (str "http://127.0.0.1:" port "/status") {:headers {"x-ext-reload" "1"}})) true))
       (catch Exception _ 0)))

(defn run! [root]
  (let [port (+ 37357 (rand-int 1000))
        [helper-dir ext-hub] (helper! root port)
        _ (wait-for 10000 #(fs/exists? (str helper-dir "/manifest.json")))
        _ (in-display "true")
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        chrome (p/process {:out :string :err (str root "/chrome.err")}
                          "test-display" "--name" display "exec" "--" "node" (str checkout "/desktop/build/rex-chrome/test/chrome.mjs")
                          (str root "/profile") helper-dir)
        bin (ts/stubs! (str root "/stubs"))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config)
        claims (str root "/claims")
        env (merge (v/client-env s root config)
                   {"WAYLAND_DISPLAY" wd "GHOSTTY_REX_WINDOWS_SOCKET" (str root "/hub.sock") "GHOSTTY_REX_WM" "sway"
                    "REXG_LOG" (str root "/hub.log") "REXG_ECHO_FILE" (str root "/echo.txt")
                    "EXT_RELOAD_PORT" (str port) "REX_CHROME_CLAIMS" claims "REX_CHROME_LAUNCHER" "true"
                    "REX_CHROME_STATE" (str root "/state") "REX_CHROME_LOG" (str root "/rex-chrome.log")})
        do! (fn [& args] (apply ts/rex! s "-C" "ghostty-rex" "do" args))
        shot! #(in-display "grim" (str root "/" % ".png"))
        hub (start-hub! root env)]
    (try
      (check! "Chrome takes the helper and it connects" (wait-for 60000 #(pos? (helpers port))) (slurp (str root "/chrome.err")))
      (let [sid (:session_id (wait-for 20000 #(session s "main")))
            _ (check! "the hub makes the startup session" sid)
            _ (check! "each startup tab opens a pane window" (wait-for 20000 #(= 4 (count (panes)))) (pr-str (sway-windows)))
            before (blocks s sid)
            chromes0 (set (map :id (chromes)))]
        (do! "mx.tab.select_1")
        (Thread/sleep 500)
        (do! "mx.pane.chrome")
        (let [block (wait-for 15000 #(first (remove before (blocks s sid))))
              _ (check! "M-x Chrome: new pane splits the focused pane" block)
              win (wait-for 20000 #(first (remove (comp chromes0 :id) (chromes))))
              _ (check! "the pane opens a Chrome window" win (pr-str (sway-windows)))
              claim (wait-for 10000 #(edn/read-string (slurp (str claims "/" block ".edn"))))]
          (check! "its claim names that window" (= (:id win) (:address claim)) (pr-str [win claim]))
          (Thread/sleep 1500)
          (check! "no Ghostty window opens for it" (= 4 (count (panes))) (pr-str (map :title (panes))))
          (check! "no slot ever opened for it" (not (re-find (re-pattern (str "slot :(open|assign) \\d+ " block)) (slurp (str root "/hub.log")))) block)
          (check! "the pane is titled with the page" (wait-for 10000 #(= "New Tab" (title s sid block))) (title s sid block))
          (shot! "01-chrome-pane")
          ;; Focus: Rex to the Chrome window and away.
          (ts/rex! s "focus" "-s" sid block)
          (check! "Rex focusing the pane focuses its Chrome window" (wait-for 5000 #(= (:id win) (:id (focused)))) (pr-str (focused)))
          (do! "mx.tab.select_2")
          (check! "another tab takes focus from it" (wait-for 5000 #(str/starts-with? (str (:title (focused))) "2 ")) (pr-str (focused)))
          (do! "mx.tab.select_1")
          (ts/rex! s "focus" "-s" sid block)
          (check! "and back" (wait-for 5000 #(= (:id win) (:id (focused)))) (pr-str (focused)))
          (shot! "02-chrome-focused")
          ;; The person closes the Chrome window.
          (in-display "swaymsg" (str "[con_id=" (:id win) "] kill"))
          (check! "closing the Chrome window closes the pane" (wait-for 15000 #(not ((blocks s sid) block))) (pr-str (blocks s sid)))
          (check! "the other panes keep their windows" (= 4 (count (panes))) (pr-str (map :title (panes))))
          (shot! "03-closed")))
      (finally
        (p/destroy-tree hub)
        (in-display "pkill" "-f" (str "class=" pane-class))
        (in-display "pkill" "-f" "rexg-panes --open")
        (in-display "pkill" "-f" "rexg-render --relay")
        (try (.close ^java.io.OutputStream (:in chrome)) (catch Exception _ nil))
        (p/destroy-tree ext-hub)
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "rex-chrome-windows-"}))]
    (println "chrome run in" root)
    (try (run! root) (catch Throwable e (.printStackTrace e) (check! "the run" false (str e))))
    (p/sh "test-display" "--name" display "stop")
    (let [failed (remove :ok @results)]
      (println (format "chrome: %d checks, %d failed; logs and screenshots in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
