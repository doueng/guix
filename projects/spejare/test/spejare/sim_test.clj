(ns spejare.sim-test
  "Deterministic simulation tests (DST), property-based reach tests, and thin
  Unix-socket boundary integration tests for Spejare Slice 2."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [spejare.loop :as sloop]
            [spejare.mcp :as mcp]
            [spejare.planner :as planner]
            [spejare.prefs :as prefs]
            [spejare.props :as props]
            [spejare.router :as router]
            [spejare.session :as session]))

(def ^:private out-size [1600 1000])

(defn- hash-of [n] (format "%016x" (long n)))

(defn- make-world
  [{:keys [preempt-at stale-at deny-biogate? resume-after-pause? hush-at approval speed
           lying-done? action-kind]}]
  (atom {:frame 100
         :damage-seq 1
         :t 1000
         :cursor [100 100]
         :seat {:active false :preempted false}
         :windows [{:id "w1" :window 1 :label "Budget 2026" :class "calc" :x 20 :y 20 :w 700 :h 500 :focused true}
                   {:id "w2" :window 2 :label "Submit Claim" :class "form" :x 760 :y 20 :w 700 :h 500 :focused false}]
         :step 0
         :plan-calls 0
         :preempt-at preempt-at
         :stale-at stale-at
         :deny-biogate? deny-biogate?
         :resume-after-pause? resume-after-pause?
         :hush-at hush-at
         :approval approval
         :speed speed
         :lying-done? lying-done?
         :action-kind action-kind
         :preempted-once? false
         :stale-fired? false
         :paused-count 0
         :approvals []
         :landed []
         :annotations []
         :preempt-violations 0
         :cancelled false}))

(defn- world-obs [w]
  (let [h (hash-of (:frame w))]
    {:output out-size
     :cursor (:cursor w)
     :hash h
     :state-hash h
     :damage-seq (:damage-seq w)
     :seat (:seat w)
     :elements (mapv #(assoc % :hash h) (:windows w))}))

(defn- make-drive-port [world]
  {:observe! (fn [] (world-obs @world))
   :locate (fn [target obs]
             (let [hits (filterv #(or (= target (:label %))
                                      (.contains (.toLowerCase (str (:label %)))
                                                 (.toLowerCase (str target))))
                                 (:elements obs))]
               {:tier :local :rects (if (seq hits) [(first hits)] [])}))
   :annotate! (fn [ops]
                (swap! world update :annotations conj ops)
                {:ok true :count (count ops)})
   :clear! (fn [] {:ok true})
   :arm! (fn [tok]
           (if (= tok "tok-live")
             (do (swap! world assoc :seat {:active true :preempted false}) {:active true})
             {:refused "bad token"}))
   :disarm! (fn []
              (swap! world assoc :seat {:active false :preempted false})
              {:active false})
   :approve! (fn [rule payload]
               (let [ok (if (= rule :cua.live_control)
                          true
                          (not (:deny-biogate? @world)))]
                 (swap! world update :approvals conj {:rule rule :payload payload :ok ok})
                 (if ok
                   {:ok true :token (if (= rule :cua.live_control) "tok-live" "tok-act")}
                   {:ok false :reason "denied"})))
   :act! (fn [planned action]
           (let [w @world]
             (cond
               (or (not (get-in w [:seat :active])) (get-in w [:seat :preempted]))
               (do (swap! world update :preempt-violations inc) :dropped)

               (and (:stale-at w) (not (:stale-fired? w)) (= (:step w) (:stale-at w)))
               (do (swap! world #(-> % (assoc :stale-fired? true) (update :frame inc) (update :damage-seq inc)))
                   :stale)

               (not= (:hash planned) (hash-of (:frame w)))
               :stale

               :else
               (do
                 (swap! world (fn [cur]
                                (let [nxt (-> cur
                                              (update :step inc)
                                              (update :frame inc)
                                              (update :damage-seq inc)
                                              (update :landed conj {:action action :seat (:seat cur)}))]
                                  (if (and (:preempt-at cur)
                                           (not (:preempted-once? cur))
                                           (= (:step nxt) (:preempt-at cur)))
                                    (-> nxt
                                        (assoc :preempted-once? true)
                                        (assoc-in [:seat :preempted] true))
                                    nxt))))
                 :ok))))
   :wait-resume! (fn [& _]
                   (swap! world update :paused-count inc)
                   (if (:resume-after-pause? @world)
                     {:op :resume :note "human done"}
                     {:op :abort :reason :user-abort}))
   :cancelled? (fn [] (true? (:cancelled @world)))
   :drain-steering! (fn [] [])
   :now-ms (fn [] (let [w (swap! world update :t + 25)] (:t w)))
   :sleep! (fn [ms] (swap! world update :t + ms))
   :audit! (fn [_ _] nil)
   :plan! (fn [{:keys [messages]}]
            (let [w (swap! world update :plan-calls inc)
                  calls (:plan-calls w)]
              (when (and (:hush-at w) (= calls (:hush-at w)))
                (swap! world assoc :cancelled true))
              (if (:cancelled @world)
                {:ok false :error :cancelled}
                (let [text
                      (cond
                        (and (:lying-done? w) (= calls 1))
                        (json/generate-string
                         {:type "propose" :intent "click budget"
                          :action {:do "click" :target "Budget 2026"}})

                        ;; After mutating, attempt a bogus read-only done claim first!
                        (and (:lying-done? w) (= calls 2))
                        (json/generate-string
                         {:type "done" :answer "all done" :evidence {:kind "read-only"}})

                        ;; After evidence rejection, provide real hash-change evidence
                        (and (:lying-done? w) (>= calls 3))
                        (json/generate-string
                         {:type "done" :answer "verified done" :evidence {:kind "hash-change"}})

                        (= calls 1)
                        (case (:action-kind w)
                          :submit (json/generate-string
                                   {:type "propose" :intent "submit claim"
                                    :action {:do "click" :target "Submit Claim"}})
                          :scroll (json/generate-string
                                   {:type "propose" :intent "scroll budget"
                                    :action {:do "scroll" :target "Budget 2026" :dx 0 :dy -120}})
                          :drag (json/generate-string
                                 {:type "propose" :intent "drag panel"
                                  :action {:do "drag" :from [100 100] :to [300 200]}})
                          (json/generate-string
                           {:type "propose" :intent "click budget"
                            :action {:do "click" :target "Budget 2026"}}))

                        (= calls 2)
                        (json/generate-string
                         {:type "propose" :intent "click budget again"
                          :action {:do "click" :target "Budget 2026"}})

                        :else
                        (json/generate-string
                         {:type "done"
                          :answer "completed task"
                          :evidence {:kind (if (= :dry-run (:approval w)) "read-only" "hash-change")}}))]
                  {:ok true :text text}))))})

(deftest autonomous-loop-dst-invariants
  (props/check
   "Slice 2 autonomous loop DST"
   180
   #{:done-verified :reconciled-stale :paused-and-resumed :evidence-rejected
     :biogate-approved :biogate-denied :dry-run-zero-act :hush-cancelled :scroll-or-drag}
   (prop/for-all
    [approval (gen/elements [:smart :smart :smart :per-step :dry-run])
     speed (gen/elements [:default :fastest])
     action-kind (gen/elements [:ordinary :submit :scroll :drag])
     preempt-at (gen/elements [nil nil 1])
     stale-at (gen/elements [nil nil 0])
     deny-biogate? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
     resume-after-pause? gen/boolean
     hush-at (gen/elements [nil nil nil 2])
     lying-done? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])]
    (let [world (make-world {:preempt-at preempt-at
                             :stale-at stale-at
                             :deny-biogate? deny-biogate?
                             :resume-after-pause? resume-after-pause?
                             :hush-at hush-at
                             :approval approval
                             :speed speed
                             :lying-done? lying-done?
                             :action-kind action-kind})
          events (atom [])
          port (assoc (make-drive-port world) :on-event! #(swap! events conj %))
          res (sloop/drive! port {:task "sim-task"
                                  :goal "test goal"
                                  :mode :assisted-control
                                  :prefs {:approval approval :speed speed :max-steps 8 :max-reconciles 3}})
          w @world
          evs @events]
      ;; Record reach assertions
      (when (and (= :done (:status res)) (get-in res [:evidence :verified])) (props/reached! :done-verified))
      (when (some #(= :reconcile (:event %)) evs) (props/reached! :reconciled-stale))
      (when (some #(= :resumed (:event %)) evs) (props/reached! :paused-and-resumed))
      (when (some #(= :evidence-rejected (:event %)) evs) (props/reached! :evidence-rejected))
      (when (some #(and (not= :cua.live_control (:rule %)) (:ok %)) (:approvals w)) (props/reached! :biogate-approved))
      (when (some #(and (not= :cua.live_control (:rule %)) (not (:ok %))) (:approvals w)) (props/reached! :biogate-denied))
      (when (and (= :dry-run approval) (zero? (count (:landed w)))) (props/reached! :dry-run-zero-act))
      (when (and (= :aborted (:status res)) (= :cancelled (:reason res))) (props/reached! :hush-cancelled))
      (when (and (#{:scroll :drag} action-kind) (pos? (count (:landed w)))) (props/reached! :scroll-or-drag))

      ;; Hard invariants
      (and
       ;; 1. Zero actions ever landed while seat was disarmed or preempted
       (zero? (:preempt-violations w))
       (every? #(and (get-in % [:seat :active]) (not (get-in % [:seat :preempted]))) (:landed w))
       ;; 2. Dry-run never mutates
       (or (not= :dry-run approval) (zero? (count (:landed w))))
       ;; 3. Per-step mode approves every landed input; the pointer's way there is none
       (or (not= :per-step approval)
           (>= (count (filter #(and (not= :cua.live_control (:rule %)) (:ok %)) (:approvals w)))
               (count (remove #(= [:move] (keys (:action %))) (:landed w)))))
       ;; 4. Done on a mutating run ALWAYS has verified evidence
       (or (not= :done (:status res))
           (zero? (:actions res))
           (true? (get-in res [:evidence :verified])))
       ;; 5. Seat is always left disarmed when drive! exits
       (not (get-in w [:seat :active])))))))

(deftest tutor-guide-mode-is-strictly-read-only-dst
  (props/check
   "Tutor/Guide mode DST"
   80
   #{:guided-advance :rejected-propose :steered :done}
   (prop/for-all
    [inject-propose? gen/boolean
     steer-midway? gen/boolean]
    (let [state (atom {:damage-seq 1
                       :frame 10
                       :t 0
                       :calls 0
                       :mutating-calls 0
                       :steering (if steer-midway? ["focus on the save icon"] [])
                       :marks []})
          events (atom [])
          port {:observe! (fn []
                            (let [s @state h (hash-of (:frame s))]
                              {:output out-size :cursor [50 50] :hash h :state-hash h
                               :damage-seq (:damage-seq s)
                               :elements [{:id "w1" :window 1 :label "Budget 2026" :class "calc"
                                           :x 20 :y 20 :w 400 :h 300 :focused true :hash h}]}))
                :locate (fn [_ obs] {:tier :local :rects [(first (:elements obs))]})
                :annotate! (fn [ops] (swap! state update :marks conj ops) {:ok true})
                :clear! (fn [] {:ok true})
                :arm! (fn [_] (swap! state update :mutating-calls inc) {:refused "forbidden"})
                :act! (fn [_ _] (swap! state update :mutating-calls inc) :dropped)
                :approve! (fn [_ _] (swap! state update :mutating-calls inc) {:ok false})
                :now-ms (fn [] (:t @state))
                :sleep! (fn [ms]
                          ;; Simulate human clicking & advancing screen damage
                          (swap! state #(-> % (update :t + ms) (update :damage-seq inc) (update :frame inc))))
                :has-steering? (fn [] (boolean (seq (:steering @state))))
                :drain-steering! (fn []
                                   (let [q (:steering @state)]
                                     (swap! state assoc :steering [])
                                     q))
                :on-event! #(swap! events conj %)
                :plan! (fn [_]
                         (let [c (:calls (swap! state update :calls inc))]
                           {:ok true
                            :text (cond
                                    (and inject-propose? (= c 1))
                                    (json/generate-string
                                     {:type "propose" :intent "sneaky click"
                                      :action {:do "click" :target "Budget 2026"}})

                                    (or (= c 1) (and inject-propose? (= c 2)))
                                    (json/generate-string
                                     {:type "guide" :intent "Click Budget 2026"
                                      :target "Budget 2026" :shape "ring" :label "click here"})

                                    :else
                                    (json/generate-string
                                     {:type "done" :answer "All guided" :evidence {:kind "read-only"}}))}))}
          res (sloop/guide! port {:goal "show me budget" :prefs {:max-steps 6 :guide-poll-ms 10 :guide-timeout-ms 100}})
          s @state]
      (when (some #(= :guide (:event %)) @events) (props/reached! :guided-advance))
      (when inject-propose? (props/reached! :rejected-propose))
      (when steer-midway? (props/reached! :steered))
      (when (= :done (:status res)) (props/reached! :done))
      (and (zero? (:mutating-calls s))
           (= :done (:status res))
           (pos? (count (:marks s))))))))

(deftest router-privacy-and-planner-parser-props
  (props/check
   "Hybrid router privacy downgrade"
   200
   #{:cloud :local :blocked :unavailable}
   (prop/for-all
    [privacy (gen/elements [:hybrid :local-only])
     private? gen/boolean
     has-cloud? gen/boolean
     has-local? gen/boolean]
    (let [r {:privacy privacy
             :cloud-planner (when (and has-cloud? (= :hybrid privacy)) {:endpoint "https://x" :model "m" :key "k"})
             :local-planner (when has-local? {:endpoint "http://127.0.0.1:8080" :model "g"})}
          pick (router/select-planner r private?)]
      (props/reached! (:route pick))
      ;; Cloud is NEVER chosen when private? is true or privacy is :local-only
      (and (not (and (or private? (= :local-only privacy)) (= :cloud (:route pick))))
           (if (and (or private? (= :local-only privacy)) (not has-local?))
             (= :privacy-blocked (:error pick))
             true)))))

  (props/check
   "Planner JSON parser never crashes and validates strictly"
   200
   #{:propose :guide :ask :done :invalid}
   (prop/for-all
    [sample (gen/one-of
             [(gen/return "{\"type\":\"propose\",\"intent\":\"scroll\",\"action\":{\"do\":\"scroll\",\"dy\":-100}}")
              (gen/return "```json\n{\"type\":\"guide\",\"target\":\"Save\",\"shape\":\"arrow\"}\n```")
              (gen/return "{\"type\":\"ask\",\"question\":\"Which account?\"}")
              (gen/return "{\"type\":\"done\",\"answer\":\"Saved\",\"evidence\":{\"kind\":\"hash-change\"}}")
              (gen/return "{\"type\":\"propose\"}")
              gen/string-ascii])]
    (let [parsed (planner/parse-turn sample)]
      (props/reached! (:type parsed))
      (contains? #{:propose :guide :ask :done :invalid} (:type parsed)))))

  (props/check
   "Prefs preview dwell is 0 in fastest and caged modes"
   100
   #{:zero-caged :zero-fastest :default-dwell}
   (prop/for-all
    [speed (gen/elements [:default :fastest])
     mode (gen/elements [:assisted-control :caged-background :read-only-annotate])]
    (let [p (prefs/sanitize {:speed speed})
          ms (prefs/effective-preview-ms p mode)]
      (cond
        (= mode :caged-background) (props/reached! :zero-caged)
        (= speed :fastest) (props/reached! :zero-fastest)
        :else (props/reached! :default-dwell))
      (and (integer? ms) (>= ms 0)
           (if (or (= mode :caged-background) (= speed :fastest))
             (zero? ms)
             (pos? ms)))))))

(deftest a-running-session-hears-the-person-on-its-socket
  (let [dir (fs/create-temp-dir {:prefix "spejare-sess-"})
        sock (str (fs/path dir "session.sock"))
        started-p (promise)
        check-steer-p (promise)
        steered-seen (promise)
        paused-seen (promise)
        run (future
              (session/run!
               sock {:task "t1" :mode :do :goal "demo"}
               (fn [req hooks]
                 (deliver started-p true)
                 (deref check-steer-p 2000 nil)
                 (deliver steered-seen ((:drain-steering! hooks)))
                 (deliver paused-seen ((:paused? hooks)))
                 (let [res ((:wait-resume! hooks) :pause-requested)]
                   {:status (if (or ((:cancelled? hooks)) (= :abort (:op res))) :aborted :done)
                    :goal (:goal req)}))))]
    (try
      (is (true? (deref started-p 2000 false)))
      (is (true? (session/active-session? sock)))
      (is (= "demo" (:goal (session/request! sock {:op :status}))))
      (is (= :unknown-op (:error (session/request! sock {:op :start :goal "sneak" :mode :caged-background :cage-isolated true})))
          "the socket steers a session; it starts none")
      (is (= :session-running (:refusal (session/run! sock {:goal "second"} (fn [_ _] {:status :done}))))
          "one session at a time")
      (let [st1 (session/request! sock {:op :steer :text "pick second tab" :cursor [40 50]})]
        (is (true? (:ok st1)))
        (is (false? (:interrupt st1))))
      (is (= :paused (:state (session/request! sock {:op :pause}))))
      (deliver check-steer-p true)
      (is (= ["pick second tab [pointing at 40,50]"] (deref steered-seen 2000 nil)))
      (is (true? (deref paused-seen 2000 nil)) "a pause reaches the loop")
      (let [st2 (session/request! sock {:op :steer :text "stop"})]
        (is (true? (:ok st2)))
        (is (true? (:interrupt st2))))
      (is (= :aborted (:status (deref run 2000 nil))))
      (is (false? (session/active-session? sock)) "the socket goes when the session does")
      (is (thrown? clojure.lang.ExceptionInfo (session/request! sock {:op :status})))
      (finally
        (fs/delete-tree dir))))

  ;; Thin contract check for MCP config snippet generation
  (is (string? (mcp/print-config-snippet "claude" "/usr/bin/spejare-mcp")))
  (is (string? (mcp/print-config-snippet "codex" "/usr/bin/spejare-mcp")))
  (is (string? (mcp/print-config-snippet "opencode" "/usr/bin/spejare-mcp")))
  (is (nil? (mcp/print-config-snippet "unknown-client" nil))))
