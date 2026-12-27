(ns varv.durable
  "Per-conversation durable SQLite state (session.db): idempotent deliveries,
  transactional turn checkpoints, and typed state docs. Replaces file-based
  mailbox/*.json polling on hosted Worker sessions so crashes mid-turn recover
  without losing or duplicating already-completed deliveries."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [sqlite :as sq])
  (:import [java.time Instant]))

(def ^:private schema-version 1)

(def ^:private schema
  ["create table if not exists deliveries (id text primary key, kind text not null, text text not null, state text not null, at text not null, at_ms integer not null, claimed_at text, done_at text)"
   "create index if not exists deliveries_state on deliveries (state, at_ms)"
   "create table if not exists turns (id text primary key, delivery_id text, phase text not null, started_at text not null, updated_at text not null, error text)"
   "create index if not exists turns_phase on turns (phase, started_at)"
   "create table if not exists docs (key text primary key, value text not null, updated_at text not null)"])

(defn db-path [root] (str (fs/path root "session.db")))

(defn exists? [root] (fs/exists? (db-path root)))

(defn- now-ms [db] ((or (:now-ms db) #(System/currentTimeMillis))))
(defn- now-str [db] (str (Instant/ofEpochMilli (long (now-ms db)))))

(defn open
  "Open or create session.db under conversation ROOT (or :memory: when nil)."
  ([root] (open root nil))
  ([root {:keys [now-ms sqlite-opts]}]
   (when root (fs/create-dirs root))
   (let [path (when root (db-path root))
         db (cond-> (sq/open path (merge {:busy-timeout-ms 5000} sqlite-opts))
              now-ms (assoc :now-ms now-ms))]
     (doseq [pragma ["pragma journal_mode=wal" "pragma synchronous=full" "pragma foreign_keys=on"]]
       (sq/query db pragma))
     (when (zero? (long (:user_version (first (sq/query db "pragma user_version")))))
       (sq/with-transaction db
         (doseq [ddl schema] (sq/execute! db ddl))
         (sq/execute! db (str "pragma user_version=" schema-version))))
     db)))

(def close! sq/close!)

(defn with-db
  [root f]
  (let [db (open root)]
    (try (f db) (finally (close! db)))))

(defn enqueue!
  "Idempotently enqueue delivery {:id :kind :text}. Repeating an existing :id
  is a no-op and returns {:id :inserted? false :state <existing>}."
  [db {:keys [id kind text]}]
  (sq/with-transaction db
    (if-let [existing (first (sq/query db ["select state from deliveries where id = ?" id]))]
      {:id id :inserted? false :state (keyword (:state existing))}
      (let [ms (long (now-ms db))
            at (str (Instant/ofEpochMilli ms))]
        (sq/execute! db ["insert into deliveries (id, kind, text, state, at, at_ms) values (?, ?, ?, 'queued', ?, ?)"
                         id (or kind "mail") (str text) at ms])
        {:id id :inserted? true :state :queued}))))

(defn reclaim-interrupted!
  "On host/session boot after a crash, move any :claimed deliveries back to
  :queued and mark any non-terminal turns :interrupted so unfinished work
  resumes cleanly without duplicating :done deliveries."
  [db]
  (sq/with-transaction db
    (let [at (now-str db)
          claimed (sq/query db "select id from deliveries where state = 'claimed' order by rowid")
          active (sq/query db "select id from turns where phase not in ('done', 'interrupted', 'limited', 'failed') order by rowid")]
      (when (seq claimed)
        (sq/execute! db ["update deliveries set state = 'queued', claimed_at = null where state = 'claimed'"]))
      (when (seq active)
        (sq/execute! db ["update turns set phase = 'interrupted', updated_at = ?, error = coalesce(error, 'process restarted') where phase not in ('done', 'interrupted', 'limited', 'failed')" at]))
      {:reclaimed (mapv :id claimed) :interrupted-turns (mapv :id active)})))

(defn pending
  "Queued deliveries, oldest first."
  [db]
  (mapv (fn [r] (update r :state keyword))
        (sq/query db "select id, kind, text, state, at, at_ms from deliveries where state = 'queued' order by rowid")))

(defn claim-next!
  "Atomically claim the oldest :queued delivery and open a turn checkpoint for
  it. Returns {:delivery {...} :turn-id ...} or nil when none wait."
  [db]
  (sq/with-transaction db
    (when-let [row (first (sq/query db "select id, kind, text, at, at_ms from deliveries where state = 'queued' order by rowid limit 1"))]
      (let [at (now-str db)
            turn-id (str "turn-" (now-ms db) "-" (:id row))]
        (sq/execute! db ["update deliveries set state = 'claimed', claimed_at = ? where id = ?" at (:id row)])
        (sq/execute! db ["insert or replace into turns (id, delivery_id, phase, started_at, updated_at) values (?, ?, 'prompted', ?, ?)"
                         turn-id (:id row) at at])
        {:delivery (assoc row :state :claimed) :turn-id turn-id}))))

(defn checkpoint-turn!
  "Record a turn phase transition (:generating, :tool, :done, :interrupted, :limited, :failed)."
  ([db turn-id phase] (checkpoint-turn! db turn-id phase nil))
  ([db turn-id phase error]
   (sq/execute! db ["update turns set phase = ?, updated_at = ?, error = ? where id = ?"
                    (name phase) (now-str db) (some-> error str) turn-id])
   phase))

(defn finish-turn!
  "Atomically settle TURN-ID and its DELIVERY-ID. On :done or :interrupted the
  delivery is marked :done; on :limited or :failed the delivery is released back
  to :queued so a resume can retry it."
  ([db turn-id delivery-id phase] (finish-turn! db turn-id delivery-id phase nil))
  ([db turn-id delivery-id phase error]
   (sq/with-transaction db
     (let [at (now-str db)
           settle? (#{:done :interrupted :cancelled} phase)]
       (sq/execute! db ["update turns set phase = ?, updated_at = ?, error = ? where id = ?"
                        (name phase) at (some-> error str) turn-id])
       (when delivery-id
         (if settle?
           (sq/execute! db ["update deliveries set state = 'done', done_at = ? where id = ?" at delivery-id])
           (sq/execute! db ["update deliveries set state = 'queued', claimed_at = null where id = ? and state = 'claimed'" delivery-id])))))
   phase))

(defn mark-done!
  "Mark delivery ID :done (e.g., for an immediate cancel or manual ack)."
  [db id]
  (sq/execute! db ["update deliveries set state = 'done', done_at = ? where id = ?" (now-str db) id])
  id)

(defn waiting-since
  "Epoch ms when delivery ID was enqueued if it is still :queued or :claimed,
  or nil once it is :done or absent."
  [db id]
  (:at_ms (first (sq/query db ["select at_ms from deliveries where id = ? and state in ('queued', 'claimed')" id]))))

(defn delivery-state [db id]
  (some-> (first (sq/query db ["select state from deliveries where id = ?" id])) :state keyword))

(defn active-turns [db]
  (mapv #(update % :phase keyword)
        (sq/query db "select id, delivery_id, phase, started_at, updated_at, error from turns where phase not in ('done', 'interrupted', 'limited', 'failed') order by rowid")))

(defn put-doc!
  "Store typed EDN document VALUE under KEY."
  [db k value]
  (sq/execute! db ["insert or replace into docs (key, value, updated_at) values (?, ?, ?)"
                   (name k) (pr-str value) (now-str db)])
  value)

(defn get-doc
  "Read typed EDN document under KEY, or nil."
  [db k]
  (some-> (first (sq/query db ["select value from docs where key = ?" (name k)])) :value edn/read-string))
