(ns utkik.dst-test
  "Differential Z3-Zig vs Clojure verification, Deterministic Simulation Testing (DST),
   and thin real-boundary daemon/hook integration tests for `utkik`."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [utkik.client :as client]
            [utkik.core :as core]
            [utkik.model :as model]
            [utkik.server :as server]
            [utkik.signal :as sig]
            [utkik.store :as store])
  (:import [java.util Random]))

(deftest differential-z3-zig-core-test
  (testing "Z3-compiled native Zig utkik-core binary matches reference exhaustively"
    (is (core/native-available?) "Expected UTKIK_CORE_BIN native Zig binary to be available")
    (doseq [tm [false true] ops [false true] orch [false true] sp [false true]
            :let [m {:targets-mission tm :is-ops ops :explicit-orchestrate orch :explicit-spawn sp}]]
      (is (= (core/ref-classify-intent m) (core/classify-intent m))))
    (doseq [en [false true] own [false true] ex [false true] mode core/accept-modes rm [false true]
            :let [m {:source-enabled en :actor-owner own :is-explicit ex :accept-mode mode :rule-matched rm}]]
      (is (= (core/ref-admit-signal m) (core/admit-signal m))))
    (doseq [act [false true] cs [false true] st [false true]]
      (is (= (core/ref-select-delivery act cs st) (core/select-delivery act cs st))))
    (doseq [s core/gate-states k core/gate-kinds a core/gate-actions
            [ev cv] [[1 1] [1 2]] own [false true]]
      (is (= (core/ref-step-gate s k a ev cv own) (core/step-gate s k a ev cv own))))
    (doseq [p core/mission-phases ev core/mission-events own [false true]]
      (is (= (core/ref-step-mission p ev own) (core/step-mission p ev own))))
    (doseq [og [false true] fr [false true] ar [false true] qp [false true] arch [false true] n [0 1 5]]
      (let [f {:has-open-gate og :has-failed-run fr :has-active-run ar :has-queued-prompt qp :archived arch}]
        (is (= (core/ref-classify-attention f n) (core/classify-attention f n)))))
    (doseq [h [false true] rl [false true] cw [false true] cf [false true] cs [false true]
            nw [false true] nf [false true] ns [false true]]
      (let [caps {:healthy h :rate-limited rl :can-workspace cw :can-fork cf :can-steer cs}
            req {:needs-workspace nw :needs-fork nf :needs-steer ns}]
        (is (= (core/ref-can-use-provider caps req) (core/can-use-provider caps req)))))))

(defn- check-global-invariants! [state reached]
  (doseq [[mid m] (:missions state)]
    (let [{:keys [attention rank]} (model/mission-attention m)
          open-gate? (= :open (get-in m [:gate :state]))]
      (is (= open-gate? (= :needs-you attention)) (str "Open gate invariant violated on " mid))
      (when open-gate?
        (is (>= rank 1000000))
        (swap! reached conj :open-gate-needs-you))
      (when (= :cancelled (:phase m))
        (swap! reached conj :cancelled-mission))
      (is (= (count (:runs m)) (count (distinct (map :id (:runs m))))))
      (when (> (count (:runs m)) 1) (swap! reached conj :multi-run-single-mission))
      (when (seq (:queue m)) (swap! reached conj :queued-followup)))))

(deftest deterministic-simulation-test
  (testing "Seeded DST exercises full multi-agent lifecycle + SQLite replay equivalence"
    (let [rng (Random. 20261228)
          db (store/open nil)
          reached (atom #{})
          now (atom 1700000000000)
          next-ts #(swap! now + (+ 10 (.nextInt rng 500)))
          state (atom model/empty-state)
          apply-sig! (fn [s]
                       (try
                         (let [res (model/cmd @state s)
                               {:keys [seq]} (store/commit! db {:events (:events res)
                                                                :directives (:directives res)
                                                                :now-ms (:at s)})]
                           (reset! state (assoc (:state res) :seq seq))
                           (check-global-invariants! @state reached)
                           res)
                         (catch clojure.lang.ExceptionInfo e
                           (swap! reached conj (:error (ex-data e)))
                           nil)))]
      (try
        (dotimes [_ 250]
          (let [st @state
                mids (vec (keys (:missions st)))
                pick-mid #(when (seq mids) (nth mids (.nextInt rng (count mids))))
                op (.nextInt rng 12)]
            (case op
              0 (let [before (count (:missions st))
                      txt (nth ["status" "what's stuck?" "mode observe" "mode auto" "mode off" "restart all stuck"]
                               (.nextInt rng 6))]
                  (apply-sig! (sig/make-signal {:type :desk/message :at (next-ts) :data {:text txt}}))
                  (is (= before (count (:missions @state))))
                  (swap! reached conj :ops-no-spawn))

              1 (when (apply-sig! (sig/make-signal {:type :desk/message :at (next-ts)
                                                    :data {:text "design then build fast renderer"}}))
                  (swap! reached conj :spawn-orchestrate))

              2 (let [p (nth ["@replay" "@claude" "@agy" "@pi"] (.nextInt rng 4))]
                  (apply-sig! (sig/make-signal {:type :desk/message :at (next-ts)
                                                :data {:text (str p " fix edge case in parser")}}))
                  (swap! reached conj :spawn-direct))

              3 (when-let [mid (pick-mid)]
                  (let [before (count (:missions st))]
                    (apply-sig! (sig/make-signal {:type :desk/message :at (next-ts)
                                                  :data {:text (str mid " also handle empty input")}}))
                    (is (= before (count (:missions @state))))
                    (swap! reached conj :steer-no-dup)))

              4 (let [active-mids (vec (for [[id m] (:missions st) :when (model/active-run m)] id))]
                  (when (seq active-mids)
                    (let [mid (nth active-mids (.nextInt rng (count active-mids)))
                          m (get-in st [:missions mid])
                          ar (model/active-run m)
                          kind (.nextInt rng 3)
                          data (cond-> {:run-id (:id ar) :provider (:provider ar) :output "output text" :summary "done"}
                                 (and (not= 2 kind) (= :designing (:phase m))) (assoc :proposed-plan "Plan v1")
                                 (and (= 1 kind) (not= :designing (:phase m))) (assoc :question {:title "Pick path" :options ["A" "B"]}))]
                      (apply-sig! (sig/make-signal {:type :run/settled :subject mid :at (next-ts) :data data}))
                      (swap! reached conj :run-settled))))

              5 (when-let [mid (pick-mid)]
                  (when-let [ar (model/active-run (get-in st [:missions mid]))]
                    (apply-sig! (sig/make-signal {:type :run/failed :subject mid :at (next-ts)
                                                  :data {:run-id (:id ar) :provider (:provider ar) :error "wifi drop"}}))
                    (swap! reached conj :run-failed)))

              6 (let [open-mids (vec (for [[id m] (:missions st) :when (= :open (get-in m [:gate :state]))] id))]
                  (when (seq open-mids)
                    (let [mid (nth open-mids (.nextInt rng (count open-mids)))
                          was-awaiting? (= :awaiting-approval (get-in st [:missions mid :phase]))
                          before-runs (count (get-in st [:missions mid :runs]))]
                      (apply-sig! (sig/make-signal {:type :desk/message :at (next-ts) :data {:text (str "approve " mid)}}))
                      (when was-awaiting?
                        (is (> (count (get-in @state [:missions mid :runs])) before-runs))
                        (swap! reached conj :plan-approved-same-mission)))))

              7 (let [app-mids (vec (for [[id m] (:missions st)
                                          :let [g (:gate m)]
                                          :when (and g (= :open (:state g)) (= :approval (:kind g)))] id))]
                  (when (seq app-mids)
                    (let [mid (nth app-mids (.nextInt rng (count app-mids)))
                          g (get-in st [:missions mid :gate])
                          res (apply-sig! (sig/make-signal {:type :gate/resolve :subject mid :at (next-ts)
                                                            :data {:action :reply :text "sure" :expected-version (:version g)}}))]
                      (is (nil? res)))))

              8 (when-let [mid (pick-mid)]
                  (when (= :running (get-in st [:missions mid :phase]))
                    (apply-sig! (sig/make-signal {:type :mission/escalate :subject mid :at (next-ts)
                                                  :data {:reason "API contract mismatch"}}))
                    (swap! reached conj :escalated)))

              9 (when-let [mid (pick-mid)]
                  (apply-sig! (sig/make-signal {:type :mission/cancel :subject mid :at (next-ts)})))

              10 (let [mode (get-in st [:policy :accept-mode])
                       before (count (:missions st))]
                   (apply-sig! (sig/make-signal {:type :sensor/anomaly :source :obs :actor :system :explicit? false
                                                 :at (next-ts) :data {:title "disk 95%" :severity :high :details "df"}}))
                   (when (= :off mode)
                     (is (= before (count (:missions @state))))
                     (swap! reached conj :off-blocked-inferred))
                   (when (= :observe mode)
                     (swap! reached conj :observe-triaged-inferred)))

              11 (when-let [mid (pick-mid)]
                   (apply-sig! (sig/make-signal {:type (if (zero? (.nextInt rng 2)) :mission/archive :mission/reopen)
                                                 :subject mid :at (next-ts)}))))))

        (doseq [k [:ops-no-spawn :spawn-orchestrate :spawn-direct :steer-no-dup
                   :run-settled :run-failed :open-gate-needs-you :multi-run-single-mission
                   :queued-followup :plan-approved-same-mission :approval-required :cancelled-mission]]
          (is (contains? @reached k) (str "DST failed to reach state: " k)))

        (let [replayed (reduce model/fold model/empty-state (store/all-events db))]
          (is (= (dissoc @state :next-directive) (dissoc replayed :next-directive))))
        (finally
          (store/close! db))))))

(deftest anchored-parser-and-silent-ops-regression
  (testing "Pasted conversation containing 'mode observe' does not hijack as set-mode or spawn a mission"
    (let [pasted (str "what does all this sync stuff mean?\n"
                      "14:32 you sync fleet\n"
                      "20:26 you mode observe\n")
          parsed (model/parse-desk-text model/empty-state pasted)]
      (is (false? (:is-ops parsed)))
      (is (nil? (:mode parsed)))
      (is (true? (:is-chat parsed)))
      (is (false? (:explicit-spawn parsed))))
    (let [res (model/cmd model/empty-state
                         (sig/make-signal {:type :desk/message :source :tern :actor :owner
                                           :data {:text "what does sync fleet mean?\n20:26 you mode observe"}}))]
      (is (= :auto (get-in res [:state :policy :accept-mode])))
      (is (empty? (:missions (:state res))))
      (is (= [:desk/chat] (mapv :kind (:directives res))))))

  (testing "Auto-routing selects the best healthy provider & model for the job and falls back cleanly"
    (let [r-doc (model/auto-route-task model/empty-state {:title "create an /explain doc about utkik"})
          r-fix (model/auto-route-task model/empty-state {:title "fix issues shown in make doctor"})
          s-no-varv (assoc-in model/empty-state [:providers :varv :healthy] false)
          r-fix-fb (model/auto-route-task s-no-varv {:title "fix issues shown in make doctor"})
          s-no-agy (assoc-in model/empty-state [:providers :agy :healthy] false)
          r-doc-fb (model/auto-route-task s-no-agy {:title "create an /explain doc about utkik"})]
      (is (= :agy (:provider r-doc)))
      (is (= "gemini-4-neon-medium" (:model r-doc)))
      (is (= :varv (:provider r-fix)))
      (is (= "opus" (:model r-fix)))
      (is (= :claude (:provider r-fix-fb)))
      (is (= "opus" (:model r-fix-fb)))
      (is (= :claude (:provider r-doc-fb)))))

  (testing "Operational signals (sync, mode) update state without polluting Conversation"
    (let [s1 (:state (model/cmd model/empty-state
                                (sig/make-signal {:type :policy/set-mode :source :tern :actor :owner
                                                  :data {:mode :observe}})))
          s2 (:state (model/cmd s1 (sig/make-signal {:type :sensor/request-sync :source :tern :actor :owner :data {}})))
          s3 (:state (model/cmd s2 (sig/make-signal {:type :sensor/fleet-sync :source :desk :actor :owner
                                                     :data {:agy [] :varv []}})))]
      (is (= :observe (get-in s3 [:policy :accept-mode])))
      (is (empty? (:desk s3))))))

(deftest real-boundary-server-and-hook-test
  (testing "HTTP server round-trips desk/cmd/token and agy-hook always returns {}"
    (fs/with-temp-dir [tmp {:prefix "utkik-boundary"}]
      (let [dir (str tmp)
            srv (server/start! {:data-dir dir :port 0 :initial-provider :replay})]
        (try
          (let [st (client/get-json "/api/state" {:dir dir})]
            (is (= 0 (:seq st))))
          (let [r (client/post-json "/api/cmd" {:command "ingest!" :args {:text "status" :source "voice" :kind "explicit"}} {:dir dir})]
            (is (= "admit-explicit" (get-in r [:ok :verdict])))
            (is (str/includes? (get-in r [:ok :reply]) "Fleet:")))
          (let [h (p/shell {:continue true :in "{\"conversationId\":\"c1\",\"cwd\":\"/tmp\"}"
                            :out :string :err :string :extra-env {"UTKIK_DATA_DIR" dir}}
                           "bin/utkik-agy-hook" "start")]
            (is (zero? (:exit h)))
            (is (= "{}" (str/trim (:out h)))))
          (finally
            ((:stop! srv))))))))
