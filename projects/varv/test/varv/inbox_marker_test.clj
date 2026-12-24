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
        ;; A machine up for an hour, so the backdated .cmd below is after boot
        ;; whatever this laptop's uptime is.
        boot (assoc (process/boot) :at-ms (- (System/currentTimeMillis) 3600000))
        state #(mapv :state (process/jobs root boot))]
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

(defn- commit!
  "STATE after PRINCIPAL's command CMD with a deterministic command id.
  Unexpected refusals throw instead of being silently swallowed."
  [state principal cmd]
  (let [n (inc (:marker/seq (meta state) 0))
        {:keys [events]} (model/decide state principal (assoc cmd :id (str "m-" n)))
        after (reduce model/fold state events)]
    (with-meta after (assoc (meta state) :marker/seq n))))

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
    (-> (commit! state :controller {:command :health! :args {:worker (:id w) :at 0
                                                             :health (model/health state w {:agent {:pid 1 :start "1"} :repl? true :jobs jobs} 0 60000)}})
        (vary-meta update :streak #(if (some (comp #{:unknown :lost} :state) jobs) (inc (or % 0)) 0)))
    state))

(defn- step
  "STATE after the world does ACTION to thread T1. Maintains an independent
  twin (:exec and :streak in metadata) without consulting model/execution."
  [state action]
  (let [w (current state)
        finish (fn [st-after]
                 (-> (commit! state :controller {:command :finish-worker! :args {:worker (:id w) :state-after st-after}})
                     (vary-meta assoc :exec st-after)))]
    (case action
      :start (if w
               state
               (let [tok (str "tok-" (inc (:marker/seq (meta state) 0)))
                     s (commit! state :owner {:command :start-worker! :token-hash tok :policy {:workers 2}
                                              :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}})
                     w (current s)]
                 (-> s
                     (commit! :controller {:command :worker-running!
                                           :args {:worker (:id w) :conversation (str "c-" (:id w)) :wf-run "run"
                                                  :workspace "/w" :buffer "b" :started-at 0}})
                     (vary-meta assoc :streak 0 :exec :working))))
      :done (if w (finish :done) state)
      :fail (if w (finish :failed) state)
      :cancel (if w
                (-> state
                    (commit! :owner {:command :cancel! :args {:thread "T1" :reason "stop"}})
                    (commit! :controller {:command :cancel-delivered! :args {:worker (:id w)}})
                    (vary-meta assoc :exec :cancelled))
                state)
      ;; one pass reads a job nobody can identify, as one read mid-launch did
      :flake (observe state [{:id "j" :state :unknown}])
      :mid-launch (observe state [{:id "j" :state :starting}])
      :heal (observe state [{:id "j" :state :running}]))))

(defn- expected
  "Independent twin oracle for T1's marker, from the test's own tracked :exec and :streak."
  [state]
  (let [{:keys [exec streak] :or {exec :none streak 0}} (meta state)
        sick (>= streak 2)]
    (case exec
      :working (if sick :stuck :working)
      :failed :stuck
      :done :done
      (:cancelled :none) :quiet)))

(def ^:private gen-actions
  (gen/vector (gen/frequency [[4 (gen/return :start)] [2 (gen/return :done)] [2 (gen/return :fail)] [2 (gen/return :cancel)]
                              [4 (gen/return :flake)] [2 (gen/return :mid-launch)] [3 (gen/return :heal)]])
              1 25))

(defn- run-actions
  "The first [action expected shown] where T1's marker is wrong, or nil."
  [actions]
  (loop [[a & more] actions
         state (with-meta (commit! model/empty-state :owner {:command :thread! :args {:title "t"}})
                 {:marker/seq 1 :exec :none :streak 0})]
    (when a
      (let [was-stuck? (= :stuck (expected state))
            s (step state a)
            shown (:status (row s "T1"))
            want (expected s)
            {:keys [exec streak]} (meta s)]
        (props/reached! :single-flake-stays-working (and (= :flake a) (= :working exec) (= 1 streak) (= :working shown)))
        (props/reached! :double-flake-stuck (and (= :flake a) (= :working exec) (>= streak 2) (= :stuck shown)))
        (props/reached! :healed-after-stuck (and (= :heal a) was-stuck? (= :working shown)))
        (props/reached! :mid-launch-stays-working (and (= :mid-launch a) (= :working exec) (= :working shown)))
        (props/reached! :restarted-after-stuck (and (= :start a) was-stuck? (= :working shown)))
        (props/reached! :done-status (= :done shown))
        (props/reached! :failed-status (and (= :failed exec) (= :stuck shown)))
        (props/reached! :cancelled-status (and (= :cancelled exec) (= :quiet shown)))
        (if (= want shown)
          (recur more s)
          [a want shown (model/execution s "T1")])))))

(deftest ^:prop property-the-marker-follows-the-threads-execution
  (props/check "inbox-marker" 200
               (prop/for-all [actions gen-actions] (nil? (run-actions actions)))
               :explain run-actions
               :reach #{:single-flake-stays-working :double-flake-stuck :healed-after-stuck
                        :mid-launch-stays-working :restarted-after-stuck :done-status
                        :failed-status :cancelled-status}))

(deftest restarting-a-finished-thread-shows-it-working
  (doseq [end [:done :fail :cancel]]
    (let [s (reduce step (with-meta (commit! model/empty-state :owner {:command :thread! :args {:title "t"}})
                           {:marker/seq 1 :exec :none :streak 0})
                    [:start :flake :flake end])
          before (:status (row s "T1"))
          s (step s :start)]
      (is (= [:working :working] [(model/execution s "T1") (:status (row s "T1"))]) (str "restarted after " end " from " before)))))
