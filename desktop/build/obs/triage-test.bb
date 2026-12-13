#!/usr/bin/env snabb
;; obs auto-triage (T464): which anomalies it sees, what its gate files, holds
;; or drops, and a run that writes evidence and files into a stand-in varv.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib:" (or (System/getenv "VARV_CHECKOUT") (str (fs/home) "/projects/varv")) "/src"))
(require '[obs.triage :as t] '[obs.incidents :as inc] '[obs.span :as span])

(def today "2026-12-13")
(def hour 3600000)
;; 2026-12-13 12:00 local time.
(def noon (.toEpochMilli (.toInstant (.atZone (java.time.LocalDateTime/parse "2026-12-13T12:00:00") (java.time.ZoneId/systemDefault)))))

(deftest a-spinning-daemon-is-high-a-busy-browser-is-nothing
  (let [as (t/detect {:cpu-top [{:name "chrome renderer" :core-pct 80.0} {:name "wireplumber" :core-pct 35.0}
                                {:name "pipewire" :core-pct 3.0}]})]
    (is (= ["cpu:wireplumber"] (map :signature as)))
    (is (= :high (:severity (first as))))
    (is (= "wireplumber at 35% of a core for 30 minutes" (:title (first as))))))

(deftest crashes-today-and-failures-across-days
  (let [crashes [{:service "dbus" :day today :crashes 7 :disabled 1 :how {"SIGKILL" 7 "disabled (respawning too fast)" 1}}
                 {:service "varv-super" :day today :crashes 2 :disabled 0 :how {"exit 1" 2}}
                 {:service "view" :day "2026-12-10" :crashes 9 :disabled 0 :how {"SIGABRT" 9}}]
        lines (for [d ["09" "11" "13"]] (str "2026-12-" d " 12:00:36 Service socratic-serve could not be started."))
        fails (inc/start-failures (concat lines ["2026-12-13 12:00:36 Service socratic-serve failed to start."]) "2026-12-06 00:00:00")
        as (t/detect {:crashes crashes :start-failures fails :today today})]
    (is (= 3 (count fails)) "one row per service and day, from could not be started")
    (is (= ["disabled:dbus" "recurring:socratic-serve"] (map :signature as))
        "2 crashes is not an anomaly; 9 crashes on another day is not today's")
    (is (str/starts-with? (:title (first as)) "dbus was disabled after crashing 7 times today (7 SIGKILL"))
    (is (= "socratic-serve failed on 3 of the last 7 days (could not be started)" (:title (second as))))
    (is (= [:high :medium] (map :severity as)))))

(deftest a-service-that-ran-again-since-its-failures-is-history
  (let [log ["2026-12-13 09:00:00 Service socratic-serve could not be started."
             "2026-12-13 16:38:29 Service view (PID 1) exited with 1."
             "2026-12-13 16:38:41 Service view has been disabled."
             "2026-12-13 16:38:30 Service loop (PID 2) exited with 1."
             "2026-12-13 16:40:00 Configuration successfully loaded from '/tmp/hsr-1/shepherd.conf'."
             "2026-12-13 18:38:23 Configuration successfully loaded from '/gnu/store/aaa-shepherd.conf'."
             "2026-12-13 18:38:23 Service view has been started."
             "2026-12-13 18:38:23 Service loop has been started."
             "2026-12-13 18:38:25 Service loop (PID 3) exited with 1."
             "2026-12-13 18:38:26 Service late (PID 4) exited with 1."
             "2026-12-13 18:39:00 Service late has been started."
             "2026-12-13 18:40:00 Service calm (PID 5) terminated with signal 15."]
        rec (inc/recovered log "2026-12-13 18:30:00")]
    (testing "recovered by the time the services had run"
      (is (= #{"view" "socratic-serve" "late"} (inc/recovered log "2026-12-13 18:45:00"))
          "view started again; socratic-serve is gone from a Home that restarted; loop fails after each start; a stop is no failure"))
    (testing "a test's Shepherd config, outside the store, is not the Home restarting"
      (is (= #{} rec)))
    (testing "a start younger than the cut-off does not count yet"
      (is (= #{"view" "socratic-serve"} (inc/recovered log "2026-12-13 18:38:30"))))
    (let [crashes [{:service "view" :day today :crashes 7 :disabled 1 :how {"exit 1" 7}}
                   {:service "loop" :day today :crashes 6 :disabled 0 :how {"exit 1" 6}}]
          fails (for [d ["09" "11" "13"]] {:service "socratic-serve" :day (str "2026-12-" d) :failures 1})]
      (is (= ["crash:loop"] (map :signature (t/detect {:crashes crashes :start-failures fails :today today
                                                       :recovered #{"view" "socratic-serve"}})))
          "only the loop still needs care"))))

(defn anomaly [sig sev] {:signature sig :severity sev :title sig :fix "fix it"})
(def cfg t/defaults)

(deftest the-gate-guards-against-noise
  (testing "below the threshold is dropped"
    (let [{:keys [file dropped]} (t/gate [(anomaly "a" :low)] cfg {} noon)]
      (is (empty? file))
      (is (= [{:signature "a" :why "low is below medium"}] dropped))))
  (testing "a signature files once per quiet period"
    (let [{s :state f1 :file} (t/gate [(anomaly "a" :high)] cfg {} noon)
          {f2 :file d2 :dropped} (t/gate [(anomaly "a" :high)] cfg s (+ noon hour))
          {f3 :file} (t/gate [(anomaly "a" :high)] cfg s (+ noon (* 8 t/day-ms)))]
      (is (= ["a"] (map :signature f1)))
      (is (empty? f2))
      (is (= "filed within the quiet period" (:why (first d2))))
      (is (= ["a"] (map :signature f3)) "after 7 days it may file again")))
  (testing "at most max-per-day messages a day; the rest wait for a digest"
    (let [as (map #(anomaly (str "s" %) :high) (range 5))
          {:keys [file digest state]} (t/gate as cfg {} noon)]
      (is (= ["s0" "s1" "s2"] (map :signature file)))
      (is (empty? digest))
      (is (= ["s3" "s4"] (map :signature (:queue state))))
      (let [{f :file d :digest s2 :state} (t/gate as cfg state (+ noon hour))]
        (is (empty? f))
        (is (empty? d) "the day's three are spent")
        (is (= ["s3" "s4"] (map :signature (:queue s2))) "queued once, not again")
        (let [{d :digest s3 :state} (t/gate [] cfg s2 (+ noon t/day-ms))]
          (is (= ["s3" "s4"] (map :signature d)) "a day later they go out in one digest")
          (is (empty? (:queue s3)))
          (is (= 1 (count (filter #(> % noon) (:sent s3)))) "the digest is one message"))))))

(deftest digest-mode-files-one-message-a-day-after-the-hour
  (let [dcfg (assoc cfg :mode :digest)
        early (- noon (* 5 hour))                       ; 07:00, before the digest hour
        {f :file d :digest s :state} (t/gate [(anomaly "a" :high) (anomaly "b" :medium)] dcfg {} early)]
    (is (and (empty? f) (empty? d)))
    (is (= ["a" "b"] (map :signature (:queue s))))
    (let [{d :digest s2 :state} (t/gate [] dcfg s noon)]
      (is (= ["a" "b"] (map :signature d)))
      (let [{d :digest s3 :state} (t/gate [(anomaly "c" :high)] dcfg s2 (+ noon hour))]
        (is (empty? d) "one digest a day")
        (is (= ["c"] (map :signature (:queue s3))))))))

(deftest a-run-writes-evidence-and-files-into-varv-tagged-automatic
  (binding [span/*dir* (str (fs/create-temp-dir {:prefix "triage-test"}))]
    (let [sent (atom [])
          facts {:cpu-top [{:name "wireplumber" :core-pct 35.0}]}
          opts {:now noon :window {:host {:cpu-mean-pct 40.0}} :config cfg
                :log-lines ["2026-12-13 11:00:00 Service wireplumber (PID 9) exited with 1." "2026-12-13 11:00:01 Service other started."]}
          r (t/run! facts (assoc opts :file! #(do (swap! sent conj %) nil)))
          [msg] @sent
          ev (second (re-find #"Evidence: (\S+)\. " msg))]
      (is (= ["cpu:wireplumber"] (:filed r)))
      (is (str/starts-with? msg "auto-triage (high, cpu:wireplumber): wireplumber at 35% of a core for 30 minutes."))
      (is (str/includes? msg "auto-fix: off"))
      (is (not (re-find #"^T\d+" msg)) "never starts with a thread handle")
      (let [text (slurp ev)]
        (is (str/includes? text "== obs window"))
        (is (str/includes? text ":cpu-mean-pct 40.0"))
        (is (str/includes? text "== processes"))
        (is (str/includes? text "exited with 1"))
        (is (not (str/includes? text "Service other")) "only the log lines naming its subject"))
      (testing "the same anomaly five minutes later files nothing"
        (is (empty? (:filed (t/run! facts (assoc opts :now (+ noon 300000) :file! #(do (swap! sent conj %) nil))))))
        (is (= 1 (count @sent))))
      (testing "when varv refuses, nothing counts as filed and it waits an hour"
        (let [f2 {:cpu-top [{:name "pipewire" :core-pct 50.0}]}
              r2 (t/run! f2 (assoc opts :now (+ noon 600000) :file! (constantly "varv say: invalid origin")))
              r3 (t/run! f2 (assoc opts :now (+ noon 900000) :file! #(do (swap! sent conj %) nil)))
              r4 (t/run! f2 (assoc opts :now (+ noon 600000 hour) :file! #(do (swap! sent conj %) nil)))]
          (is (= "varv say: invalid origin" (:error r2)))
          (is (= {:backoff "varv say: invalid origin"} r3))
          (is (= ["cpu:pipewire"] (:filed r4)))))
      (testing "a partial failure: what was sent counts, what was not waits in the queue with its evidence"
        (let [f3 {:cpu-top [{:name "upowerd" :core-pct 40.0} {:name "polkitd" :core-pct 30.0}]}
              n (atom 0)
              r (t/run! f3 (assoc opts :now (+ noon (* 3 hour)) :file! (fn [_] (when (= 2 (swap! n inc)) "down"))))
              st (t/read-state)]
          (is (= ["cpu:upowerd"] (:filed r)))
          (is (contains? (:filed st) "cpu:upowerd"))
          (is (not (contains? (:filed st) "cpu:polkitd")))
          (is (= ["cpu:polkitd"] (:queued (t/run! f3 (assoc opts :now (+ noon (* 5 hour)) :file! (constantly nil)))))
              "after the back-off the unsent one is seen again (queued: the day's 3 are spent); the sent one is quiet")))
      (testing "a digest that fails to send stays queued with its evidence"
        (let [st (t/read-state)
              q [(assoc (anomaly "q1" :high) :evidence "/e/q1")]
              _ (spit (t/state-file) (pr-str (assoc st :queue q :sent [] :digest-day nil :error-at nil)))
              r (t/run! {} (assoc opts :now (+ noon t/day-ms) :file! (constantly "down")))]
          (is (= "down" (:error r)))
          (is (= ["q1"] (map :signature (:queue (t/read-state)))))
          (is (= "/e/q1" (:evidence (first (:queue (t/read-state))))))))
      (testing "a dry run says what it would file"
        (is (= ["cpu:wireplumber"] (:would-file (t/run! facts (assoc opts :now (+ noon (* 30 t/day-ms)) :dry-run true))))))
      (testing "mode :off does nothing"
        (is (= {:off true} (t/run! facts (assoc opts :config (assoc cfg :mode :off)))))))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
