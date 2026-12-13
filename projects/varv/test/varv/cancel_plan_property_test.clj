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
  "A state with thread T1 whose Worker W1 runs in conversation conv-1 and was
  then cancelled, with its cancel row in STATE-OF-ROW."
  [row]
  (let [s (-> model/empty-state
              (commit :owner {:command :thread! :args {:title "t"}})
              (commit :owner {:command :start-worker! :token-hash "h" :policy {:workers 2}
                              :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}})
              (commit :controller {:command :worker-running!
                                   :args {:worker "W1" :conversation "conv-1" :wf-run "run" :workspace "/w" :buffer "b" :started-at 0}})
              (commit :owner {:command :cancel! :args {:thread "T1" :reason "stop"}}))
        o (some #(when (= :cancel (:delivery %)) (:id %)) (vals (:outbox s)))]
    (assoc-in s [:outbox o :state] row)))

(def ^:private job-states [:running :exited :unknown :lost :starting])

(def ^:private gen-case
  (gen/hash-map
   :row (gen/elements [:pending :sent :done])
   :agent? gen/boolean
   :jobs (gen/vector (gen/elements job-states) 0 4)
   ;; per pass: does each stop work, does the session take the cancel
   :passes (gen/vector (gen/hash-map :stops (gen/vector gen/boolean 4)
                                     :take? gen/boolean)
                       1 8)))

(defn- pass
  "One reconcile! pass on STATE and JOBS for W1 with world choices P. Returns
  [state jobs problems]."
  [state jobs agent {:keys [stops]}]
  (let [w (get-in state [:workers "W1"])
        plan (model/cancel-plan state w {:agent agent :jobs jobs})
        delivered? (some #(= :cancel-delivered! (:command (second %))) plan)
        launching (some #(= :starting (:state %)) jobs)
        problems (cond-> []
                   (and delivered? launching) (conj [:delivered-while-a-job-starts plan])
                   (and delivered? agent (model/cancel-owed? state w)) (conj [:delivered-while-cancel-owed plan])
                   (some #(and (= :job/stop (first %)) (not= :running (:state (second %)))) plan) (conj [:stopped-a-job-not-running plan])
                   (and (empty? plan) (not (or (and agent (model/cancel-owed? state w)) launching)))
                   (conj [:idle-without-a-reason plan]))]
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
          [state jobs problems])
        :else (recur more state jobs problems i)))))

(defn- run-case
  "Problems of one generated case, or nil."
  [{:keys [row agent? jobs passes]}]
  (let [jobs (vec (map-indexed (fn [i s] {:id (str "j" i) :state s :base (str "/tmp/j" i)}) jobs))
        ;; the last passes are a calm world: stops work and the session took the cancel
        calm (repeat (+ 2 (count jobs)) {:stops [true] :take? true})]
    (loop [[p & more] (concat passes calm) state (cancelling-state row) jobs jobs agent agent?]
      (let [w (get-in state [:workers "W1"])]
        (cond
          (not= :cancelling (:state w))
          (when-not (= :cancelled (:state w)) [[:ended-as (:state w)]])

          (nil? p) [[:never-cancelled jobs (model/cancel-plan state w {:agent agent :jobs jobs})]]

          :else
          (let [[state jobs problems] (pass state jobs agent p)
                state (if (:take? p)
                        (update state :outbox update-vals #(cond-> % (= :cancel (:delivery %)) (assoc :state :done)))
                        state)]
            (if (seq problems)
              problems
              ;; a starting job writes its identity by the next pass
              (recur more state (mapv #(cond-> % (= :starting (:state %)) (assoc :state :running)) jobs) (and agent (not (:take? p)))))))))))

(deftest property-a-cancel-ends-once-running-jobs-stop
  (props/check "cancel-plan" 300
               (prop/for-all [c gen-case] (nil? (run-case c)))
               :explain run-case))

(deftest a-cancel-stops-running-jobs-and-completes
  (let [s (cancelling-state :done)
        w (get-in s [:workers "W1"])
        jobs [{:id "j1" :state :unknown} {:id "j2" :state :running :base "/tmp/j2"}]
        plan (model/cancel-plan s w {:agent nil :jobs jobs})]
    (is (= [[:job/stop (second jobs)]
            [:command {:id "cancelled-W1" :command :cancel-delivered! :args {:worker "W1"}}]
            [:promote]]
           plan))))
