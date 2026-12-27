(ns varv.durable-test
  "Thin real-boundary & invariant tests for varv.durable (SQLite WAL turn and
  delivery checkpoints) and direct host delivery without mailbox/*.json files."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [varv.conversation :as conversation]
            [varv.durable :as durable]
            [varv.hermetic :as hermetic]
            [varv.inbox :as inbox]
            [varv.super.client :as client]
            [varv.super.host :as host]))

(use-fixtures :once hermetic/own-fixture)

(def ^:private varv-bin
  (str (fs/path hermetic/bin-dir "varv")))

(defn- eventually [ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (pred) (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(deftest durable-deliveries-are-exact-once-and-recover-from-mid-turn-crash
  (let [root (str (fs/create-temp-dir {:prefix "varv-durable"}))
        clock (atom 1700000000000)
        db (durable/open root {:now-ms #(deref clock)})]
    (try
      (testing "idempotent enqueue ignores repeated ids"
        (is (= {:id "m1" :inserted? true :state :queued} (durable/enqueue! db {:id "m1" :kind "mail" :text "first"})))
        (is (= {:id "m1" :inserted? false :state :queued} (durable/enqueue! db {:id "m1" :kind "mail" :text "dup"})))
        (is (= 1700000000000 (durable/waiting-since db "m1"))))

      (testing "claim + crash mid-turn reclaims delivery on reopen without duplicating done work"
        (let [{:keys [delivery turn-id]} (durable/claim-next! db)]
          (is (= "m1" (:id delivery)))
          (is (= :claimed (durable/delivery-state db "m1")))
          (is (= 1 (count (durable/active-turns db))))
          (durable/checkpoint-turn! db turn-id :generating))
        (durable/close! db))

      (let [db2 (durable/open root {:now-ms #(swap! clock + 1000)})]
        (try
          (let [rec (durable/reclaim-interrupted! db2)]
            (is (= ["m1"] (:reclaimed rec)))
            (is (= 1 (count (:interrupted-turns rec))))
            (is (= :queued (durable/delivery-state db2 "m1")))
            (is (empty? (durable/active-turns db2))))
          (let [{:keys [delivery turn-id]} (durable/claim-next! db2)]
            (is (= "m1" (:id delivery)))
            (durable/finish-turn! db2 turn-id "m1" :done)
            (is (= :done (durable/delivery-state db2 "m1")))
            (is (nil? (durable/waiting-since db2 "m1")))
            (is (= {:id "m1" :inserted? false :state :done}
                   (durable/enqueue! db2 {:id "m1" :kind "mail" :text "late retry"}))))
          (testing "typed state docs persist across reopens"
            (durable/put-doc! db2 :limit {:window "5-hour" :until 1700099999000})
            (is (= {:window "5-hour" :until 1700099999000} (durable/get-doc db2 :limit))))
          (finally (durable/close! db2))))
      (finally (fs/delete-tree root)))))

(deftest host-direct-deliver-runs-turn-without-mailbox-files
  (let [sd (client/super-dir)
        dir (str (fs/create-temp-dir {:prefix "varv-direct-ws"}))
        script (str (fs/path dir "script.edn"))
        init (str (fs/path dir "init.clj"))
        conv "super-W99"
        stop (host/start! sd)]
    (spit script (pr-str ["Direct durable reply."]))
    (spit init "")
    (try
      (is (eventually 10000 #(host/up? sd)))
      (with-redefs [varv.sysenv/getenv (let [e (merge (varv.sysenv/getenv) {"VARV_HOST_VARV" varv-bin})]
                                         (fn ([] e) ([k] (get e k))))]
        (host/call! sd :open {:conversation conv :dir dir :title "T99 direct"
                              :env {"VARV_MODEL" (str "script/" script) "VARV_INIT" init}}))
      (is (eventually 60000 #(:sid (first (host/call! sd :list {})))))
      (let [res (host/call! sd :deliver {:conversation conv :id "0000000001-o1" :kind "mail" :text "hello direct"})]
        (is (true? (:inserted? res))))
      (let [root (conversation/dir conv)
            messages (fs/path root "messages.jsonl")]
        (is (eventually 20000 #(and (fs/exists? messages) (str/includes? (slurp (str messages)) "Direct durable reply."))))
        (is (empty? (inbox/pending root)) "no mailbox/*.json files were needed")
        (is (eventually 10000 #(= :done (durable/with-db root (fn [db] (durable/delivery-state db "0000000001-o1")))))))
      (finally
        (stop)
        (doseq [s (vals @host/sessions)] (some-> (:proc s) :proc .destroyForcibly))
        (reset! host/sessions {})))))
