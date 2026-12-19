(ns utkik.store-test
  "The model and the store with the compiled core: replay, crash recovery,
  idempotent commands, and the core's safety rules as the owner meets them."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [utkik.conn.local]
            [utkik.model :as m]
            [utkik.store :as s])
  (:import [java.time ZoneId]))

(def t0 1766140000000)

(defn- run
  "Commits COMMANDS on db, one transaction per command, from state ST.
  Returns the state after them."
  [db st now & commands]
  (reduce (fn [st c] (:state (s/commit! db st (str (gensym "c")) (m/iso now) #(m/decide-all % now [c]))))
          st commands))

(defn- refusal
  "The :error of running COMMAND against ST, or nil when it is accepted."
  [st now command]
  (try (m/decide st now command) nil
       (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))

(defn- view [st now tid] (m/full-view st now tid))

(def ask {:command :upsert-thread!
          :args {:source :varv :external-id "T7" :title "Deploy?"
                 :cards [{:kind :choice :text "which branch" :options ["main" "next"] :recommended 2}]}})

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
        ;; the source changes the question after the owner drafted an answer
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
        now 1766140000000]                                 ; 2025-12-19T10:26:40Z, a Friday
    (is (= 1766221200000 (m/parse-until "tomorrow" now utc)))
    (is (= 1766394000000 (m/parse-until "next week" now utc)) "next Monday 09:00")
    (is (= 1767258000000 (m/parse-until "2026-01-01" now utc)))
    (is (= 1767258000123 (m/parse-until "1767258000123" now utc)))
    (is (= 42 (m/parse-until 42 now utc)))
    (is (thrown? clojure.lang.ExceptionInfo (m/parse-until "soonish" now utc)))))
