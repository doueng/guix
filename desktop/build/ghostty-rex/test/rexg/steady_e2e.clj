(ns rexg.steady-e2e
  "Rex's windows hold still when the person arrives (T277): the windows-mode
  hub with rexg-panes against a throwaway Rex server, in your Hyprland config
  nested and hidden on special:test-display of yours (Hyprland will not run
  headless or nest in sway, and the hidden sway display has no groups).

  Rex's three startup tabs are one group on workspace 1; a stand-in for
  Chrome has the focus on workspace 2. Each case changes something, shows
  workspace 1 and samples every Rex window's workspace, place and size for a
  few seconds; it fails if any shown window moves after the switch:
  - back with nothing changed;
  - back after an agent opened a tab while the person was away;
  - back after M-x Client: reload (a new hub with the same windows);
  - a project switch and back (Alt+Space ., Alt+Space TAB `) on Rex.

    bb verify:steady [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rexg.placement-e2e :as pe]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def class "dev.engstrand.RexPane")
(def chrome "test.chrome")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") name (if detail (str "- " detail) ""))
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

;; ---- geometry ----

(defn- layout
  "The Rex windows Hyprland shows on workspace WS: {address [x y w h]}."
  [env ws]
  (let [cs (json/parse-string (:out (p/sh {:extra-env env} "hyprctl" "-j" "clients")) true)]
    (into (sorted-map) (for [c cs :when (and (= class (:class c)) (= ws (get-in c [:workspace :name])))]
                         [(:address c) (into (vec (:at c)) (:size c))]))))

(defn- monitor
  "The nested Hyprland's output size: your Hyprland tiles its window, so it
  changes when another nested session starts or stops beside it."
  [env]
  (let [m (first (json/parse-string (:out (p/sh {:extra-env env} "hyprctl" "-j" "monitors")) true))]
    [(:width m) (:height m)]))

(defn moves
  "The moves in SAMPLES ([[t [monitor layout]] ..]): a window shown in two
  samples in a row at different places, while the output kept its size. A
  window that comes or goes (a tab opened or closed) is no move; one that
  comes beside the others moves them."
  [samples]
  (for [[[_ [m1 l1]] [t [m2 l2]]] (partition 2 1 samples)
        :when (= m1 m2)
        [w r] l2
        :when (and (contains? l1 w) (not= r (l1 w)))]
    {:t t :window w :from (l1 w) :to r}))

(defn hops
  "How many times the windows in SAMPLES moved: samples in a row, at one
  output size, where a window shown in both changed place. A switch that
  changes the layout once (a split shown beside the group) is one hop."
  [samples]
  (count (for [[[_ [m1 l1]] [_ [m2 l2]]] (partition 2 1 samples)
               :when (and (= m1 m2) (some (fn [[w r]] (and (contains? l1 w) (not= r (l1 w)))) l2))]
           true)))

(defn- sample
  "The output's size and the layout of WS every few ms for MS:
  [[t-ms [monitor layout]] ..], repeats dropped."
  [env ws ms]
  (let [t0 (System/currentTimeMillis)]
    (loop [out []]
      (let [t (- (System/currentTimeMillis) t0)]
        (if (> t ms)
          out
          (let [l [(monitor env) (layout env ws)]]
            (recur (if (= l (second (peek out))) out (conj out [t l])))))))))

(defn- final-layout [ss] (second (second (peek ss))))

(defn- switch!
  "Run ACT on Rex and check the windows moved at most ONCE times and end
  in RECTS places (1: all in the group)."
  [env what once rects act]
  (let [ss (future (sample env "1" 5000))]
    (Thread/sleep 300)
    (act)
    (check! what (<= (hops @ss) once) (str (hops @ss) " hops: " (pr-str @ss)))
    (check! (str what ": the windows end in " rects " place(s)") (= rects (count (set (vals (final-layout @ss)))))
            (pr-str (final-layout @ss)))))

(defn- steady!
  "Show workspace 1 and check that the Rex windows there are where they
  will stay from the first frame on."
  [wm env what]
  ;; Hyprland keeps a hidden workspace's layout: the first samples, from
  ;; before the switch, are what its first frame draws.
  (let [ss (future (sample env "1" 3300))
        _ (Thread/sleep 300)
        _ ((:show-ws! wm) 1)
        ss @ss
        final (final-layout ss)]
    (check! (str what ": Rex's windows are shown on workspace 1") (seq final) (pr-str final))
    (check! (str what ": no window moves after the switch") (empty? (moves ss)) (pr-str (moves ss)))
    ss))

(defn- away!
  "The person goes to the stand-in Chrome on workspace 2."
  [wm]
  ((:show-ws! wm) 2)
  (some->> ((:windows wm)) (some #(when (= chrome (:class %)) %)) ((:focus! wm)))
  (wait-for 5000 #(= chrome (:class (some (fn [w] (when (:focused w) w)) ((:windows wm)))))))

(defn- run! [wm root]
  (let [bin (ts/stubs! (str root "/stubs"))
        s (ts/start! {:root (str root "/srv") :restore true :path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config)
        sock (str root "/hub.sock")
        henv (:env wm)
        env (merge (ts/env s)
                   {"PATH" (v/hyprland-path (get (ts/env s) "PATH")) "REXG_CONFIG" config "REXG_RENDER" (v/render-bin)}
                   {"GHOSTTY_REX_WINDOWS_SOCKET" sock "GHOSTTY_REX_PANES" "own" "GHOSTTY_REX_FOCUS" "1"
                    "REXG_PANES" (str (fs/path (fs/parent (v/render-bin)) "rexg-panes"))
                    "REXG_PANES_LOG" (str root "/panes.log")}
                   henv)
        hub (atom (#'pe/start-hub! wm root env))
        do! (fn [& args] (apply ts/rex! s "-C" "ghostty-rex" "do" args))
        chrome-proc (atom nil)]
    (try
      (check! "the startup tabs are one group on workspace 1"
              (wait-for 30000 #(let [l (layout henv "1")] (and (= 3 (count l)) (= 1 (count (set (vals l)))))))
              (pr-str (layout henv "1")))
      ((:show-ws! wm) 2)
      (reset! chrome-proc ((:spawn wm) ["ghostty" "--gtk-single-instance=false" (str "--class=" chrome) "-e" "sleep" "100000"] {}))
      (check! "the stand-in Chrome has the focus on workspace 2" (away! wm))
      (Thread/sleep 1500)
      (steady! wm henv "back with nothing changed")
      (away! wm)
      ;; An agent opens a tab while the person is on Chrome.
      (let [sid (:session_id (session s "main"))]
        (api s "session.new_window" {:session_id sid :window_label "agent" :focus false
                                     :layout {:block {:flavor "com.superlogical.terminal.shell" :label "agent"
                                                      :options {:shell (str (fs/which "bash")) :cwd (:root s)}}}}))
      (wait-for 15000 #(= 4 (count (filter (fn [w] (= class (:class w))) ((:windows wm))))))
      (Thread/sleep 2500)
      (steady! wm henv "back after an agent opened a tab")
      (check! "the agent's tab joined the group"
              (let [l (layout henv "1")] (and (= 4 (count l)) (= 1 (count (set (vals l))))))
              (pr-str (layout henv "1")))
      (away! wm)
      (do! "mx.client.reload")
      (Thread/sleep 6000)
      (steady! wm henv "back after M-x Client: reload")
      ;; On Rex: a project switch and back.
      (let [project (str (:root s) "/projects/demo")]
        (fs/create-dirs project)
        (Thread/sleep 1000)
        (switch! henv "a project switch keeps the windows in place" 0 1
                 #(do! "mx.session.open_project" (str "dir=" project)))
        (Thread/sleep 1000)
        (switch! henv "switching back keeps the windows in place" 0 1 #(do! "mx.session.last"))
        ;; The project's first tab gets a split: a switch now changes the
        ;; layout, once, with no steps between.
        (Thread/sleep 1000)
        (do! "mx.session.last")
        (Thread/sleep 3000)
        (do! "mx.pane.split_right")
        (Thread/sleep 2000)
        (check! "the split tiles beside the tabs' group" (wait-for 10000 #(= 2 (count (set (vals (layout henv "1")))))) (pr-str (layout henv "1")))
        (switch! henv "to a session without the split, the windows move once" 1 1 #(do! "mx.session.last"))
        (Thread/sleep 1000)
        (switch! henv "and back to the split, once" 1 2 #(do! "mx.session.last")))
      (finally
        (#'pe/stop-hub! @hub sock)
        (some-> @chrome-proc p/destroy-tree)
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-steady-"}))]
    (println "steady run in" root)
    (let [wm (try (#'pe/hyprland-wm root)
                  (catch Throwable e (check! "the nested Hyprland starts" false (ex-message e)) nil))]
      (when wm
        (try (run! wm root)
             (catch Throwable e (check! "the run" false (or (ex-message e) (str e))))
             (finally ((:stop! wm))))))
    (let [failed (remove :ok @results)]
      (spit (str root "/results.edn") (pr-str @results))
      (println (format "steady: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
