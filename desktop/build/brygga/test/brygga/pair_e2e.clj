(ns brygga.pair-e2e
  "varv's views as two glass panes (T415), end to end on the hidden test
  display: a nested segel with this checkout's config (Liquid Glass on), a
  throwaway Rex server, the hub with brygga-panes drawing a window per pane,
  and Tern on a fake Inbox in the startup tab. Tern splits a pane under its
  own and draws the thread list there (tern.pair); the hub reads its label
  tern-pair:ROWS:OWNER and segel stacks it under the tab group. Checked:
  two glass windows in one column with segel's gap between them, the
  details on top and the list under, the bottom's height from its rows,
  focus moving between them with TAB and C-j as Rex and segel follow, the
  details following the list's selection, and closing one window closing
  both. Screenshots go to PAIR_SHOTS (default ROOT/shots).

    bb verify:pair [--keep]   (TERN_BIN: the Tern to run; SEGEL_SRC: a segel
                               checkout whose layout and state load first)"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [brygga.nested-segel :as nv]
            [brygga.place :as place]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "brygga-pair")
(def pane-class "dev.engstrand.RexPane")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok)})
  (println (if ok "PASS" "FAIL") (str "pair: " name) (if (and detail (not ok)) (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn- start! [root tag argv env]
  (let [f (str root "/" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec " (str/join " " (map #(str "'" % "'") argv)) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/" tag ".out") :err (str root "/" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- kill-ours! [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(defn- shot! [dir name]
  (fs/create-dirs dir)
  (let [f (str (fs/path dir (str name ".png")))]
    (p/sh "test-display" "--name" display "exec" "--" "grim" f)
    f))

(def fake-inbox
  "Tern's init.clj: the Inbox on three fake threads, each with details only it has."
  "(ns user.config (:require [tern.api :as t] [tern.mod.varv :as varv]))
(def ids [\"T1\" \"T2\" \"T3\"])
(defn- thread [id] {:id id :title (str \"thread \" id \" title /tmp/t272/list-\" id) :status :on-you :milestone-seq 1 :read-seq 1})
(alter-var-root #'varv/fetch (constantly (fn [] {:sections {:sections [{:section :new :threads (mapv thread ids)}]}
                                                 :header \"varv inbox (fake)\"
                                                 :lines (vec (mapcat (fn [id] [(str \"* NEW \" id \" thread \" id \" title\") (str \"  Details of \" id \": only \" id \" says this. https://example.com/details-\" id)]) ids))})))
(alter-var-root #'varv/fetch-progress (constantly (fn [_] [])))
(alter-var-root #'varv/listen! (constantly (fn [] nil)))
(alter-var-root #'varv/tell-selection! (constantly (fn [] nil)))
")

(defn- clip-str [s] (subs s 0 (min 200 (count s))))

(defn- tern-bin []
  (or (not-empty (System/getenv "TERN_BIN")) (some-> (fs/which "tern") str)))

(defn run! [root]
  (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
  (let [shots (or (not-empty (System/getenv "PAIR_SHOTS")) (str root "/shots"))
        segel (nv/start! root display (str checkout "/desktop/configs/segel"))
        _ (when-let [src (not-empty (System/getenv "SEGEL_SRC"))]
            (doseq [n ["layout" "state"]]
              (let [r (nv/ctl segel (list 'load-file (str src "/src/clj/segel/" n ".clj")))]
                (check! (str "segel loads SEGEL_SRC's " n) (str/starts-with? (str r) "#'segel.") (clip-str (pr-str r))))))
        bin (ts/stubs! (str root "/stubs"))
        _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
        s (ts/start! {:path-prepend bin})
        tcfg (str root "/terncfg")
        _ (fs/create-dirs (str tcfg "/tern"))
        _ (spit (str tcfg "/tern/init.clj") fake-inbox)
        config (str root "/config.edn")
        _ (v/config! s config [{:label "varv" :command ["env" "TERN_VARV=inbox" "TERN_LEADER=/dev/null"
                                                        (str "TERN_VARV_SRC=" (or (System/getenv "TERN_VARV_SRC") (str (fs/home) "/projects/varv/src")))
                                                        (str "XDG_CONFIG_HOME=" tcfg) (tern-bin)]}])
        env0 (with-redefs [v/display display] (v/client-env s root config))
        ;; The shipped Ghostty config, whose translucent background lets the
        ;; glass show, as on the person's desktop.
        _ (let [xdg (or (get env0 "XDG_CONFIG_HOME") (str (get env0 "HOME") "/.config"))]
            (fs/create-dirs (str xdg "/ghostty"))
            (fs/copy (str checkout "/desktop/configs/ghostty/config") (str xdg "/ghostty/config") {:replace-existing true}))
        run-dir (str (:root s) "/run")
        wd (str (fs/path (fs/parent (fs/path (get env0 "WAYLAND_DISPLAY"))) (:wayland segel)))
        _ (fs/create-sym-link (str run-dir "/" (:wayland segel)) wd)
        env (merge env0 (nv/env segel true)
                   {"BRYGGA_WINDOWS_SOCKET" (str root "/hub.sock")
                    "BRYGGA_WM" "segel" "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_PANES_MODE" "own"
                    "BRYGGA_PANES_LOG" (str root "/panes.log")
                    "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))})
        hub (start! root "hub" [(str (fs/which "snabb")) "-Xmx32m" "windows"] env)
        laid (fn [] (nv/ctl segel '(mapv #(select-keys % [:id :x :y :w :h :glass]) (:windows (segel.state/solve-active @segel.main/wm)))))
        classes (fn [] (into {} (map (juxt :id :class)) (nv/ctl segel '(mapv #(select-keys % [:id :class]) (segel.main/windows)))))
        focused (fn [] (nv/ctl segel '(segel.main/focused)))
        api (fn [method params] (let [{:keys [out]} (ts/rex! s "api" "call" method ((requiring-resolve 'cheshire.core/generate-string) params))]
                                  ((requiring-resolve 'cheshire.core/parse-string) out true)))
        capture (fn [sid b] (str (:out (ts/rex! s "capture" "-s" sid "-b" b))))]
    (try
      (let [sid (:session_id (wait-for 30000 #(some (fn [x] (when (= "main" (:label x)) x)) (:sessions (api "session.list" {})))))
            pair (wait-for 40000 #(let [ws (filter (fn [w] (= pane-class ((classes) (:id w)))) (laid))]
                                    (when (= 2 (count ws)) (sort-by :y ws))))
            [top bottom] pair]
        (check! "two Rex pane windows, the pair" pair (pr-str (laid)))
        (when pair
          (Thread/sleep 1500)
          (shot! shots "1-inbox-pair")
          (check! "one column: same left edge and width" (and (= (:x top) (:x bottom)) (= (:w top) (:w bottom))) (pr-str pair))
          (check! "segel's gap between them" (= 5 (- (:y bottom) (+ (:y top) (:h top)))) (pr-str pair))
          (check! "the bottom is as high as its rows ask (11: list and command line)" (= (place/below-px 11) (:h bottom)) (pr-str bottom))
          (check! "both are glass" (and (:glass top) (:glass bottom)) (pr-str pair))
          (let [view (api "session.view" {:session_id sid})
                w (first (filter #(= 2 (count (mapcat :blocks (:layers %)))) (:windows view)))
                blocks (mapv :block_id (mapcat :blocks (:layers w)))
                label-of (into {} (map (juxt :block_id :label)) (mapcat :blocks (:layers w)))
                pair-b (some #(when (str/starts-with? (str (label-of %)) "tern-pair:") %) blocks)
                own (some #(when (not= pair-b %) %) blocks)
                focus-b #(:focused_block_id (some (fn [x] (when (= (:window_id x) (:window_id w)) x)) (:windows (api "session.view" {:session_id sid}))))]
            (check! "details on top, the list under"
                    (and (str/includes? (capture sid own) "Details of T1") (not (str/includes? (capture sid own) "thread T2 title"))
                         (str/includes? (capture sid pair-b) "thread T2 title"))
                    (pr-str [(capture sid own) (capture sid pair-b)]))
            ;; The list is Tern's current window: a key in its pane moves the selection.
            (ts/rex! s "send" "-s" sid "-b" pair-b "j")
            (check! "selection: j in the list shows T2's details on top" (wait-for 5000 #(str/includes? (capture sid own) "Details of T2")) (capture sid own))
            (shot! shots "2-selected-T2")
            (ts/rex! s "send" "-s" sid "-b" pair-b "\t")
            (check! "TAB in the list: Rex focuses the details' pane" (wait-for 5000 #(= own (focus-b))))
            (check! "and segel focuses the top window" (wait-for 5000 #(= (:id top) (focused))) (pr-str [(focused) top]))
            (ts/rex! s "send" "-s" sid "-b" own "\n")
            (check! "C-j from the details: Rex focuses the list's pane" (wait-for 5000 #(= pair-b (focus-b))))
            (check! "and segel focuses the bottom window" (wait-for 5000 #(= (:id bottom) (focused))) (pr-str [(focused) bottom]))
            (shot! shots "3-focus-list")
            ;; Cmd+Y in the list labels the details above it too (T272),
            ;; each label over its own window, and picks act on either.
            (ts/rex! s "-C" "brygga" "do" "mx.hints.open")
            (let [a (wait-for 8000 #(some->> (str/split-lines (slurp (str root "/hub.log")))
                                            (filter (fn [l] (str/starts-with? l "hints "))) first
                                            (drop (count "hints ")) (apply str) read-string))
                  url "https://example.com/details-T2"
                  label (some (fn [[l t]] (when (= url t) l)) (:texts a))
                  list-label (some (fn [[l t]] (when (str/starts-with? t "/tmp/t272/list-T") l)) (:texts a))
                  y-of (fn [l] (some #(when (= l (:label %)) (:y %)) (:rects a)))
                  inside (fn [w l] (when-let [y (y-of l)] (<= (:y w) y (+ (:y w) (:h w)))))]
              (check! "Cmd+Y in the list labels the details' URL and the list's paths" (and label list-label) (pr-str a))
              (check! "the details' label sits over the top window, the list's over the bottom"
                      (and (inside top label) (inside bottom list-label)) (pr-str {:rects (:rects a) :top top :bottom bottom}))
              (check! "segel draws both panes' labels" (wait-for 8000 #(<= 2 (count (nv/hints segel)))) (pr-str (nv/hints segel)))
              (shot! shots "4-hints-both-panes")
              (nv/type! segel label)
              (check! "typing the details' label from the list opens its URL"
                      (wait-for 5000 #(= url (slurp (str root "/opened")))))
              (check! "and copies it" (wait-for 5000 #(= url (slurp (str root "/clipboard"))))))
            ;; Cmd+F's chooser: the pair is one entry, its top window.
            (let [listed (:out (p/sh (concat ["test-display" "--name" display "exec" "--" "env"]
                                             (for [[k x] (merge env {"XDG_STATE_HOME" (str root "/state")})] (str k "=" x))
                                             [(str (fs/which "snabb")) (str checkout "/desktop/bin/winhint") "--list"])))
                  hints (filter :x (map read-string (str/split-lines (str/trim (str listed)))))
                  at (fn [w] (filter #(= (:y %) (:y w)) hints))]
              (check! "Cmd+F hints the pair once, at its top window" (and (= 1 (count (at top))) (empty? (at bottom))) listed))
            (nv/ctl segel (list 'segel.core/close! (:id bottom)))
            (check! "closing the list's window closes both"
                    (wait-for 10000 #(empty? (filter (fn [x] (= pane-class ((classes) (:id x)))) (laid))))
                    (pr-str (laid))))))
      (finally
        (p/destroy-tree hub)
        (kill-ours! root)
        (nv/stop! segel)
        (try (ts/stop! s) (catch Exception _ nil))
        (p/sh "test-display" "--name" display "stop")))
    (every? :ok @results)))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-pair-"}))
        ok (run! root)]
    (println (if ok "pair: every check passes" "pair: FAILED") (str "(" root ")"))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
