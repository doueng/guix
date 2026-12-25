(ns utkik.store-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.conn.local]
            [utkik.model :as m]
            [utkik.props :as props]
            [utkik.sqlite :as sq]
            [utkik.store :as s])
  (:import [java.time ZoneId]))

(def t0 1766140000000)

(defn- run
  [db st now & commands]
  (reduce (fn [st c] (:state (s/commit! db st (str (gensym "c")) (m/iso now) #(m/decide-all % now [c]))))
          st commands))

(defn- refusal
  [st now command]
  (try (m/decide st now command) nil
       (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))

(defn- view [st now tid] (m/full-view st now tid))

(def ask {:command :upsert-thread!
          :args {:source :varv :external-id "T7" :title "Deploy?"
                 :cards [{:kind :choice :text "which branch" :options ["main" "next"] :recommended 2}]}})

(defn- use-conn
  "What OP answers on conn, or :closed when the connection refuses it."
  [conn op]
  (try (case op
         :insert (:rows-changed (sq/execute! conn "insert into t values (1)"))
         :count (:n (first (sq/query conn "select count(*) n from t")))
         :function (do (sq/create-function! conn "f" (fn [& _] 1)) :ok)
         :aggregate (do (sq/create-aggregate! conn "g" {:init 0 :step +}) :ok)
         :interrupt (sq/interrupt! conn)
         :close (sq/close! conn))
       (catch clojure.lang.ExceptionInfo e (if (:closed (ex-data e)) :closed (throw e)))))

(deftest a-closed-connection-refuses-use-and-closes-again-in-peace
  (props/check "sqlite connection lifecycle" 100 #{:used-after-close :closed-twice}
               (prop/for-all [ops (gen/vector (gen/frequency [[6 (gen/elements [:insert :count :function :aggregate :interrupt])] [1 (gen/return :close)]]) 1 25)]
                 (let [conn (sq/open nil)]
                   (sq/execute! conn "create table t (x)")
                   (try
                     (loop [[op & more] ops rows 0 closed? false]
                       (when closed? (props/reached! (if (= :close op) :closed-twice :used-after-close)))
                       (let [rows (if (and (= :insert op) (not closed?)) (inc rows) rows)
                             expected (cond (= :close op) nil
                                            closed? :closed
                                            :else ({:insert 1 :count rows :function :ok :aggregate :ok} op))
                             got (use-conn conn op)]
                         (cond (not= expected got) (throw (ex-info (str op " gave " (pr-str got) ", not " (pr-str expected)) {}))
                               more (recur more rows (or closed? (= :close op)))
                               :else true)))
                     (finally (sq/close! conn)))))))

(deftest replay-is-the-state
  (let [db (s/open nil)
        st (run db m/empty-state t0
                ask
                {:command :pick! :args {:thread "T7" :option :recommended}}
                {:command :note! :args {:thread "varv:T7" :text "careful"}}
                {:command :send! :args {:thread "T7"}}
                {:command :resolve-card! :args {:thread "T7" :card "1"}})]
    (is (= st (s/replay db)) "folding the log gives the live state")
    (is (= :resolved (get-in st [:cards "varv:T7/1" :state])))
    (is (= ["careful" "2. next"] (mapv :text (get-in st [:messages "varv:T7"]))))
    (is (= (:last-seq st) (s/last-seq db)))))

(deftest crash-recovery
  (let [dir (fs/create-temp-dir {:prefix "utkik-store"})
        path (str (fs/path dir "utkik.db"))]
    (try
      (let [db (s/open path)
            st (run db m/empty-state t0 ask {:command :pick! :args {:thread "T7" :option 1}})]
        (testing "a refused command leaves nothing in the log"
          (is (thrown? clojure.lang.ExceptionInfo
                       (s/commit! db st "bad" (m/iso t0) #(m/decide-all % t0 [{:command :approve! :args {:thread "T7" :card "1"}}]))))
          (is (= st (s/replay db))))
        (testing "a second connection, as after a crash with the first never closed, replays every committed event"
          (let [db2 (s/open path)]
            (is (= st (s/replay db2)))
            (s/close! db2)))
        (testing "a command id seen before returns its result and writes nothing"
          (let [r1 (s/commit! db st "once" (m/iso t0) #(m/decide-all % t0 [{:command :note! :args {:thread "T7" :text "hi"}}]))
                r2 (s/commit! db (:state r1) "once" (m/iso t0) #(m/decide-all % t0 [{:command :note! :args {:thread "T7" :text "hi"}}]))]
            (is (:repeat? r2))
            (is (= (:result r1) (:result r2)))
            (is (= (:state r1) (s/replay db)))))
        (s/close! db))
      (finally (fs/delete-tree dir)))))

(deftest stale-version-refused
  (let [db (s/open nil)
        st (run db m/empty-state t0 ask {:command :pick! :args {:thread "T7" :option 1}})
        st2 (run db st t0 {:command :upsert-card! :args {:thread "T7" :short-id "1" :text "which branch, now with hotfix"
                                                         :options ["main" "next" "hotfix"]}})]
    (is (> (get-in st2 [:cards "varv:T7/1" :version]) (get-in st2 [:cards "varv:T7/1" :draft :version])))
    (is (= :stale-version (refusal st2 t0 {:command :send! :args {:thread "T7"}})))
    (testing "re-picking against the new version sends"
      (let [st3 (run db st2 t0 {:command :pick! :args {:thread "T7" :option 3}} {:command :send! :args {:thread "T7"}})]
        (is (= :dispatched (get-in st3 [:cards "varv:T7/1" :state])))
        (is (= :already-dispatched (refusal st3 t0 {:command :send! :args {:thread "T7" :card "1"}})) "no double send")))
    (testing "an explicit old :version on approve is refused"
      (let [db (s/open nil)
            st (run db m/empty-state t0 {:command :upsert-thread! :args {:source :obs :external-id "x" :cards [{:kind :approval :text "go?"}]}})
            v (get-in st [:cards "obs:x/1" :version])
            st (run db st t0 {:command :upsert-card! :args {:thread "obs:x" :short-id "1" :evidence "/new"}})]
        (is (= :stale-version (refusal st t0 {:command :approve! :args {:thread "x" :version v}})))))))

(deftest approval-gate
  (let [db (s/open nil)
        st (run db m/empty-state t0 {:command :upsert-thread! :args {:source :obs :external-id "gc" :cards [{:kind :approval :text "delete 40 GB?"}]}})]
    (is (= :approval-required (refusal st t0 {:command :send! :args {:thread "gc" :card "1"}})))
    (is (= :invalid-action (refusal st t0 {:command :pick! :args {:thread "gc" :card "1" :option 1}})))
    (let [st (run db st t0 {:command :approve! :args {:thread "gc"}})]
      (is (= :dispatched (get-in st [:cards "obs:gc/1" :state]))))
    (testing "an inbound command cannot put a card in :dispatched"
      (is (= :invalid (refusal st t0 {:command :upsert-card! :args {:thread "gc" :short-id "1" :state :dispatched}}))))))

(deftest archive-and-snooze-never-hide-a-decision
  (let [db (s/open nil)
        st (run db m/empty-state t0 ask
                {:command :archive! :args {:thread "T7"}}
                {:command :snooze! :args {:thread "T7" :until "next week"}})]
    (is (= :needs-decision (:bucket (view st t0 "varv:T7"))))
    (is (= :on-you (:status (view st t0 "varv:T7"))))
    (is (= 1 (:badge (m/sections st t0 {}))))
    (let [st (run db st t0 {:command :dismiss! :args {:thread "T7"}})]
      (is (= :archived (:bucket (view st t0 "varv:T7"))) "once decided, the archive hides it")
      (is (empty? (:sections (m/sections st t0 {:source :varv}))))
      (is (= [:archived] (map :bucket (:sections (m/sections st t0 {:include-archived true})))))
      (let [st (run db st t0 {:command :reopen! :args {:thread "T7"}})]
        (is (not= :archived (:bucket (view st t0 "varv:T7"))))))))

(deftest snooze-runs-out
  (let [db (s/open nil)
        st (run db m/empty-state t0
                {:command :upsert-thread! :args {:source :obs :external-id "n" :work-state :working}}
                {:command :snooze! :args {:thread "n" :until (+ t0 1000)}})]
    (is (= :snoozed (:bucket (view st t0 "obs:n"))))
    (is (not= :snoozed (:bucket (view st (+ t0 1000) "obs:n"))))))

(deftest triage-and-defer
  (let [db (s/open nil)
        st (run db m/empty-state t0 {:command :upsert-thread! :args {:source :obs :external-id "d"
                                                                     :cards [{:kind :triage :severity :high :text "disk 95%"}
                                                                             {:kind :triage :severity :low :text "fyi"}]}})
        _ (is (= 1 (:badge (view st t0 "obs:d"))) "only high and medium triage are due")
        st (run db st t0 {:command :triage! :args {:thread "d" :card "1" :decision :defer :until (+ t0 5000)}})]
    (is (= :deferred (get-in st [:cards "obs:d/1" :state])))
    (is (not= :needs-decision (:bucket (view st t0 "obs:d"))))
    (is (= :needs-decision (:bucket (view st (+ t0 5000) "obs:d"))) "a deferred card comes back when due")
    (let [st (run db st t0 {:command :triage! :args {:thread "d" :card "1" :decision :accept}})]
      (is (= :dispatched (get-in st [:cards "obs:d/1" :state]))))
    (is (= :invalid (refusal st t0 {:command :triage! :args {:thread "d" :card "2" :decision :maybe}})))))

(deftest read-unread-and-handles
  (let [db (s/open nil)
        st (run db m/empty-state t0
                {:command :upsert-thread! :args {:source :obs :external-id "a" :message "hello"}}
                {:command :upsert-thread! :args {:source :agy :external-id "a"}}
                {:command :upsert-thread! :args {:source :agy :external-id "b"}})]
    (is (= :ambiguous (refusal st t0 {:command :read! :args {:thread "a"}})))
    (is (= :not-found (refusal st t0 {:command :read! :args {:thread "zz"}})))
    (is (:unread (view st t0 "obs:a")))
    (let [st (run db st t0 {:command :read! :args {:all true}})]
      (is (not-any? :unread (map #(view st t0 %) (keys (:threads st)))))
      (let [st (run db st t0 {:command :unread! :args {:thread "b"}})]
        (is (:unread (view st t0 "agy:b")))
        (is (= :unread (:bucket (view st t0 "agy:b"))))))))

(deftest answers-and-drafts
  (let [db (s/open nil)
        st (run db m/empty-state t0 ask {:command :answer! :args {:thread "T7" :text "neither, wait"}})]
    (is (= {:text "neither, wait"} (dissoc (get-in st [:cards "varv:T7/1" :draft]) :version)))
    (let [st (run db st t0 {:command :discard-draft! :args {:thread "T7"}})]
      (is (= :open (get-in st [:cards "varv:T7/1" :state])))
      (is (= :no-draft (refusal st t0 {:command :send! :args {:thread "T7" :card "1"}}))))
    (testing "a thread with no card keeps a thread draft"
      (let [db (s/open nil)
            st (run db m/empty-state t0 {:command :upsert-thread! :args {:source :obs :external-id "chat"}}
                    {:command :answer! :args {:thread "chat" :text "on it"}})]
        (is (= {:text "on it"} (get-in st [:threads "obs:chat" :draft])))
        (let [st (run db st t0 {:command :send! :args {:thread "chat"}})]
          (is (nil? (get-in st [:threads "obs:chat" :draft])))
          (is (= "on it" (:text (peek (get-in st [:messages "obs:chat"]))))))))))

(deftest deadlines
  (let [utc (ZoneId/of "UTC")
        now 1766140000000]
    (is (= 1766221200000 (m/parse-until "tomorrow" now utc)))
    (is (= 1766394000000 (m/parse-until "next week" now utc)) "next Monday 09:00")
    (is (= 1767258000000 (m/parse-until "2026-01-01" now utc)))
    (is (= 1767258000123 (m/parse-until "1767258000123" now utc)))
    (is (= 42 (m/parse-until 42 now utc)))
    (is (thrown? clojure.lang.ExceptionInfo (m/parse-until "soonish" now utc)))))
