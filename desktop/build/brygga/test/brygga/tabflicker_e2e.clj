;; Opening and closing a Rex tab in the windows mode shows each change at
;; once, with no in-between frame (T440): no layout that tiles a new pane
;; window beside the tab group before it becomes a tab, no tab that shows
;; between a closed one and its right neighbour, and a tab bar that changes
;; with its window, not a frame before or after it. On the hidden test
;; display: a throwaway Rex server, the hub with brygga-panes drawing a
;; window per pane in a nested segel of this checkout's config.
;;
;;   snabb verify:tabflicker [--keep] [--shots]
;;
;; It records in the nested segel every layout segel solves (the windows it
;; shows and its tab bars) and every layout and tab bar it hands the GPU,
;; with the frame count at that moment; --shots also grabs the test display
;; with grim as fast as it can while each change runs (FLICKER_OUT keeps
;; them). Fails on any in-between state.
(ns brygga.tabflicker-e2e
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.nested-segel :as nv]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "brygga-tabflicker")
(def pane-class "dev.engstrand.RexPane")

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 50) (recur (+ t 50))))))

(defn- start! [root tag argv env]
  (let [f (str root "/" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec " (str/join " " (map #(str "'" % "'") argv)) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/" tag ".out") :err (str root "/" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- kill-ours!
  "Every process whose command line names ROOT: this run's brygga-panes and
  helpers, never the person's."
  [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(defn- api [s method params]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string params))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(def record-form
  ;; In the nested segel: each layout it solves when its state changes (what
  ;; shows and the tab bars), and each layout and UI tree sync-scene! hands
  ;; the GPU, with the frames drawn so far.
  '(let [log (atom [])
         ;; The pill labels as sync-scene! draws them: a reconcile's labels,
         ;; else the window's title.
         snap (fn [st] (let [s (segel.state/solve-active st)
                             labels (apply merge (vals (:ws-tab-labels st)))]
                         {:wins (mapv :id (:windows s))
                          :bars (mapv #(select-keys % [:members :active]) (:tab-bars s))
                          :labels (vec (for [b (:tab-bars s) m (:members b)]
                                         (or (get labels m) (get-in st [:windows m :title]))))}))]
     (intern (create-ns 'flick) 'log log)
     (intern (create-ns 'flick) 'snap snap)
     (add-watch segel.main/wm :flick
                (fn [_ _ o n]
                  (let [a (snap o) b (snap n)]
                    (when (not= a b)
                      (swap! log conj (assoc b :at (System/currentTimeMillis) :kind :state
                                             :frames (:frames (segel.core/perf))))))))
     (let [cl segel.core/commit-layout! cu segel.core/commit-ui!]
       (alter-var-root #'segel.core/commit-layout!
                       (constantly (fn [wins]
                                     (swap! log conj {:kind :layout :at (System/currentTimeMillis) :wins (mapv :id wins)
                                                      :frames (:frames (segel.core/perf))})
                                     (cl wins))))
       (alter-var-root #'segel.core/commit-ui!
                       (constantly (fn [tree]
                                     (swap! log conj {:kind :ui :at (System/currentTimeMillis)
                                                      :frames (:frames (segel.core/perf))})
                                     (cu tree)))))
     :ok))

(defn- log-since [segel t0]
  (vec (filter #(>= (:at %) t0) (nv/ctl segel '(deref flick/log)))))

(defn- panes [segel]
  (filter #(= pane-class (:class %)) (nv/ctl segel '(vec (segel.main/windows)))))

(defn misnumbered?
  "Whether a state's tab pills do not read 1..n in order (T431), or one
  still shows a relay's placeholder title."
  [{:keys [labels]}]
  (and (seq labels)
       (not= (map #(some->> (re-find #"^(?:\S+ )?(\d+)(?: |$)" (str %)) second parse-long) labels)
             (range 1 (inc (count labels))))))

(defn in-between
  "The states (the recorder's :state entries, the first where the change
  began) that are neither where it began nor where it ended: a layout
  showing more than the tab's one window, a tab bar whose members are not
  the start's or the end's, an active tab that is neither, or pills not
  numbered 1..n (one Rex group: the bar is the first)."
  [states]
  (let [s0 (first states) s1 (last states)]
    (vec (for [s (rest states)
               :when (or (> (count (:wins s)) 1)
                         (misnumbered? s)
                         (not ((set [(set (mapcat :members (:bars s0))) (set (mapcat :members (:bars s1)))])
                               (set (mapcat :members (:bars s)))))
                         (not ((set [(:active (first (:bars s0))) (:active (first (:bars s1)))])
                               (:active (first (:bars s))))))]
           s))))

(defn- shots!
  "Grab the test display with grim as fast as it can into DIR until the
  returned function is called; then the files."
  [dir]
  (fs/create-dirs dir)
  (let [script (str dir "/grab.sh")]
    (spit script (str "#!/bin/sh\ni=0\nwhile [ ! -e '" dir "/stop' ]; do\n"
                      "  grim -t ppm '" dir "/'$(printf %04d $i)'.ppm' 2>/dev/null; i=$((i+1))\ndone\n"))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    (let [proc (p/process "test-display" "--name" display "exec" "--" script)]
      (fn [] (spit (str dir "/stop") "") (deref proc 5000 nil)
        (sort (map str (fs/glob dir "*.ppm")))))))

(defn- step!
  "Run F (the change) with the recorder's log cleared; what segel did until
  it settled."
  [segel tag shots-dir f settle?]
  (Thread/sleep 1500)
  (let [stop (when shots-dir (shots! (str shots-dir "/" tag)))
        _ (Thread/sleep 300)
        t0 (System/currentTimeMillis)
        s0 (assoc (nv/ctl segel '(do (when-let [f (resolve 'segel.core/set-frame-audit!)] ((deref f) true))
                                     (when-let [f (resolve 'segel.core/reset-frame-audit!)] ((deref f)))
                                     (reset! flick/log [])
                                     (flick/snap @segel.main/wm))) :kind :state :at t0)]
    (f)
    (wait-for 15000 settle?)
    (Thread/sleep 1500)
    (let [files (when stop (stop))
          log (log-since segel t0)
          audit (nv/ctl segel '(when-let [f (resolve 'segel.core/frame-audit)] ((deref f))))
          states (into [s0] (filter #(= :state (:kind %)) log))]
      {:tag tag :log log :states states :in-between (in-between states) :audit audit :shots (count files)})))

(defn run! [root shots?]
  (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
  (let [bin (ts/stubs! (str root "/stubs"))
        _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config [{:label "shell"} {:label "two"} {:label "three"}])
        home (:root s)
        _ (fs/create-dirs (fs/path home ".local" "bin"))
        _ (doseq [b ["repos" "mux-tab" "mux-terminal"]]
            (fs/create-sym-link (fs/path home ".local" "bin" b) (fs/path checkout "desktop" "bin" b)))
        hub-sock (str root "/hub.sock")
        tenv (ts/env s)
        segel-bin (or (not-empty (System/getenv "SEGEL_BIN")) (nv/bin))
        segel (with-redefs [nv/bin (constantly segel-bin)]
                (nv/start! root display (str checkout "/desktop/configs/segel")
                           {"HOME" home "REX_SERVER" (get tenv "REX_SERVER") "REXMUX_REX" (get tenv "REXMUX_REX")
                            "PATH" (get tenv "PATH") "BRYGGA_WINDOWS_SOCKET" hub-sock "BRYGGA_WM" "segel"
                            "SEGEL_FRAME_AUDIT" "1"}))
        env0 (with-redefs [v/display display] (v/client-env s root config))
        run-dir (str (:root s) "/run")
        wd (str (fs/path (fs/parent (fs/path (get env0 "WAYLAND_DISPLAY"))) (:wayland segel)))
        _ (fs/create-sym-link (str run-dir "/" (:wayland segel)) wd)
        env (cond-> (merge env0 (nv/env segel true)
                           {"BRYGGA_WINDOWS_SOCKET" hub-sock
                            "BRYGGA_WM" "segel" "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_PANES_MODE" "own"
                            "BRYGGA_PANES_LOG" (str root "/panes.log")
                            "BRYGGA_PANES" (or (System/getenv "FLICKER_PANES") (str (fs/path (fs/parent (v/render-bin)) "brygga-panes")))})
              (not-empty (System/getenv "BRYGGA_GRID")) (assoc "BRYGGA_GRID" (System/getenv "BRYGGA_GRID")))
        hub (start! root "hub" [(str (fs/which "snabb")) "-Xmx32m" "windows"] env)
        do! (fn [action] (ts/rex! s "-C" "brygga" "do" action))
        shots-dir (when shots? (or (System/getenv "FLICKER_OUT") (str root "/shots")))
        tabs #(count (:windows (api s "session.view" {:session_id (:session_id (first (:sessions (api s "session.list" {}))))})))
        bar-n #(count (:members (first (nv/ctl segel '(:tab-bars (segel.state/solve-active @segel.main/wm))))))]
    (try
      (when-not (wait-for 40000 #(= 3 (count (filter (fn [w] (re-find #"^\S*\s*\d+ " (str (:title w)))) (panes segel)))))
        (throw (ex-info "three pane windows did not come up" {:windows (panes segel)})))
      (Thread/sleep 2000)
      (nv/ctl segel record-form)
      ;; The hub refuses commands until its engine has loaded them.
      (wait-for 20000 #(zero? (:exit (do! "mx.tab.select_1"))))
      (let [open (step! segel "open" shots-dir #(do! "mx.tab.new")
                        #(and (= 4 (tabs)) (= 4 (bar-n))))
            sw (step! segel "switch" shots-dir #(do! "mx.tab.select_2")
                      #(= (:active (first (:bars (nv/ctl segel '(flick/snap @segel.main/wm)))))
                          (second (:members (first (:bars (nv/ctl segel '(flick/snap @segel.main/wm))))))))
            close (step! segel "close" shots-dir #(do! "mx.tab.close")
                         #(and (= 3 (tabs)) (= 3 (bar-n))))
            bar (fn [s] (first (:bars s)))]
        ;; Where each change must end: the new tab shows; tab 2 shows on switch;
        ;; a closed tab's right neighbour shows (T438).
        [(assoc open :end-ok (let [[s0 s1] ((juxt first last) (:states open))]
                               (= (:active (bar s1)) (first (remove (set (:members (bar s0))) (:members (bar s1)))))))
         (assoc sw :end-ok (let [s1 (last (:states sw))]
                             (= (:active (bar s1)) (second (:members (bar s1))))))
         (assoc close :end-ok (let [[s0 s1] ((juxt first last) (:states close))
                                    ms (:members (bar s0))]
                                (= (:active (bar s1)) (second (drop-while #(not= % (:active (bar s0))) ms)))))])
      (finally
        (p/destroy-tree hub)
        (kill-ours! root)
        (nv/stop! segel)
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [keep? (some #{"--keep"} args)
        shots? (some #{"--shots"} args)
        root (str (fs/create-temp-dir {:prefix "brygga-tabflicker-"}))]
    (when-not (try
                (let [steps (run! root shots?)
                      audit-bad? (fn [{:keys [audit]}]
                                   (and (map? audit)
                                        (some pos? (map #(get audit % 0)
                                                        [:ui-desync :blank-pane :hole :reversal :mismatch-frames :gap-frames]))))
                      bad (filter #(or (seq (:in-between %)) (not (:end-ok %)) (audit-bad? %)) steps)]
                  (doseq [{:keys [tag states in-between audit shots log] :as step} steps]
                    (println tag ":" (count states) "states," (count (filter #(= :layout (:kind %)) log)) "layouts,"
                             (count (filter #(= :ui (:kind %)) log)) "tab bar commits," shots "shots,"
                             "audit:" (pr-str audit))
                    (doseq [st states] (println "   " (pr-str st)))
                    (doseq [e log :when (not= :state (:kind e))] (println "     gpu" (pr-str e)))
                    (when (seq in-between) (println "  FAIL in-between states:" (pr-str in-between)))
                    (when (audit-bad? step) (println "  FAIL frame-audit oracle:" (pr-str audit)))
                    (when-not (:end-ok step)
                      (println "  FAIL it ended on the wrong tab:" (pr-str (last states)))))
                  (if (seq bad)
                    (do (println "FAIL" (count bad) "changes failed flicker or frame-audit checks") false)
                    (do (println "tabflicker: ok") true)))
                (finally
                  (p/sh "test-display" "--name" display "stop")
                  (if keep? (println "kept" root) (fs/delete-tree root))))
      (System/exit 1))))
