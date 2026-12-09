(ns varv.inbox-marker-test
  "The Inbox marker (a thread row's :status) follows the thread's current
  execution (T395): a Worker's short job read while it launches or is cleaned
  up is not a job nobody can identify, and an earlier Worker's leftovers do not
  mark a thread whose new Worker runs as stuck."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]
            [varv.super.model :as model]
            [varv.super.process :as process]))

(defn- row [state id]
  (some #(when (= id (:id %)) %) (mapcat :threads (model/sections state))))

(deftest a-job-read-while-it-launches-is-starting-not-unidentified
  (let [root (str (fs/create-temp-dir {:prefix "varv-marker"}))
        base (str (fs/path root "jobs" "j"))
        state #(mapv :state (process/jobs root))]
    (fs/create-dirs (fs/path root "jobs"))
    (spit (str base ".cmd") "sleep 1")
    (is (= [:starting] (state)) "only .cmd written yet")
    (spit (str base ".pid") "999999")
    (is (= [:starting] (state)) ".pid written, .start not yet")
    (spit (str base ".start") "")
    (is (= [:starting] (state)) ".start opened but not written")
    (fs/set-last-modified-time (str base ".cmd") (fs/millis->file-time (- (System/currentTimeMillis) 600000)))
    (is (= [:unknown] (state)) "one that never got a start time cannot be identified")))

(deftest a-worker-with-a-launching-job-stays-healthy
  (let [w {:id "W1" :thread "T1" :state :working}
        h (model/health {:workers {"W1" w}} w {:agent {:pid 1 :start "1"} :repl? true :jobs [{:id "j" :state :starting}]} 0 60000)]
    (is (= :running (:classification h)))))

(deftest an-earlier-workers-leftovers-do-not-mark-a-working-thread-stuck
  (let [st {:threads {"T1" {:id "T1" :title "x" :milestone-seq 0 :read-seq 0 :worker "W2" :history ["W1"]}}
            :workers {"W1" {:id "W1" :thread "T1" :state :done :owes [:retire] :effects {:retire {:tries 9 :error "boom"}}}
                      "W2" {:id "W2" :thread "T1" :state :working}}}]
    (is (= [:working :working] ((juxt :execution :status) (row st "T1"))))))

;; Sequences of thread events: the marker follows the thread's execution.

(defn- commit
  "STATE after PRINCIPAL's command CMD, or STATE when it is refused."
  [state principal cmd]
  (try (reduce model/fold state (:events (model/decide state principal (merge {:id (str (random-uuid))} cmd))))
       (catch clojure.lang.ExceptionInfo _ state)))

(defn- current
  "T1's Worker while it has one: the newest, when it is queued or active."
  [state]
  (let [w (last (sort-by (comp model/id-order :id) (filter #(= "T1" (:thread %)) (vals (:workers state)))))]
    (when (or (= :queued (:state w)) (model/active-states (:state w))) w)))

(defn- observe
  "STATE after a health pass over T1's current Worker reading JOBS. Its
  metadata's :streak counts the passes in a row that saw a problem."
  [state jobs]
  (if-let [w (current state)]
    (-> (commit state :controller {:command :health! :args {:worker (:id w) :at 0
                                                            :health (model/health state w {:agent {:pid 1 :start "1"} :repl? true :jobs jobs} 0 60000)}})
        (vary-meta update :streak #(if (some (comp #{:unknown :lost} :state) jobs) (inc (or % 0)) 0)))
    state))

(defn- step
  "STATE after the world does ACTION to thread T1."
  [state action]
  (let [w (current state)
        finish #(commit state :controller {:command :finish-worker! :args {:worker (:id w) :state-after %}})]
    (case action
      :start (let [s (commit state :owner {:command :start-worker! :token-hash (str (random-uuid)) :policy {:workers 2}
                                           :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}})
                   w (current s)]
               (cond-> s (= :starting (:state w))
                       (-> (vary-meta assoc :streak 0)
                           (commit :controller {:command :worker-running! :args {:worker (:id w) :conversation (str "c-" (:id w)) :wf-run "run"
                                                                                 :workspace "/w" :buffer "b" :started-at 0}}))))
      :done (if w (finish :done) state)
      :fail (if w (finish :failed) state)
      :cancel (if w
                (-> state (commit :owner {:command :cancel! :args {:thread "T1" :reason "stop"}})
                    (commit :controller {:command :cancel-delivered! :args {:worker (:id w)}}))
                state)
      ;; one pass reads a job nobody can identify, as one read mid-launch did
      :flake (observe state [{:id "j" :state :unknown}])
      :mid-launch (observe state [{:id "j" :state :starting}])
      :heal (observe state [{:id "j" :state :running}])
      :effect-fails (reduce (fn [s [wid kind]] (reduce (fn [s _] (commit s :controller {:command :effect-failed! :args {:worker wid :kind kind :error "x"}}))
                                                       s (range model/effect-tries)))
                            state
                            (for [w (vals (:workers state)) kind (:owes w)] [(:id w) kind])))))

(defn- expected
  "The marker STATE's T1 should show, from its execution and the test's own
  reading of what needs the person."
  [state]
  (let [w (current state)
        sick (>= (:streak (meta state) 0) 2)
        leftover (some (fn [w] (some #(>= (get-in w [:effects % :tries] 0) model/effect-tries) (:owes w))) (vals (:workers state)))]
    (case (model/execution state "T1")
      :working (if sick :stuck :working)
      :failed :stuck
      :done (if leftover :stuck :done)
      (:cancelled :none) (if leftover :stuck :quiet))))

(def ^:private gen-actions
  (gen/vector (gen/frequency [[4 (gen/return :start)] [2 (gen/return :done)] [2 (gen/return :fail)] [2 (gen/return :cancel)]
                              [4 (gen/return :flake)] [2 (gen/return :mid-launch)] [3 (gen/return :heal)]
                              [1 (gen/return :effect-fails)]])
              1 25))

(defn- run-actions
  "The first [action expected shown] where T1's marker is wrong, or nil."
  [actions]
  (loop [[a & more] actions state (commit model/empty-state :owner {:command :thread! :args {:title "t"}})]
    (when a
      (let [s (step state a)
            shown (:status (row s "T1"))]
        (if (= (expected s) shown)
          (recur more s)
          [a (expected s) shown (model/execution s "T1")])))))

(deftest property-the-marker-follows-the-threads-execution
  (props/check "inbox-marker" 200
               (prop/for-all [actions gen-actions] (nil? (run-actions actions)))
               :explain run-actions))

(deftest restarting-a-finished-thread-shows-it-working
  (doseq [end [:done :fail :cancel]]
    (let [s (reduce step (commit model/empty-state :owner {:command :thread! :args {:title "t"}}) [:start :flake :flake end])
          before (:status (row s "T1"))
          s (step s :start)]
      (is (= [:working :working] [(model/execution s "T1") (:status (row s "T1"))]) (str "restarted after " end " from " before)))))
