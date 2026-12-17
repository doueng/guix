(ns varv.workers-mbt-test
  "Model-based test of the Worker lifecycle against super.qnt's workers
  module (desktop/build/varv/verify/quint). A driver commits each Quint action
  as the command varv.super.model decides and folds, and ABSTRACT reads the
  real state back as Quint's record: each Worker's state, each thread's
  Worker and archived flag, whose session ended, and the cancel row each
  Worker owes (its outbox row with :delivery :cancel). replay-trace follows
  a `quint run --mbt` trace and compares the two after every step;
  cancelDelivered is taken only when model/cancel-plan, as the controller
  runs it, asks for it."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [quint.core :as quint]
            [varv.props :as props]
            [varv.super.model :as model]))

(def workers-module
  "super.qnt's workers instance."
  {:nw 3 :threads ["T1" "T2" "T3"] :cap 2})

(defn- commit
  "STATE after PRINCIPAL's command CMD, its events numbered and timed as
  varv.super.store does, or [:refused error]."
  [state principal cmd]
  (try (let [seq0 (:pbt/seq state 0)
             events (map-indexed (fn [i e] (assoc e :seq (+ seq0 i 1) :at (+ seq0 i 1) :v (model/version-of (:kind e))))
                                 (:events (model/decide state principal cmd)))]
         (assoc (reduce model/fold state events) :pbt/seq (+ seq0 (count events))))
       (catch clojure.lang.ExceptionInfo e [:refused (:error (ex-data e)) (ex-message e)])))

(defn world
  "The controller with the module's threads and no Worker."
  [{:keys [threads cap]}]
  {:cap cap :i 0
   :state (reduce (fn [s _] (commit s :owner {:id (str "t" (count (:threads s))) :command :thread! :args {:title "t"}}))
                  model/empty-state threads)})

(defn- wid [w] (str "W" w))

(defn- cancel-row [state w]
  (let [conv (get-in state [:workers (wid w) :conversation])]
    (when conv (first (filter #(and (= :cancel (:delivery %)) (= conv (:conversation %))) (vals (:outbox state)))))))

(defn- ended? [w] (and (some? (:health w)) (empty? (get-in w [:health :process]))))

(defn- command
  "The [principal command] Quint action [NAME ARG] is, in WORLD."
  [{:keys [state cap i]} [name x y]]
  (let [id (str "c" i)
        policy {:workers cap}
        thread-of #(get-in state [:workers (wid %) :thread])]
    (case name
      :startWorker [:owner {:id id :command :start-worker! :token-hash (str "h" i) :policy policy :requires []
                            :args {:thread y :workflow :change :brief "b" :repo "/r"}}]
      :promoteWorker [:controller {:id id :command :promote-worker! :token-hash (str "h" i) :policy policy}]
      :workerPrepared [:controller {:id id :command :worker-prepared!
                                    :args {:worker (wid x) :conversation (str "conv-" x) :wf-run "run" :workspace "/w"}}]
      :workerRunning [:controller {:id id :command :worker-running!
                                   :args {:worker (wid x) :conversation (str "conv-" x) :wf-run "run" :workspace "/w"
                                          :buffer "b" :started-at 0}}]
      :cancel [:owner {:id id :command :cancel! :args {:thread (thread-of x) :reason "stop"}}]
      :cancelDelivered [:controller {:id id :command :cancel-delivered! :args {:worker (wid x)}}]
      :finishWorker [:controller {:id id :command :finish-worker! :args {:worker (wid x) :state-after y :reason "r"}}]
      :workerSelfFinish [[:worker (wid x)] {:id id :command :finish-worker! :args {:worker (wid x) :state-after y :reason "r" :followups []}}]
      :archive [:owner {:id id :command :archive! :args {:thread x}}]
      :sessionEnds [:controller {:id id :command :health!
                                 :args {:worker (wid x) :at i :health {:classification :session-ended :process {} :busy false :jobs []}}}]
      :resumeWorker [:owner {:id id :command :resume! :token-hash (str "h" i) :policy policy :args {:thread (thread-of x)}}])))

(defn- take-cancel
  "STATE after Worker W's session takes its cancel: the outbox plan sends
  the row, the session deletes the file, the plan marks it done."
  [state w]
  (let [{:keys [id] :as row} (cancel-row state w)
        sent (if (= :pending (:state row))
               (commit state :controller {:id (str "sent-" id) :command :outbox-sent! :args {:outbox id :message (model/message-id id)}})
               state)]
    (if (vector? sent) sent (commit sent :controller {:id (str "acked-" id) :command :outbox-acked! :args {:outbox id}}))))

(defn plan-delivers?
  "Whether model/cancel-plan, as the controller runs it on Worker W with no
  jobs, asks for :cancel-delivered!."
  [state w]
  (let [wk (get-in state [:workers (wid w)])]
    (boolean (some #(= :cancel-delivered! (get-in % [1 :command]))
                   (model/cancel-plan state wk {:agent (when-not (ended? wk) {:live true}) :jobs []})))))

(defn step
  "WORLD after Quint action A, or [:refused ...] when the real code refuses
  it."
  [world [name x :as a]]
  (let [after (cond (= :takeCancel name) (take-cancel (:state world) x)
                    (and (= :cancelDelivered name) (not (plan-delivers? (:state world) x))) [:refused :not-planned]
                    :else (let [[p cmd] (command world a)] (commit (:state world) p cmd)))]
    (if (vector? after)
      after
      (-> world (assoc :state after) (update :i inc)))))

(def ^:private states
  {:queued :Queued :starting :Starting :working :Working :cancelling :Cancelling :done :Done :failed :Failed :cancelled :Cancelled})

(defn abstract
  "The real STATE as super.qnt's s, for module M: wstate, wthread, tworker,
  resolved, ended, csig and held (the launch's record)."
  [{:keys [nw threads]} state]
  (let [ws (range 1 (inc nw))
        w-of #(get-in state [:workers (wid %)])]
    {:wstate (into {} (for [w ws] [w (if-let [x (w-of w)] (states (:state x)) :Absent)]))
     :wthread (into {} (for [w ws] [w (or (:thread (w-of w)) "none")]))
     :tworker (into {} (for [t threads :let [x (get-in state [:threads t :worker])]]
                         [t (if (and x (#{:queued :starting :working :cancelling} (get-in state [:workers x :state]))) (parse-long (subs x 1)) 0)]))
     :resolved (into {} (for [t threads] [t (some? (get-in state [:threads t :resolved-at]))]))
     :ended (into {} (for [w ws] [w (boolean (some-> (w-of w) ended?))]))
     :held (into {} (for [w ws] [w (some? (:workspace (w-of w)))]))
     :csig (into {} (for [w ws] [w (case (:state (cancel-row state w)) nil :NoSig (:pending :sent) :Owed :Taken)]))}))

(defn unowed-cleanup
  "The finished Workers in STATE that hold a workspace or wf run their end
  does not owe to clean up."
  [state]
  (vec (for [w (vals (:workers state))
             :when (#{:done :failed :cancelled} (:state w))
             :when (or (and (:workspace w) (not (some #{:retire} (:owes w))))
                       (and (:wf-run w) (not (some #{:close-wf} (:owes w)))))]
         (:id w))))

(defn- action-of
  "The driver action for trace state ST: Quint's action, its picks, and for
  finishWorker the outcome, which shows in the next state."
  [st]
  (let [{:keys [w t]} (:picks st)
        name (keyword (:action st))]
    (case name
      :startWorker [name w t]
      :archive [name t]
      :finishWorker [name w ({:Done :done :Failed :failed} (get-in st [:s :wstate w]))]
      :promoteWorker [name]
      [name w])))

(defn replay-trace
  "Follow STATES, a quint run --mbt trace of the workers module, on the real
  model. Returns nil when every state agrees, else where they first differ.
  Every finished Worker that holds a launch's record must owe its cleanup."
  [states]
  (let [m workers-module
        want #(select-keys (:s %) [:wstate :wthread :tworker :resolved :ended :csig :held])]
    (loop [w (world m) [st & more] (rest states) i 1]
      (cond (nil? st) nil
            :else (let [a (action-of st)
                        w2 (step w a)]
                    (cond (and (vector? w2) (= :refused (first w2)))
                          {:step i :action a :problem :refused :why (vec (rest w2)) :quint (want st) :real (abstract m (:state w))}
                          (not= (want st) (abstract m (:state w2)))
                          {:step i :action a :problem :states-differ :quint (want st) :real (abstract m (:state w2))}
                          (seq (unowed-cleanup (:state w2)))
                          {:step i :action a :problem :cleanup-not-owed :workers (unowed-cleanup (:state w2))}
                          :else (recur w2 more (inc i))))))))


(def super-spec (str (fs/path (fs/parent (fs/parent (fs/parent *file*))) "verify" "quint" "super.qnt")))

(defn- itf-states [text]
  (vec (for [st (get (json/parse-string text) "states")]
         (into {:action (get st "mbt::actionTaken")
                :picks (into {} (for [[k v] (get st "mbt::nondetPicks") :when (= "Some" (get v "tag"))] [(keyword k) (quint/itf-value (get v "value"))]))}
               (for [[k v] (dissoc st "#meta" "mbt::actionTaken" "mbt::nondetPicks")]
                 [(keyword (last (str/split k #"::"))) (quint/itf-value v)])))))

(defn quint-traces [n seed max-steps]
  (let [dir (fs/create-temp-dir {:prefix "workers-mbt"})]
    (try (let [{:keys [exit out err]} (p/sh {:dir (str dir)} "quint" "run" "--main" "workers" "--mbt" "--max-samples" (str n)
                                           "--n-traces" (str n) "--max-steps" (str max-steps) "--seed" (str seed)
                                           "--out-itf" "t{seq}.itf.json" super-spec)]
           (when-not (zero? exit) (throw (ex-info (str "quint run failed: " out err) {})))
           (vec (for [f (sort-by #(parse-long (re-find #"\d+" (fs/file-name %))) (fs/glob dir "t*.itf.json"))]
                  (itf-states (slurp (str f))))))
         (finally (fs/delete-tree dir)))))

(deftest quint-workers-traces-agree-with-the-model
  (if-not (fs/which "quint")
    (println "workers-mbt: quint is not on PATH; trace replay skipped")
    (let [n (if (= "full" (System/getenv "VARV_PROPS")) 200 25)
          seed (or (some-> (System/getenv "VARV_PROP_SEED") parse-long) 7)
          traces (quint-traces n seed 25)
          divergences (keep replay-trace traces)]
      (is (= n (count traces)))
      (is (< 50 (reduce + (map count traces))) "the traces take steps")
      (is (empty? divergences) (pr-str (first divergences))))))

(def ^:private worker-action-names
  [:startWorker :promoteWorker :workerPrepared :workerRunning :cancel :takeCancel :cancelDelivered
   :finishWorker :workerSelfFinish :archive :sessionEnds :resumeWorker])

(defn- gen-worker-action [m name]
  (let [w (gen/elements (range 1 (inc (:nw m))))
        t (gen/elements (:threads m))
        outcome (gen/elements [:done :failed])]
    (case name
      :startWorker (gen/tuple (gen/return :startWorker) w t)
      :promoteWorker (gen/return [:promoteWorker])
      :archive (gen/tuple (gen/return :archive) t)
      (:finishWorker :workerSelfFinish) (gen/tuple (gen/return name) w outcome)
      (gen/tuple (gen/return name) w))))

(def ^:private worker-fragments
  "Short multi-step fragments for the risky Worker lifecycle corners,
  interleaved with random swarm chunks so surrounding states vary freely."
  [[[:startWorker 1 "T1"] [:cancel 1] [:cancelDelivered 1] [:workerPrepared 1]]
   [[:startWorker 1 "T1"] [:startWorker 2 "T2"] [:startWorker 3 "T3"] [:archive "T1"] [:promoteWorker]]
   [[:startWorker 1 "T1"] [:workerRunning 1] [:sessionEnds 1] [:resumeWorker 1]]])

(defn- gen-worker-chunk [action-gen]
  (gen/frequency [[4 (gen/vector action-gen 2 12)]
                  [1 (gen/elements worker-fragments)]]))

(def ^:private gen-worker-actions
  (gen/bind
   (gen/frequency
    [[1 (gen/return (zipmap worker-action-names (repeat 1)))]
     [2 (gen/let [active (gen/not-empty (gen/set (gen/elements worker-action-names)))
                  weights (gen/vector (gen/choose 1 10) (count active))]
          (zipmap (vec active) weights))]])
   (fn [wmap]
     (let [action-gen (gen/frequency (mapv (fn [[a wt]] [wt (gen-worker-action workers-module a)]) (sort wmap)))]
       (gen/fmap #(vec (take 50 (apply concat %))) (gen/vector (gen-worker-chunk action-gen) 1 6))))))

(defn- worker-invariants [m state launched]
  (let [ws (vals (:workers state))
        cap (:cap m)]
    (cond-> []
      (> (count (filter #(and (launched (:id %)) (model/holds-slot? state %)) ws)) cap)
      (conj [:cap-exceeded cap])
      (some #(> (count (filter (fn [w] (or (= :queued (:state w)) (model/active-states (:state w)))) %)) 1)
            (vals (group-by :thread ws)))
      (conj [:two-workers-on-a-thread])
      (some #(and (= :queued (:state %)) (get-in state [:threads (:thread %) :resolved-at])) ws)
      (conj [:queued-on-archived])
      (seq (unowed-cleanup state))
      (conj [:unowed-cleanup (unowed-cleanup state)]))))

(defn- check-worker-actions [actions]
  (let [m workers-module]
    (loop [w (world m) [a & more] actions launched #{} k 0]
      (if-not a
        nil
        (let [[nm x] a
              st0 (:state w)
              wk0 (when (integer? x) (get-in st0 [:workers (wid x)]))
              ;; Guard :workerPrepared to only run on unprepared Workers (matching launch-steps!)
              skip? (and (= :workerPrepared nm) (some? (:workspace wk0)))
              w2 (if skip? w (step w a))]
          (if (vector? w2)
            (recur w more launched (inc k))
            (let [st1 (:state w2)
                  wk1 (when (integer? x) (get-in st1 [:workers (wid x)]))
                  launched' (into launched (keep #(when (#{:starting :working} (:state %)) (:id %))) (vals (:workers st1)))
                  inv (worker-invariants m st1 launched')]
              (props/reached! :cancel-before-prepared (and (= :workerPrepared nm) (= :cancelled (:state wk0)) (:workspace wk1)))
              (props/reached! :cap-queued (some #(= :queued (:state %)) (vals (:workers st1))))
              (props/reached! :archive-freed-slot (and (= :promoteWorker nm)
                                                       (some #(and (= :queued (:state %))
                                                                   (= :starting (get-in st1 [:workers (:id %) :state])))
                                                             (vals (:workers st0)))
                                                       (some :resolved-at (vals (:threads st0)))))
              (props/reached! :session-ended-resumed (and (= :resumeWorker nm) (some-> wk0 model/session-ended?) (not (model/session-ended? wk1))))
              (props/reached! :worker-self-finish (and (= :workerSelfFinish nm) (#{:done :failed} (:state wk1))))
              (if (seq inv)
                {:step k :action a :problems inv}
                (recur w2 more launched' (inc k))))))))))

(deftest property-generated-worker-lifecycles-keep-the-spec
  (props/check "worker lifecycles" 250
               (prop/for-all [actions gen-worker-actions] (nil? (check-worker-actions actions)))
               :explain check-worker-actions
               :reach #{:cancel-before-prepared :cap-queued :archive-freed-slot :session-ended-resumed :worker-self-finish}))

(deftest a-cancel-before-the-launchs-record-still-owes-its-cleanup
  ;; super.qnt's cancelBeforePreparedTest, on the real model (T231): the
  ;; launch made a workspace and wf run, then found its Worker cancelled.
  (let [m workers-module
        w (reduce step (world m) [[:startWorker 1 "T1"] [:cancel 1]])
        _ (is (= :NoSig (get-in (abstract m (:state w)) [:csig 1])) "no session to tell yet")
        w (reduce step w [[:cancelDelivered 1] [:workerPrepared 1]])]
    (is (map? w) "the launch's record is not refused")
    (is (= :Cancelled (get-in (abstract m (:state w)) [:wstate 1])))
    (is (true? (get-in (abstract m (:state w)) [:held 1])))
    (is (= [:stop-jobs :close-wf :retire] (get-in w [:state :workers "W1" :owes])))
    (is (empty? (unowed-cleanup (:state w))))))

(deftest the-cap-queues-and-archive-frees-a-slot
  ;; super.qnt's capQueuesTest, on the real model.
  (let [m workers-module
        w (reduce step (world m) [[:startWorker 1 "T1"] [:startWorker 2 "T2"] [:startWorker 3 "T3"]])
        _ (is (= :Queued (get-in (abstract m (:state w)) [:wstate 3])))
        w (reduce step w [[:archive "T1"] [:promoteWorker]])]
    (is (= :Starting (get-in (abstract m (:state w)) [:wstate 3])))))
