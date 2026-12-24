(ns varv.super-store-test
  "The store's own rules: the state is the log folded from its newest snapshot,
  and an event written in an old format is read in today's."
  (:require [varv.sqlite :as sq]
            [varv.super.model :as model]
            [varv.super.store :as store]
            [clojure.test :refer [deftest is]]))

(def ^:private live-kinds
  "Every event kind the live log held when the tables were retired."
  [:ask-opened :asks-answered-in-chat :cancel-requested :draft-saved :health-observed :job-exited :lease-granted
   :machine-observed :milestone :note :outbox-acked :outbox-dropped :outbox-sent :reply-answered :reply-sent
   :restart-attempted :restart-failed :router-queued :router-registered :router-triaged :thread-created :thread-linked
   :thread-read :thread-resolved :token-issued :worker-attached :worker-finished :worker-prepared :worker-promoted
   :worker-restarted :worker-resumed :worker-running :worker-started :worker-steered])

(deftest every-event-kind-of-the-live-log-still-folds
  (let [folds (set (keys (methods @#'model/fold*)))]
    (doseq [kind live-kinds]
      (is (or (folds kind) (model/retired-events kind)) (str kind " has no fold and is not retired")))))

(deftest an-event-in-an-old-format-is-read-in-todays
  (let [db (store/open nil)]
    (try
      (let [state (:state (store/commit! db (store/replay db) :owner {:id "c1" :command :thread! :args {:title "old name"}}))]
        (with-redefs-fn {#'model/versions {:thread-created 3}
                         #'model/upcasts {[:thread-created 1] #(update-in % [:data :title] str " v2")
                                          [:thread-created 2] #(update-in % [:data :title] str " v3")}}
          (fn []
            (is (= "old name v2 v3" (get-in (store/replay db) [:threads "T1" :title])) "each step runs once, in order")
            (is (= [3] (map :v (store/events db))))
            (let [after (:state (store/commit! db state :owner {:id "c2" :command :thread! :args {:title "new name"}}))]
              (is (= "new name" (get-in after [:threads "T2" :title])))
              (is (= "new name" (get-in (store/replay db) [:threads "T2" :title])) "an event written today is not upcast")
              (is (= [1 3] (map :v (sq/query db "select v from events order by seq"))))))))
      (finally (store/close! db)))))

(deftest a-snapshot-from-before-waiting-was-derived-reads-the-same
  (let [db (store/open nil)
        w {:id "W1" :thread "T1" :state :waiting :conversation "super-W1"}
        old (assoc model/empty-state
                   :threads {"T1" {:id "T1" :worker "W1"}}
                   :workers {"W1" w "W2" (assoc w :id "W2" :thread "T2" :state :cancelling)}
                   :asks {"a1" {:id "a1" :thread "T1" :worker "W1" :state :open :stopped true}})]
    (try
      (sq/execute! db ["insert into events (seq, at, kind, thread, data, v) values (1, '2026-11-12T00:00:00Z', 'snapshot', null, ?, 1)"
                       (pr-str {:state old})])
      (let [state (store/replay db)]
        (is (= [:working :cancelling] (map #(get-in state [:workers % :state]) ["W1" "W2"])) "no Worker holds :waiting")
        (is (= :waiting (:state (model/linked state :workers "W1"))) "and a read still shows it, from the ask")
        (is (= :waiting (model/execution state "T1")))
        (is (= (assoc-in old [:workers "W1" :state] :working) state) "nothing else moved")
        (store/snapshot! db state)
        (is (= [[2 2]] (map (juxt :seq :v) (sq/query db "select seq, v from events order by seq"))) "a new snapshot is written in today's version, and the old one goes")
        (is (= state (store/replay db))))
      (finally (store/close! db)))))

(deftest compaction-drops-what-no-view-reads-and-the-snapshot-replays-it
  (let [db (store/open nil)
        row (fn [i st conv] {:id (str "o" i) :thread "T1" :conversation conv :state st :text "t"})
        w {:id "W1" :thread "T1" :state :done :conversation "super-W1"
           :jobs {"j1" {:id "j1" :exit 0}} :health {:classification :running :problem nil :jobs [] :process {:pid 7}}}
        state (assoc model/empty-state
                     :counters {:outbox 6 :workers 2 :threads 1}
                     :threads {"T1" {:id "T1" :worker "W2"}}
                     :workers {"W1" w "W2" (assoc w :id "W2" :state :working :conversation "super-W2" :jobs {} :health {:classification :running})}
                     :replies {"r1" {:id "r1" :state :sent :outbox "o3" :worker "W2"}}
                     :outbox (into {} (map (juxt :id identity))
                                   [(row 1 :done "router") (row 2 :dropped "super-W1") (row 3 :done "router")
                                    (row 4 :done "super-W2") (row 5 :pending "router") (row 6 :done "router")]))]
    (try
      (store/snapshot! db state)
      (let [{after :state} (store/commit! db state :controller {:id "k1" :command :compact! :args {:newest 1}})]
        (is (= ["o3" "o4" "o5" "o6"] (sort (keys (:outbox after))))
            "done and dropped rows go, but not the newest, an open reply's, a running Worker's or a pending one")
        (is (= {:classification :running :problem nil} (get-in after [:workers "W1" :health])))
        (is (not (contains? (get-in after [:workers "W1"]) :jobs)))
        (is (= (get-in state [:workers "W2"]) (get-in after [:workers "W2"])) "a running Worker keeps everything")
        (is (= after (store/replay db)) "the fold is the whole truth")
        (store/snapshot! db after)
        (is (= after (store/replay db)))
        (is (= {:outbox 0 :workers 0} (:result (store/commit! db after :controller {:id "k2" :command :compact! :args {:newest 1}})))
            "a second pass finds nothing"))
      (finally (store/close! db)))))

(deftest sqlite-text-preserves-embedded-nul-and-utf8
  (let [db (sq/open nil)
        samples ["" "plain" "before\u0000after" "\u0000leading" "trailing\u0000"
                 "two clients map\n\u0000\u0000\u0000ok — 日本語 🚀"]]
    (try
      (sq/execute! db "create table t (i integer primary key, s text not null)")
      (sq/create-function! db "echo_text" 1 (fn [s] (str s "\u0000!")))
      (doseq [[i s] (map-indexed vector samples)]
        (sq/execute! db ["insert into t (i, s) values (?, ?)" i s]))
      (is (= samples (mapv :s (sq/query db "select s from t order by i"))))
      (is (= "a\u0000b\u0000!" (:v (first (sq/query db ["select echo_text(?) as v" "a\u0000b"])))))
      (finally (sq/close! db)))))

(deftest store-replays-events-with-embedded-nul-in-job-tail
  ;; Regression for super.db replay crash: a job log containing NUL bytes used to
  ;; truncate the serialized EDN in sqlite3_bind_text(-1), failing edn/read-string
  ;; with "EOF while reading string" on the next restart.
  (let [db (store/open nil)
        tail "ok   two clients map\n\u0000\u0000\u0000ok   after nul"]
    (try
      (let [s0 (store/replay db)
            {s1 :state} (store/commit! db s0 :owner {:id "c1" :command :thread! :args {:title "t"}})
            {s2 :state} (store/commit! db s1 :owner {:id "c2" :command :start-worker!
                                                     :args {:thread "T1" :repo "/tmp/r" :workflow :quick :check "true" :brief "b"}})
            {s3 :state} (store/commit! db s2 :controller {:id "c3" :command :worker-running!
                                                          :args {:worker "W1" :conversation "super-W1"}})
            {s4 :state} (store/commit! db s3 :controller {:id "c4" :command :job-exited!
                                                          :args {:worker "W1" :job "j1" :exit 0 :log "/tmp/j1.log" :tail tail}})]
        (is (= s4 (store/replay db)) "replay round-trips embedded NULs without truncating EDN")
        (store/snapshot! db s4)
        (is (= s4 (store/replay db)) "snapshot + replay preserves embedded NULs"))
      (finally (store/close! db)))))
