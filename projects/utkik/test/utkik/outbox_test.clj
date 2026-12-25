(ns utkik.outbox-test
  "Durable transactional outbox: schema v1->v2 migration, crash recovery
  (effects committed before a stop/restart still deliver exactly once),
  transient backoff retry vs permanent dead-letter, and PBT with reach claims."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.connector :as connector]
            [utkik.props :as props]
            [utkik.server :as server]
            [utkik.sqlite :as sq]
            [utkik.store :as store]))

(defn- temp-dir [] (str (fs/create-temp-dir {:prefix "utkik-outbox"})))

(defn- u [ctx command args & [id]]
  (server/handle ctx (cond-> {:token (:token ctx) :command command :args args} id (assoc :id id))))

(deftest schema-v1-migrates-to-v2
  (let [dir (temp-dir)
        path (str (fs/path dir "utkik.db"))]
    (try
      ;; Create a raw schema v1 DB with one event, then open through utkik.store.
      (sq/with-conn [raw path]
        (sq/execute! raw "create table events (seq integer primary key, at text not null, kind text not null, thread text, data text not null)")
        (sq/execute! raw "create table commands (id text primary key, at text not null, result text not null)")
        (sq/execute! raw "pragma user_version=1"))
      (let [db (store/open path)]
        (try
          (is (= 2 (:user_version (first (sq/query db "pragma user_version")))))
          (is (= [] (store/outbox-rows db)))
          (finally (store/close! db))))
      (finally (fs/delete-tree dir)))))

(deftest outbox-survives-restart-and-retries-transient
  (let [dir (temp-dir)
        clock (atom 1766140000000)
        delivered (atom [])
        mode (atom :down)]
    (connector/register!
     {:source :flaky
      :dispatch (fn [_ d]
                  (case @mode
                    :down (throw (ex-info "upstream offline" {:error :down}))
                    :perm (throw (ex-info "bad request" {:error :invalid}))
                    :ok (do (swap! delivered conj (:text d))
                            [{:command :append-message! :args {:thread (:thread d) :text "acked"}}])))})
    (try
      ;; 1. Commit with drain-on-commit false (simulating crash right after SQLite commit).
      (let [ctx (server/start! {:dir dir :connectors [:flaky] :connectors? false :outbox-worker? false
                                :drain-on-commit false :now #(deref clock)})]
        (try
          (u ctx :upsert-thread! {:source :flaky :external-id "1" :title "Flaky"})
          (u ctx :note! {:thread "flaky:1" :text "deliver me"} "cmd-1")
          ;; Repeat same command-id: must not enqueue a second outbox row.
          (u ctx :note! {:thread "flaky:1" :text "deliver me"} "cmd-1")
          (is (= 1 (count (:ok (u ctx :outbox {:state :pending})))))
          (is (= [] @delivered))
          (finally (server/stop! ctx))))

      ;; 2. Restart: first pass hits transient :down -> retries with backoff.
      (let [ctx (server/start! {:dir dir :connectors [:flaky] :connectors? false :outbox-worker? false
                                :outbox-backoff-ms 500 :outbox-max-attempts 3 :now #(deref clock)})]
        (try
          (is (= {:done 0 :retried 1 :dead 0} (server/drain-outbox! ctx)))
          (is (= 1 (:attempts (first (:ok (u ctx :outbox {:state :pending}))))))
          ;; Before backoff elapses, nothing is due.
          (swap! clock + 200)
          (is (= {:done 0 :retried 0 :dead 0} (server/drain-outbox! ctx)))
          ;; Upstream comes back and backoff elapses -> delivers once and commits reply.
          (reset! mode :ok)
          (swap! clock + 400)
          (is (= {:done 1 :retried 0 :dead 0} (server/drain-outbox! ctx)))
          (is (= ["deliver me"] @delivered))
          (is (empty? (:ok (u ctx :outbox {:state :pending}))))
          (is (= 1 (count (:ok (u ctx :outbox {:state :done})))))
          (is (= "acked" (:text (peek (:messages (:ok (u ctx :thread {:id "flaky:1"})))))))

          ;; 3. Permanent refusal dead-letters immediately without retry.
          (reset! mode :perm)
          (u ctx :note! {:thread "flaky:1" :text "bad"} "cmd-2")
          (is (= 1 (count (:ok (u ctx :outbox {:state :dead})))))
          (finally (server/stop! ctx))))
      (finally
        (connector/unregister! :flaky)
        (fs/delete-tree dir)))))

(deftest outbox-delivery-property
  (props/check
   "outbox delivers every transient item once and never re-delivers on restart or duplicate cmd"
   40
   #{:transient-retried :permanent-dead :recovered-after-restart :deduped :files-as-paths}
   (prop/for-all [steps (gen/vector
                         (gen/one-of
                          [(gen/tuple (gen/return :note) (gen/elements [:ok :down :perm]) gen/small-integer)
                           (gen/return [:restart])
                           (gen/return [:tick])])
                         4 16)]
     (let [dir (temp-dir)
           clock (atom 1766140000000)
           behavior (atom :ok)
           delivered (atom [])
           seen-cids (atom #{})
           expected-ok (atom #{})
           start-ctx #(server/start! {:dir dir :connectors [:pbt] :connectors? false :outbox-worker? false
                                      :drain-on-commit false :outbox-backoff-ms 100 :outbox-max-attempts 6
                                      :now (fn [] @clock)})]
       (connector/register!
        {:source :pbt
         :dispatch (fn [_ d]
                     (case @behavior
                       :down (throw (ex-info "down" {:error :down}))
                       :perm (throw (ex-info "perm" {:error :invalid}))
                       :ok (do (swap! delivered conj (:text d)) [])))})
       (try
         (let [ctx (atom (start-ctx))]
           (try
             (u @ctx :upsert-thread! {:source :pbt :external-id "1" :title "PBT"})
             (doseq [[idx step] (map-indexed vector steps)]
               (case (first step)
                 :note
                 (let [[_ mode k] step
                       cid (str "c-" (mod (Math/abs (long k)) 5))
                       files (when (odd? (mod (Math/abs (long k)) 5)) ["/tmp/a.png" "/tmp/b.md"])
                       ;; this connector takes only text, so files arrive as paths in it
                       txt (cond-> (str "msg-" cid) files (str "\nAttached file: /tmp/a.png\nAttached file: /tmp/b.md"))
                       dup? (contains? @seen-cids cid)]
                   (swap! seen-cids conj cid)
                   (when files (props/reached! :files-as-paths))
                   (u @ctx :note! (cond-> {:thread "pbt:1" :text (str "msg-" cid)} files (assoc :attachments files)) cid)
                   (if dup?
                     (props/reached! :deduped)
                     (do
                       (reset! behavior mode)
                       (let [res (server/drain-outbox! @ctx)]
                         (when (pos? (:retried res)) (props/reached! :transient-retried))
                         (when (pos? (:dead res)) (props/reached! :permanent-dead))
                         (when (not= :perm mode) (swap! expected-ok conj txt))))))
                 :restart
                 (do (server/stop! @ctx)
                     (reset! ctx (start-ctx))
                     (when (seq (:ok (u @ctx :outbox {:state :pending})))
                       (props/reached! :recovered-after-restart)))
                 :tick
                 (do (swap! clock + 5000)
                     (reset! behavior :ok)
                     (server/drain-outbox! @ctx))))
             ;; Final recovery pass with healthy connector and advanced clock.
             (reset! behavior :ok)
             (dotimes [_ 6]
               (swap! clock + 40000)
               (server/drain-outbox! @ctx))
             (and (empty? (:ok (u @ctx :outbox {:state :pending})))
                  (= (count @delivered) (count (set @delivered)))
                  (every? (set @delivered) @expected-ok))
             (finally (server/stop! @ctx))))
         (finally
           (connector/unregister! :pbt)
           (fs/delete-tree dir)))))))