(ns rexg.hints-e2e
  "Tiny fingers in the windows mode (T272), end to end on the hidden test
  display (T200): a throwaway Rex server, the hub with rexg-panes drawing a
  window per pane inside a nested segel of this checkout's config (T341), as
  under the person's segel. A pane prints a URL, a path and a hash;
  mx.hints.open, what segel's Super+Y runs, must have segel label each token
  over the pane's window, and typing the URL's label must copy it.

    bb verify:hints [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rexg.nested-segel :as nv]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "ghostty-rex-hints")
(def pane-class "dev.engstrand.RexPane")
(def url "https://example.com/t272-hint")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "hints: " name) (if detail (str "- " detail) ""))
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
  "Every process whose command line names ROOT: this run's rexg-panes and
  helpers, never the person's."
  [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(defn- asked
  "The tiny fingers the hub asked for, {:rects :texts :window :grid}, from its
  log's Nth hints line."
  [root n]
  (some-> (wait-for 8000 #(nth (filter (fn [l] (str/starts-with? l "hints ")) (str/split-lines (slurp (str root "/hub.log")))) n nil))
          (subs (count "hints ")) edn/read-string))

(defn run! [root]
  (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
  (let [segel (nv/start! root display (str checkout "/desktop/configs/segel"))
        bin (ts/stubs! (str root "/stubs"))
        _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config [{:label "shell"}])
        ;; The test XDG_RUNTIME_DIR holds the nested segel's socket under its
        ;; own name, where the panes look for it.
        env0 (with-redefs [v/display display] (v/client-env s root config))
        run-dir (str (:root s) "/run")
        wd (str (fs/path (fs/parent (fs/path (get env0 "WAYLAND_DISPLAY"))) (:wayland segel)))
        _ (fs/create-sym-link (str run-dir "/" (:wayland segel)) wd)
        env (merge env0 (nv/env segel true)
                   {"GHOSTTY_REX_WINDOWS_SOCKET" (str root "/hub.sock")
                    "GHOSTTY_REX_WM" "segel" "REXG_LOG" (str root "/hub.log") "GHOSTTY_REX_PANES" "own"
                    "REXG_PANES_LOG" (str root "/panes.log")
                    "REXG_PANES" (str (fs/path (fs/parent (v/render-bin)) "rexg-panes"))})
        hub (start! root "hub" [(str (fs/which "bb")) "-Xmx32m" "windows"] env)
        panes #(filter (fn [w] (= pane-class (:class w))) (nv/ctl segel '(vec (segel.main/windows))))
        clip (str root "/clipboard")]
    (try
      (check! "segel's Super+Y runs tiny fingers"
              (= "Copy visible text by hint"
                 (nv/ctl segel '(some #(when (= "SUPER+Y" (:chord %)) (:label %)) (:bindings @segel.main/keyreg)))))
      (let [sid (:session_id (wait-for 30000 #(session s "main")))]
        (check! "the hub makes the session" sid)
        (check! "a window in segel for the shell pane" (wait-for 30000 #(= 1 (count (panes))))
                (pr-str (nv/ctl segel '(vec (segel.main/windows)))))
        (Thread/sleep 1500)
        (let [block (:focused_block_id (first (:windows (api s "session.view" {:session_id sid}))))]
          (ts/rex! s "send" "-s" sid "-b" block (str "clear; printf '\\n%s\\n/tmp/t272/notes.txt  1a2b3c4d5e6f\\n' " url "\r"))
          (wait-for 5000 #(str/includes? (str (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim"))) "1a2b3c4d5e6f"))
          (Thread/sleep 1200)
          ;; What Super+Y runs, against this test's server rather than the person's.
          (ts/rex! s "-C" "ghostty-rex" "do" "mx.hints.open")
          (let [a (asked root 0)
                label (some (fn [[l t]] (when (= url t) l)) (:texts a))
                shown (wait-for 8000 #(not-empty (nv/hints segel)))
                target (some #(when (= label (:label %)) %) shown)]
            (check! "tiny fingers label the URL, the path and the hash"
                    (every? (set (vals (:texts a))) [url "/tmp/t272/notes.txt" "1a2b3c4d5e6f"])
                    (pr-str a))
            (check! "segel draws the URL's label at its place in the pane's window"
                    (and target (pos? (:w target)) (pos? (:h target)))
                    (pr-str {:shown shown :label label}))
            (nv/type! segel label)
            (check! "typing its label copies the URL" (wait-for 5000 #(= url (slurp clip)))
                    (when (fs/exists? clip) (slurp clip)))
            (check! "the labels are gone after the pick" (wait-for 3000 #(nil? (nv/hints segel)))))))
      (finally
        (p/destroy-tree hub)
        (kill-ours! root)
        (nv/stop! segel)
        (try (ts/stop! s) (catch Exception _ nil))
        (p/sh "test-display" "--name" display "stop"))))
  (every? :ok @results))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-hints-"}))
        ok (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))]
    (spit (str root "/results.edn") (pr-str @results))
    (println (format "hints: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
