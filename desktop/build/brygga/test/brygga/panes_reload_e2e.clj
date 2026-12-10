(ns brygga.panes-reload-e2e
  "make refresh replaces a stale brygga-panes without losing a pane (T218,
  W384), end to end on the hidden test display (test-display's sway, T200):
  the windows-mode hub with brygga-panes against a throwaway Rex server, its
  brygga-panes reached through a link that stands in for Home's profile.

  Two handovers, each through stale.panes/reload!, what make refresh runs:
  1. From Home's installed brygga-panes, a build from before retire, to this
     checkout's, with a Rex window focused: every pane gets a new window on
     workspace 2, the focus stays on Rex's focused pane, typing reaches the
     pane, and the old process, left windowless, is stopped by its pid.
  2. From that build to another copy of it, with Chrome focused on
     workspace 1: the retired process exits by itself, the focus stays on
     Chrome and workspace 1 stays shown.
  Each time no window of the old process is left and none of a pane is
  missing: the windows' titles, tab by tab, are what they were.

    bb verify:panes-reload [--keep]"
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.placement-e2e :as pe]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(cp/add-classpath (str checkout "/desktop/lib"))
(require '[stale.panes :as panes])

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
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn- rex-windows [wm] (filter #(= class (:class %)) ((:windows wm))))
(defn- focused [wm] (some #(when (:focused %) %) ((:windows wm))))

(defn- sway-titles
  "Each Rex window's title, from sway's tree: {con-id title}."
  []
  (let [t (json/parse-string (:out (p/sh "test-display" "--name" pe/display "exec" "--" "swaymsg" "-t" "get_tree")) true)]
    (into {} (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (= class (:app_id n))]
               [(str (:id n)) (:name n)]))))

(defn- panes-pids
  "The brygga-panes processes serving SOCK, the test hub: found by their
  command line, which names it. Only ever stopped by pid."
  [sock]
  (set (keep parse-long (str/split-lines (:out (p/sh "pgrep" "-f" (str "brygga-panes --open " sock)))))))

(defn- alive? [pid]
  (let [s (try (slurp (java.io.FileReader. (str "/proc/" pid "/stat"))) (catch Exception _ nil))]
    (boolean (and s (not (re-find #"\) Z " s))))))

(defn- exe [pid] (try (str (fs/read-link (str "/proc/" pid "/exe"))) (catch Exception _ nil)))

(defn- hand-over!
  "What make refresh does for the stale brygga-panes PID; returns reload!'s
  answer and whether it stopped the process by pid."
  [pid env]
  (let [stopped (atom false)
        argv (vec (remove str/blank? (str/split (slurp (java.io.FileReader. (str "/proc/" pid "/cmdline"))) #"\x00")))
        r (panes/reload! {:pid pid :start-ms 0 :argv argv :env env :alive? alive?
                          :stop! (fn [pid _] (reset! stopped true) (p/sh "kill" (str pid)))})]
    (assoc r :stopped @stopped)))

(defn- painted-slots
  "The slots brygga-panes' log says got a snapshot painted, after offset FROM."
  [log from]
  (let [s (if (fs/exists? log) (slurp log) "")]
    (set (map second (re-seq #"slot (\d+): painted [1-9]\d* bytes" (subs s (min from (count s))))))))

(defn- round!
  "One handover from the build LINK points at to NEW-BUILD; WHO is what has
  the focus: :rex or :chrome."
  [wm sock link new-build who env tag]
  (let [log (get env "BRYGGA_PANES_LOG")
        from (if (fs/exists? log) (count (slurp log)) 0)
        before-wins (set (map :id (rex-windows wm)))
        before-titles (sort (vals (sway-titles)))
        before-focus (get (sway-titles) (:id (focused wm)))
        [old & more] (seq (panes-pids sock))
        _ (check! (str tag ": one brygga-panes runs before") (and old (empty? more)) (pr-str (panes-pids sock)))
        _ (fs/delete-if-exists link)
        _ (fs/create-sym-link link new-build)
        r (hand-over! old env)]
    (check! (str tag ": the hub hands over every window") (zero? (:exit r)) (pr-str r))
    (check! (str tag ": the old brygga-panes is gone") (wait-for 5000 #(not (alive? old))))
    (check! (str tag (if (= who :rex) ": the old one, from before retire, was stopped by pid" ": the retired one exited by itself"))
            (= (= who :rex) (:stopped r)) (pr-str r))
    (let [[new & more] (seq (panes-pids sock))]
      (check! (str tag ": one new brygga-panes runs the new build")
              (and new (empty? more) (= (str (fs/real-path new-build)) (exe new))) (pr-str [new (exe new) new-build])))
    (let [after (rex-windows wm)]
      (check! (str tag ": every pane has a new window and none of the old ones is left")
              (and (= (count before-wins) (count after)) (not-any? (comp before-wins :id) after))
              (pr-str [before-wins (map :id after)]))
      (check! (str tag ": every Rex window is on workspace 2") (every? #(= "2" (:ws %)) after) (pr-str (map (juxt :id :ws) after))))
    (check! (str tag ": each new window painted its pane's snapshot")
            (wait-for 20000 #(<= (count before-wins) (count (painted-slots log from)))) (pr-str (painted-slots log from)))
    (check! (str tag ": the windows show the same panes, tab by tab")
            (wait-for 5000 #(= before-titles (sort (vals (sway-titles))))) (pr-str [before-titles (sort (vals (sway-titles)))]))
    (if (= who :rex)
      (let [f (wait-for 5000 #(let [f (focused wm)] (when (= class (:class f)) f)))]
        (check! (str tag ": the focus stays on Rex, on the same pane")
                (and f before-focus (= before-focus (get (sway-titles) (:id f))))
                (pr-str [before-focus (some->> f :id (get (sway-titles)))])))
      (do (check! (str tag ": the focus stays on Chrome") (= chrome (:class (focused wm))) (pr-str (focused wm)))
          (check! (str tag ": workspace 1 is still shown") (= "1" ((:shown-ws wm))) ((:shown-ws wm)))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-panes-reload-"}))
        installed (some-> (fs/which "brygga-panes") fs/real-path str)
        built (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))
        copy (str root "/brygga-panes-next")
        link (str root "/profile/bin/brygga-panes")
        wm (#'pe/sway-wm)]
    (println "panes reload run in" root)
    (fs/copy built copy)
    (fs/create-dirs (fs/parent link))
    ;; The old build: Home's when installed, which predates retire; else this one.
    (fs/create-sym-link link (or installed built))
    (let [bin (ts/stubs! (str root "/stubs"))
          s (ts/start! {:root (str root "/srv") :restore true :path-prepend bin})
          config (str root "/config.edn")
          _ (v/config! s config)
          sock (str root "/hub.sock")
          env (merge (ts/env s)
                     {"PATH" (v/session-path (get (ts/env s) "PATH")) "BRYGGA_CONFIG" config "BRYGGA_RENDER" (v/render-bin)
                      "BRYGGA_WINDOWS_SOCKET" sock "BRYGGA_PANES_MODE" "own" "BRYGGA_PANES" link
                      "BRYGGA_PANES_LOG" (str root "/panes.log") "BRYGGA_LOG" (str root "/hub.log")
                      "PLACEMENT_ERR" (str root "/hub.err")}
                     (:env wm))
          hub ((:spawn wm) [(str (fs/which "snabb")) "--config" (str here "/bb.edn") "-Xmx32m" "windows"] env)
          chrome-proc (atom nil)]
      (try
        (check! "the hub opens a window per startup tab" (wait-for 30000 #(<= 3 (count (rex-windows wm)))) (pr-str ((:windows wm))))
        (Thread/sleep 1500)
        (doseq [w (rex-windows wm)] ((:move! wm) w 2))
        ((:show-ws! wm) 2)
        (check! "Rex's windows are on workspace 2" (wait-for 5000 #(every? (fn [w] (= "2" (:ws w))) (rex-windows wm))))
        ;; sway tells the hub nothing of focus (segel does), so the person's
        ;; window is the one of Rex's focused pane, the first tab's.
        ((:focus! wm) (some (fn [[id t]] (when (str/starts-with? t "1 ") {:id id})) (sway-titles)))
        (wait-for 5000 #(= class (:class (focused wm))))
        (Thread/sleep 1000)
        (round! wm sock link built :rex env (str "installed -> this build (" (if installed "Home's" "none installed") ")"))
        ;; Typing reaches the pane through the new window.
        (p/sh "test-display" "--name" pe/display "exec" "--" "wtype" "echo handed-over-ok\n")
        (check! "typing in the new window reaches the pane"
                (wait-for 10000 #(str/includes? (:out (ts/rex! s "capture")) "handed-over-ok"))
                (:out (ts/rex! s "capture")))
        ;; Chrome on workspace 1 has the focus; then the second handover.
        ((:show-ws! wm) 1)
        (reset! chrome-proc ((:spawn wm) ["ghostty" "--gtk-single-instance=false" (str "--class=" chrome) "-e" "sleep" "100000"] {}))
        (check! "Chrome is focused on workspace 1" (wait-for 15000 #(= chrome (:class (focused wm)))))
        (Thread/sleep 1000)
        (round! wm sock link copy :chrome env "this build -> the next")
        (catch Throwable e (check! "the run" false (or (ex-message e) (str e))))
        (finally
          (p/destroy-tree hub)
          (doseq [pid (panes-pids sock)] (p/sh "kill" (str pid)))
          (some-> @chrome-proc p/destroy-tree)
          (try (ts/stop! s) (catch Exception _ nil))
          ((:stop! wm)))))
    (let [failed (remove :ok @results)]
      (spit (str root "/results.edn") (pr-str @results))
      (println (format "panes reload: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
