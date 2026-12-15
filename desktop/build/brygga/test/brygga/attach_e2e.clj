(ns brygga.attach-e2e
  "make rex from a plain terminal (T496), in the windows mode on the hidden
  display against a throwaway Rex server.

  With no hub, make rex starts one. With one running, make rex attaches: it
  exits 0 and focuses a Rex pane window instead of saying the hub runs
  already. A hub whose windows die while brygga-panes cannot open new ones (a
  segel restart takes both) opens them again once it can: before T496 their
  slots kept the panes and the hub ran on with no windows. And make rex on a
  hub left with none reloads it, so the windows come back and make rex
  focuses one."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [brygga.verify :as v]
            [brygga.windows-verify :as wv]
            [rexmux.testserver :as ts]))

(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "attach: " name) (if detail (str "- " detail) ""))
  ok)

(def ^:private in-display #'wv/in-display)
(def ^:private windows #'wv/windows)
(def ^:private wait-for #'wv/wait-for)

(def ^:private checkout
  (str (fs/normalize (fs/path (fs/parent (fs/absolutize *file*)) ".." ".." ".." ".." ".."))))

(defn- make-rex
  "make rex in the display with ENV, run to its end: {:exit :out :err}."
  [env]
  (apply in-display "env" (concat (for [[k x] env] (str k "=" x)) ["make" "-s" "-C" checkout "rex"])))

(defn- make-rex-bg!
  "make rex started in the display with ENV, where it runs the hub."
  [root env]
  (let [f (str root "/make-rex.sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\nmake -s -C '" checkout "' rex >>'" root "/make-rex.out' 2>&1\n"
                 ;; The session bus lives on after a reload, which starts a new hub.
                 "sleep 100000\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out :discard :err :discard} "test-display" "--name" wv/display "exec" "--" "dbus-run-session" "--" f)))

(defn- pids-with-env
  "Processes in the display (its own pid namespace) whose environment holds
  NEEDLE: this run's hubs and brygga-panes, whatever their parent after a
  reload."
  [needle]
  (keep #(some->> % (re-find #"^/proc/(\d+)/") second parse-long)
        (str/split-lines (str (:out (in-display "sh" "-c" (str "grep -lzF -- '" needle "' /proc/[0-9]*/environ 2>/dev/null")))))))

(defn- panes-pids [sock]
  (keep #(some-> (re-find #"^\d+" (str/trim %)) parse-long)
        (str/split-lines (str (:out (in-display "pgrep" "-f" "--" (str "brygga-panes --open " sock)))))))

(defn- stop!
  "Stop the hub on SOCK, its brygga-panes and the make that started it, by pid."
  [proc sock]
  (p/destroy-tree proc)
  (let [pids (vec (concat (pids-with-env (str "BRYGGA_WINDOWS_SOCKET=" sock)) (panes-pids sock)))]
    (when (seq pids) (apply in-display "kill" (map str pids)))
    (when-not (wait-for 5000 #(empty? (pids-with-env (str "BRYGGA_WINDOWS_SOCKET=" sock))))
      (when (seq pids) (apply in-display "kill" "-9" (map str pids)))))
  (wait-for 10000 #(empty? (windows))))

(defn run! [root]
  (let [bin (ts/stubs! (str root "/stubs"))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config)
        _ (in-display "true")
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        ;; brygga-panes as the hub runs it, but opening nothing while ROOT/down
        ;; exists, as while the compositor it draws on restarts: it exits 0
        ;; (a window that never comes), or 1 when ROOT/down says fail.
        down (str root "/down")
        real (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))
        panes (str root "/brygga-panes")
        _ (spit panes (str "#!/bin/sh\n[ -e '" down "' ] && { grep -q fail '" down "' && exit 1; exit 0; }\nexec '" real "' \"$@\"\n"))
        _ (fs/set-posix-file-permissions panes "rwxr-xr-x")
        env (merge (v/client-env s root config)
                   {"WAYLAND_DISPLAY" wd "BRYGGA_WM" "sway" "BRYGGA_OPEN_WAIT_MS" "1500"
                    "BRYGGA_PANES_MODE" "own" "BRYGGA_PANES_LOG" (str root "/panes.log")
                    "BRYGGA_PANES" panes})
        sock-a (str root "/a.sock")
        env-a (assoc env "BRYGGA_WINDOWS_SOCKET" sock-a "BRYGGA_LOG" (str root "/a.log"))
        sock-b (str root "/b.sock")
        ;; Hub B waits ten minutes for a window: within this run it never opens
        ;; one again, as a hub from before T496.
        env-b (assoc env "BRYGGA_WINDOWS_SOCKET" sock-b "BRYGGA_LOG" (str root "/b.log") "BRYGGA_OPEN_WAIT_MS" "600000")
        hubs (atom [])]
    (try
      ;; No hub: make rex starts one, whose first windows cannot open yet.
      (spit down "")
      (swap! hubs conj [(make-rex-bg! root env-a) sock-a])
      (check! "with no hub, make rex starts one" (wait-for 20000 #(fs/exists? sock-a)))
      (Thread/sleep 3000)
      (check! "while brygga-panes opens nothing, no window shows" (empty? (windows)) (count (windows)))
      (fs/delete down)
      (check! "once it can, the hub opens a window per startup tab"
              (wait-for 20000 #(= 3 (count (windows)))) (count (windows)))
      ;; A hub runs: make rex attaches.
      (in-display "swaymsg" "focus parent")
      (let [{:keys [exit out err]} (make-rex env-a)]
        (check! "with a hub running, make rex exits 0" (zero? exit) (str out err))
        (check! "and says it attached, not that the hub runs already"
                (and (str/includes? out "attached") (not (str/includes? out "runs already"))) out)
        (check! "and a Rex pane window has the focus" (wait-for 3000 #(some :focused (windows)))))
      ;; The windows die and cannot open again for a while (a segel restart).
      (spit down "fail")
      (when-let [pids (seq (panes-pids sock-a))] (apply in-display "kill" (map str pids)))
      (check! "brygga-panes ending takes every window" (wait-for 10000 #(empty? (windows))) (count (windows)))
      (Thread/sleep 3000)
      (fs/delete down)
      (check! "once brygga-panes can open them, the windows come back"
              (wait-for 20000 #(= 3 (count (windows)))) (count (windows)))
      (apply stop! (first @hubs))
      ;; A hub left with no windows: make rex reloads it.
      (spit down "")
      (swap! hubs conj [(make-rex-bg! root env-b) sock-b])
      (wait-for 20000 #(fs/exists? sock-b))
      (Thread/sleep 3000)
      (fs/delete down)
      (Thread/sleep 2000)
      (check! "a hub stuck without windows stays so" (empty? (windows)) (count (windows)))
      (let [{:keys [exit out err]} (make-rex env-b)]
        (check! "make rex on it exits 0 and says it reloaded it"
                (and (zero? exit) (str/includes? out "reloaded")) (str out err))
        (check! "and the reloaded hub's windows are back, one focused"
                (and (= 3 (count (windows))) (some :focused (windows))) (pr-str (windows))))
      (finally
        (doseq [[proc sock] @hubs] (stop! proc sock))
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-attach-"}))]
    (println "attach run in" root)
    (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))
    (p/sh "test-display" "--name" wv/display "stop")
    (let [failed (remove :ok @results)]
      (println (format "attach: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
