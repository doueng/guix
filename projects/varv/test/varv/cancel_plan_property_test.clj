(ns varv.cancel-plan-property-test
  "model/cancel-plan over generated observations. A cancelling Worker's jobs and
  its session are drawn at random, and reconcile!'s passes are simulated: each
  pass plans, then performs the plan the way super/perform-plan! does, with
  stops that may fail. The rules: a cancel never completes while a job still
  starts or while a live session has not taken the cancel, every plan's
  commands are accepted, and once the session took the cancel and every stop
  works, the Worker ends cancelled. cancelEnds in verify/quint/super.qnt is
  the same rule."
  (:require [varv.props :as props]
            [varv.super.model :as model]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn- commit
  "STATE after PRINCIPAL's command CMD, or throws its refusal."
  [state principal cmd]
  (reduce model/fold state (:events (model/decide state principal (merge {:id "c"} cmd)))))

(defn- cancelling-state
  "A state with thread T1 whose Worker W1 was cancelled. When ROW is :no-conv,
  W1 was cancelled while :starting (no conversation or cancel row); otherwise
  W1 ran in conv-1 with its cancel row in state ROW plus optional distractor
  outbox rows on other conversations or non-cancel deliveries."
  ([row] (cancelling-state row false))
  ([row distractors?]
   (let [base (-> model/empty-state
                  (commit :owner {:command :thread! :args {:title "t"}})
                  (commit :owner {:command :start-worker! :token-hash "h" :policy {:workers 2}
                                  :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}}))
         s (if (= :no-conv row)
             (commit base :owner {:command :cancel! :args {:thread "T1" :reason "stop"}})
             (let [s (-> base
                         (commit :controller {:command :worker-running!
                                              :args {:worker "W1" :conversation "conv-1" :wf-run "run" :workspace "/w" :buffer "b" :started-at 0}})
                         (commit :owner {:command :cancel! :args {:thread "T1" :reason "stop"}}))
                   o (some #(when (= :cancel (:delivery %)) (:id %)) (vals (:outbox s)))]
               (assoc-in s [:outbox o :state] row)))]
     (if distractors?
       (-> s
           (assoc-in [:outbox "o98"] {:id "o98" :conversation "conv-other" :delivery :cancel :state :pending :text "other"})
           (assoc-in [:outbox "o99"] {:id "o99" :conversation "conv-1" :delivery :steer :state :pending :text "steer"}))
       s))))

(def ^:private job-states [:running :exited :unknown :lost :starting :rebooted])

(def ^:private gen-case
  (gen/hash-map
   :row (gen/elements [:pending :sent :done :dropped :no-conv])
   :distractors? gen/boolean
   :agent? gen/boolean
   :jobs (gen/vector (gen/elements job-states) 0 4)
   ;; per pass: does each stop work, does the session take the cancel
   :passes (gen/vector (gen/hash-map :stops (gen/vector gen/boolean 4)
                                     :take? gen/boolean)
                       1 8)))

(defn- expected-plan
  "Independent oracle for model/cancel-plan on W1: stops every :running job in
  order, and appends :cancel-delivered! + :promote iff no job is :starting and
  either there is no live agent or no :pending/:sent cancel row for W1's conv."
  [state w agent jobs]
  (let [stops (mapv #(vector :job/stop %) (filter #(= :running (:state %)) jobs))
        owed? (boolean (and (:conversation w)
                            (some #(and (= :cancel (:delivery %))
                                        (= (:conversation w) (:conversation %))
                                        (#{:pending :sent} (:state %)))
                                  (vals (:outbox state)))))
        launching? (boolean (some #(= :starting (:state %)) jobs))]
    (if (and (or (not agent) (not owed?)) (not launching?))
      (conj stops
            [:command {:id (str "cancelled-" (:id w)) :command :cancel-delivered! :args {:worker (:id w)}}]
            [:promote])
      stops)))

(defn- pass
  "One reconcile! pass on STATE and JOBS for W1 with world choices P. Returns
  [state jobs problems]."
  [state jobs agent {:keys [stops]}]
  (let [w (get-in state [:workers "W1"])
        plan (model/cancel-plan state w {:agent agent :jobs jobs})
        want (expected-plan state w agent jobs)
        problems (cond-> []
                   (not= want plan) (conj [:plan-differs want plan]))]
    (loop [[[kind x :as e] & more] plan state state jobs jobs problems problems i 0]
      (cond
        (nil? e) [state jobs problems]
        (= :command kind)
        (let [[state problems] (try [(commit state :controller x) problems]
                                    (catch clojure.lang.ExceptionInfo ex [state (conj problems [:refused x (ex-data ex)])]))]
          (recur more state jobs problems i))
        (= :job/stop kind)
        (if (nth stops (mod i (count stops)) true)
          (recur more state (mapv #(if (= (:id %) (:id x)) (assoc % :state :exited) %) jobs) problems (inc i))
          (do (props/reached! :stop-failed-retried)
              [state jobs problems]))
        (= :promote kind)
        (recur more state jobs problems i)
        :else
        (recur more state jobs (conj problems [:unexpected-effect e]) i)))))

(defn- run-case
  "Problems of one generated case, or nil."
  [{:keys [row distractors? agent? jobs passes]}]
  (let [jobs (vec (map-indexed (fn [i s] {:id (str "j" i) :state s :base (str "/tmp/j" i)}) jobs))
        ;; the last passes are a calm world: stops work and the session took the cancel
        calm (repeat (+ 2 (count jobs)) {:stops [true] :take? true})
        agent0 (if (= :no-conv row) nil agent?)]
    (props/reached! :dropped-row (= :dropped row))
    (props/reached! :no-conv-starting-cancel (= :no-conv row))
    (props/reached! :rebooted-job (some #(= :rebooted (:state %)) jobs))
    (props/reached! :launching-job-waited (some #(= :starting (:state %)) jobs))
    (props/reached! :live-session-owed-cancel (and agent0 (#{:pending :sent} row)))
    (props/reached! :distractor-rows distractors?)
    (loop [[p & more] (concat passes calm) state (cancelling-state row distractors?) jobs jobs agent agent0]
      (let [w (get-in state [:workers "W1"])]
        (cond
          (not= :cancelling (:state w))
          (do (props/reached! :completed-cancelled (= :cancelled (:state w)))
              (when-not (= :cancelled (:state w)) [[:ended-as (:state w)]]))

          (nil? p) [[:never-cancelled jobs (model/cancel-plan state w {:agent agent :jobs jobs})]]

          :else
          (let [[state jobs problems] (pass state jobs agent p)
                state (if (:take? p)
                        (update state :outbox update-vals #(cond-> % (and (= :cancel (:delivery %)) (= "conv-1" (:conversation %))) (assoc :state :done)))
                        state)]
            (if (seq problems)
              problems
              ;; a starting job writes its identity by the next pass
              (recur more state (mapv #(cond-> % (= :starting (:state %)) (assoc :state :running)) jobs) (and agent (not (:take? p)))))))))))

(deftest property-a-cancel-ends-once-running-jobs-stop
  (props/check "cancel-plan" 400
               (prop/for-all [c gen-case] (nil? (run-case c)))
               :explain run-case
               :reach #{:dropped-row :no-conv-starting-cancel :rebooted-job :launching-job-waited
                        :stop-failed-retried :live-session-owed-cancel :distractor-rows :completed-cancelled}))

(deftest a-cancel-stops-running-jobs-and-completes
  (let [s (cancelling-state :done)
        w (get-in s [:workers "W1"])
        jobs [{:id "j1" :state :unknown} {:id "j2" :state :running :base "/tmp/j2"}]
        plan (model/cancel-plan s w {:agent nil :jobs jobs})]
    (is (= [[:job/stop (second jobs)]
            [:command {:id "cancelled-W1" :command :cancel-delivered! :args {:worker "W1"}}]
            [:promote]]
           plan))))
