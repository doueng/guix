(ns utkik.notify-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [utkik.notify :as notify]
            [utkik.server :as server]))

(def ^:private t0 1766140000000)

(defn- ok! [ctx command args]
  (let [r (server/handle ctx {:token (:token ctx) :command command :args args})]
    (when-not (contains? r :ok)
      (throw (ex-info (str command " refused: " (pr-str r)) {:args args :response r})))
    (:ok r)))

(deftest notify-plan-is-idempotent-resets-on-resolve-and-honors-dnd
  (let [dir (str (fs/create-temp-dir {:prefix "utkik-notify-"}))
        sent (atom [])
        ctx (server/start! {:dir dir :connectors? false :now (constantly t0)
                            :desktop-notify (notify/make-notifier #(swap! sent conj %))})]
    (try
      (ok! ctx :upsert-thread! {:source :varv :external-id "T1" :title "Fix build"})
      (let [{cid :card} (ok! ctx :upsert-card! {:thread "varv:T1" :external-id "a1" :kind :approval :text "Approve land?"})]
        (testing "opening an approval card emits one critical desktop notification"
          (is (= 1 (count @sent)))
          (is (= :critical (:urgency (first @sent))))
          (is (= [:card "varv:T1" cid] (:key (first @sent)))))
        (testing "repeat state pass is idempotent"
          (let [p1 (notify/plan @(:state ctx) t0 #{[:card "varv:T1" cid]} {})]
            (is (empty? (:notify p1)))
            (is (= #{[:card "varv:T1" cid]} (:active p1)))))
        (testing "DND suppresses alerts while tracking active keys"
          (let [dnd (notify/plan @(:state ctx) t0 #{} {:do-not-disturb true})]
            (is (empty? (:notify dnd)))
            (is (= #{[:card "varv:T1" cid]} (:active dnd)))))
        (testing "resolving card clears active key; opening a choice card alerts with normal urgency"
          (ok! ctx :resolve-card! {:thread "varv:T1" :card cid :state :resolved})
          (let [{cid2 :card} (ok! ctx :upsert-card! {:thread "varv:T1" :external-id "c2" :kind :choice
                                                     :text "Next step?" :options ["A" "B"]})]
            (is (= 2 (count @sent)))
            (is (= :normal (:urgency (second @sent))))
            (is (= [:card "varv:T1" cid2] (:key (second @sent)))))))
      (finally
        (server/stop! ctx)
        (fs/delete-tree dir)))))
