#!/usr/bin/env snabb
;; snabb test/e2e.clj: bin/spejare against a real segel, headless and
;; throwaway (nested_segel.clj). It never uses the session's sockets, and
;; the command runs without any API key. SEGEL_BIN picks the segel, else the
;; monorepo's Bazel build, else PATH; SPEJARE_GATE_BIN the gate, as in
;; paths.clj; NESTED_SEGEL the harness.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/real-path *file*)))))
(babashka.classpath/add-classpath (str root "/src"))
(require '[spejare.paths :as paths])
(def monorepo (or (paths/monorepo root) (str (System/getenv "HOME") "/guix")))

(def harness (or (System/getenv "NESTED_SEGEL") (str monorepo "/desktop/lib/nested_segel.clj")))
(when-not (fs/exists? harness)
  (println "FAIL: no" harness "; set NESTED_SEGEL")
  (System/exit 1))
(load-file harness)

(def segel-bin
  (let [built (str monorepo "/bazel-bin/projects/segel/segel")]
    (or (not-empty (System/getenv "SEGEL_BIN"))
        (when (fs/exists? built) built)
        (nested-segel/bin))))
(def gate-bin (paths/gate (System/getenv) root))
(println "segel:" segel-bin)
(println "gate: " gate-bin)

(def dir (str (fs/create-temp-dir {:prefix "spejare-e2e-"})))
(def display (str "spejare-e2e-" (.pid (java.lang.ProcessHandle/current))))

(defn spejare [v & args]
  (let [{:keys [exit out err]}
        ;; A command that hangs is a failure, not a stuck check.
        (apply p/sh {:env (merge (into {} (filter #(#{"PATH" "HOME" "XDG_RUNTIME_DIR"} (key %)) (System/getenv)))
                                 {"VIRKE_FACTS_DISABLE" "1" "SPEJARE_GATE_BIN" gate-bin})}
               "timeout" "60" (str root "/bin/spejare") (first args) "--segel-socket" (:socket v) (rest args))]
    {:exit exit :err err
     :result (when-not (str/blank? out) (edn/read-string out))}))

(defn expect [what ok seen]
  (println (if ok "ok  " "FAIL") what)
  (when-not ok (throw (ex-info (str what ": " (pr-str seen)) {}))))

(defn in-terminal
  "Runs (F SAID) beside a terminal titled spejare-typing in segel V. SAID waits
  for the line typed into it."
  [v f]
  (let [fifo (str dir "/said")]
    (p/check (p/sh "mkfifo" fifo))
    (let [term (p/process {:out (str dir "/term.out") :err :out
                           :extra-env (merge (nested-segel/env v true) {"XDG_CONFIG_HOME" (str dir "/config")})}
                          "ghostty" "--title=spejare-typing" "--cursor-style-blink=false" "--gtk-single-instance=false"
                          "-e" "sh" "-c" (str "exec 3>" fifo "; head -n1 >&3"))
          reader (p/process {:out :string} "timeout" "90" "cat" fifo)]
      (try (f #(str/trimr (:out @reader)))
           (finally (p/destroy-tree term) (p/destroy-tree reader))))))

(defn has? [v sym] (true? (nested-segel/ctl v (list 'some? (list 'resolve (list 'quote sym))))))

(defn run [v]
  (nested-segel/ctl v '(do (swap! segel.main/wm segel.state/map-window {:id 41 :class "calc" :title "Budget"})
                           (swap! segel.main/wm segel.state/map-window {:id 42 :class "term" :title "Notes"})
                           (segel.main/sync-scene!)
                           nil))
  (let [marks #(nested-segel/ctl v '(vec (segel.main/annotations)))
        dry (spejare v "annotate" "--dry-run" "circle the budget window")
        [ring :as ops] (:ops (:result dry))]
    (expect "a dry run plans one ring on the named window"
            (and (= 0 (:exit dry)) (= :dry-run (:status (:result dry))) (= 1 (count ops))
                 (= [:ring "Budget"] [(:kind ring) (:label ring)]))
            dry)
    (when-not (has? v 'segel.main/set-annotations!)
      (println "note this segel has no set-annotations! yet: checking the fallback, then a stand-in for it")
      (let [r (spejare v "annotate" "circle the budget window")]
        (expect "an older segel is told apart, by name"
                (and (= 1 (:exit r)) (= :unsupported (:status (:result r))) (str/includes? (:err r) "set-annotations!"))
                r))
      (nested-segel/ctl v '(let [marks (atom [])]
                             (intern 'segel.main 'set-annotations! (fn [ops] (reset! marks ops) {:ok true :count (count ops)}))
                             (intern 'segel.main 'clear-annotations! (fn [] (reset! marks []) {:ok true}))
                             (intern 'segel.main 'annotations (fn [] @marks))
                             nil)))
    (let [r (spejare v "annotate" "circle the budget window")
          [m :as drawn] (marks)]
      (expect "annotate draws the planned ring in segel"
              (and (= 0 (:exit r)) (= :drawn (:status (:result r))) (= 1 (count drawn))
                   (= :ring (:kind m))
                   (every? #(< (abs (- (double (% m)) (% ring))) 1.0) [:x :y :r]))
              [r drawn]))
    (let [r (spejare v "annotate" "box 99999,10")]
      (expect "the gate refuses a mark off the screen and segel keeps the old one"
              (and (= 3 (:exit r)) (= :invalid-action (:refusal (:result r))) (= 1 (count (marks))))
              [r (marks)]))
    (let [r (spejare v "clear")]
      (expect "clear takes the marks away"
              (and (= 0 (:exit r)) (= [] (marks)))
              [r (marks)]))
    (if (has? v 'segel.main/agent-seat-state)
      (in-terminal v
        (fn [said]
          (let [text "The 7 quick (brown) foxes: 100% of ~them_ [x] {y} <z> \\ | `'\" ^&*#$@!?,./-=+"
                ;; Until the terminal shows, there is no such window to click, and while it
                ;; first paints the screen is stale. Only a run that did nothing is repeated.
                r (loop [n 400]
                    (let [r (spejare v "control" "--allow-test-cap" (str "click spejare-typing; type " text "; press enter"))]
                      (if (and (#{:target-unclear :stale-version} (:refusal (:result r))) (= 0 (:actions (:result r))) (pos? n))
                        (recur (dec n))
                        r)))]
            (expect "control clicks a real terminal and types into it, every kind of character"
                    (and (= 0 (:exit r)) (= :done (:status (:result r))) (= text (said)))
                    r)
            (expect "and gives the seat back"
                    (not (:active (nested-segel/ctl v '(segel.main/agent-seat-state))))
                    r))))
      (let [r (spejare v "control" "--allow-test-cap" "click budget; type hi")]
        (expect "a segel without an agent seat is refused control"
                (and (= 3 (:exit r)) (= :unavailable (:refusal (:result r))) (= 0 (:actions (:result r))))
                r)))))

(defn start
  "sway under test-display sometimes loses its start on a loaded machine."
  [tries]
  (let [v (try (nested-segel/start! dir display) (catch clojure.lang.ExceptionInfo e (if (= 1 tries) (throw e) nil)))]
    (or v (do (println "nested segel did not start; trying again") (recur (dec tries))))))

(def code
  (try
    (binding [nested-segel/*bin* segel-bin]
      (let [v (start 3)]
        (try (run v) 0 (finally (nested-segel/stop! v)))))
    (catch Exception e (println "FAIL:" (ex-message e)) 1)
    (finally
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree dir))))
(shutdown-agents)
(System/exit code)
