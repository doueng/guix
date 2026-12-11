(ns brygga.scroll-e2e
  "Touchpad scrolling (T434), end to end on the hidden test display: a nested
  segel of this checkout's config, a Ghostty window and the windows mode's
  brygga-panes pane window, each running scroll_reporter.bb, which asks for
  mouse reports. The same two-finger swipe goes in on segel's cursor
  (segel.core/scroll!, the path libinput feeds), once with Ghostty's default
  mouse-scroll-multiplier and once with this checkout's Ghostty config.
  Checked: the checkout's precision scrolls that many times the lines, and
  brygga-panes scrolls as many lines as Ghostty for the same swipe.

    bb verify:scroll [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.nested-segel :as nv]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def ^:private reporter (str here "/test/brygga/scroll_reporter.bb"))
(def display "brygga-scroll")
(def pane-class "dev.engstrand.RexPane")
(def ghostty-class "dev.engstrand.ScrollTest")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "scroll: " name) (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- session [s label] (some #(when (= label (:label %)) %) (:sessions (api s "session.list"))))

(defn- start! [root tag argv env]
  (let [f (str root "/" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec " (str/join " " (map #(str "'" % "'") argv)) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/" tag ".out") :err (str root "/" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- kill-ours!
  "Every process whose command line names ROOT: this run's Ghostty,
  brygga-panes and helpers, never the person's."
  [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(defn- ghostty-config
  "This checkout's Ghostty config with MULTIPLIER (nil keeps its own), no
  theme (its themes are not in the test HOME) and no skal."
  [multiplier]
  (cond-> (-> (slurp (str checkout "/desktop/configs/ghostty/config"))
              (str/replace #"(?m)^theme = .*$" "")
              (str/replace #"(?m)^command = .*$" "")
              (str/replace #"(?m)^gtk-single-instance = .*$" "gtk-single-instance = false"))
    multiplier (str/replace #"(?m)^mouse-scroll-multiplier = .*$" (str "mouse-scroll-multiplier = " multiplier))))

(defn- lines-of [f] (if (fs/exists? f) (count (remove str/blank? (str/split-lines (slurp f)))) 0))

(defn- swipe!
  "Move the pointer to the middle of the window of CLASS and swipe down: 30
  steps of 2 libinput units, then the stop. The lines FILE gained."
  [segel class file]
  (let [id (some #(when (= class (:class %)) (:id %)) (nv/ctl segel '(vec (segel.main/windows))))
        r (some #(when (= id (:id %)) %) (nv/ctl segel '(vec (segel.core/scene-windows))))
        before (lines-of file)]
    (when r
      (nv/ctl segel (list 'segel.core/inject-pointer! (double (+ (:x r) (quot (:w r) 2))) (double (+ (:y r) (quot (:h r) 2)))))
      (Thread/sleep 300)
      (dotimes [_ 30] (nv/ctl segel '(segel.core/scroll! 2.0)))
      (nv/ctl segel '(segel.core/scroll! 0.0))
      (Thread/sleep 1500)
      (- (lines-of file) before))))

(defn- measure!
  "One round with MULTIPLIER (nil: the checkout's): Ghostty and the hub's
  pane window up side by side, both swiped. {:ghostty n :panes n}."
  [root segel s env tag multiplier]
  (let [gdir (str (:root s) "/config/ghostty")
        conf (str gdir "/config")
        gout (str root "/ghostty-" tag ".lines")
        pout (str root "/panes-" tag ".lines")
        windows #(set (map :class (nv/ctl segel '(vec (segel.main/windows)))))]
    (fs/create-dirs gdir)
    (spit conf (ghostty-config multiplier))
    (let [ghostty (start! root (str "ghostty-" tag)
                          ["ghostty" (str "--class=" ghostty-class) "--config-default-files=false" (str "--config-file=" conf)
                           (str "--command=snabb " reporter " " gout)]
                          env)
          hub (start! root (str "hub-" tag) [(str (fs/which "snabb")) "-Xmx32m" "windows"] env)]
      (try
        (let [sid (:session_id (wait-for 30000 #(session s "main")))
              block (:focused_block_id (first (:windows (api s "session.view" {:session_id sid}))))]
          (check! (str tag ": Ghostty and a pane window are up")
                  (wait-for 30000 #(every? (windows) [ghostty-class pane-class])) (pr-str (windows)))
          (ts/rex! s "send" "-s" sid "-b" block (str "snabb " reporter " " pout "\r"))
          (check! (str tag ": both reporters ask for the mouse")
                  (wait-for 20000 #(and (fs/exists? gout) (fs/exists? pout)))
                  (str/trim (str (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim")))))
          (Thread/sleep 1000)
          {:ghostty (swipe! segel ghostty-class gout) :panes (swipe! segel pane-class pout)})
        (finally
          (p/destroy-tree hub)
          (p/destroy-tree ghostty)
          (kill-ours! root)
          (Thread/sleep 1000))))))

(defn run! [root]
  (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
  (let [segel (nv/start! root display (str checkout "/desktop/configs/segel"))
        bin (ts/stubs! (str root "/stubs"))
        _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config [{:label "shell"}])
        env0 (with-redefs [v/display display] (v/client-env s root config))
        run-dir (str (:root s) "/run")
        wd (str (fs/path (fs/parent (fs/path (get env0 "WAYLAND_DISPLAY"))) (:wayland segel)))
        _ (fs/create-sym-link (str run-dir "/" (:wayland segel)) wd)
        env (merge env0 (nv/env segel true)
                   {"BRYGGA_WINDOWS_SOCKET" (str root "/hub.sock")
                    "BRYGGA_WM" "segel" "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_PANES_MODE" "own"
                    "BRYGGA_PANES_LOG" (str root "/panes.log")
                    "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))})
        mult (second (re-find #"(?m)^mouse-scroll-multiplier = .*precision:([0-9.]+)"
                               (slurp (str checkout "/desktop/configs/ghostty/config"))))
        factor (some-> mult parse-double)]
    (try
      (let [d (measure! root segel s env "default" "precision:1,discrete:3")
            c (measure! root segel s env "checkout" nil)
            near? (fn [a b] (and a b (<= (abs (- a b)) (max 1 (* 0.05 b)))))]
        (println "lines per swipe:" (pr-str {:default d :checkout c :precision factor}))
        (check! "the default precision scrolls Ghostty and the pane window" (and (pos? (or (:ghostty d) 0)) (pos? (or (:panes d) 0))) (pr-str d))
        (check! (str "the checkout's precision " mult " scrolls Ghostty that many times the lines")
                (and factor (near? (:ghostty c) (* factor (:ghostty d)))) (pr-str [d c]))
        (check! "brygga-panes scrolls as many lines as Ghostty, at either precision"
                (and (near? (:panes d) (:ghostty d)) (near? (:panes c) (:ghostty c))) (pr-str [d c])))
      (finally
        (kill-ours! root)
        (nv/stop! segel)
        (try (ts/stop! s) (catch Exception _ nil))
        (p/sh "test-display" "--name" display "stop"))))
  (every? :ok @results))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-scroll-"}))
        ok (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))]
    (spit (str root "/results.edn") (pr-str @results))
    (println (format "scroll: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
