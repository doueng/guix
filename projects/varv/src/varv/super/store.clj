(ns varv.super.store
  "The only SQL. super.db holds the append-only events and the commands with
  the result each returned. The state is nothing but `varv.super.model/fold` over
  the events, from the newest snapshot on; `commit!` runs a command as one
  transaction."
  (:require [varv.sqlite :as sq]
            [varv.super.model :as model]
            [clojure.edn :as edn]))

(def ^:private schema-version 2)

(def ^:private schema
  ["create table if not exists events (seq integer primary key, at text not null, kind text not null, thread text, data text not null, v integer not null default 1)"
   "create table if not exists commands (id text primary key, at text not null, result text not null)"
   "create index if not exists events_thread on events (thread, seq)"])

(defn- now-str [db]
  (str ((or (:now-inst db) #(java.time.Instant/now)))))

(defn- append!
  [db events]
  (let [now (now-str db)
        last-seq (:seq (first (sq/query db "select coalesce(max(seq), 0) as seq from events")))
        events (vec (map-indexed (fn [i e] (assoc e :seq (+ last-seq i 1) :at now :v (model/version-of (:kind e)))) events))]
    (doseq [{:keys [seq at kind thread data v]} events]
      (sq/execute! db ["insert into events (seq, at, kind, thread, data, v) values (?, ?, ?, ?, ?, ?)"
                       seq at (name kind) thread (pr-str data) v]))
    events))

(defn snapshot!
  "Append STATE to DB as a snapshot event, so `replay` starts from it and
  needs no event before it. Older snapshots are derived data no read uses, so
  they go."
  [db state]
  (sq/with-transaction db
    (let [[{:keys [seq]} :as written] (append! db [{:kind :snapshot :data {:state state}}])]
      (sq/execute! db ["delete from events where kind = 'snapshot' and seq < ?" seq])
      written)))

(defn open
  "Open or create the database at PATH (nil for memory), with the pragmas the
  design names, creating the current schema in a new one. Optional OPTS may pass
  :now-inst (0-arg fn returning an Instant, for deterministic simulation) and
  :sqlite-opts (passed to varv.sqlite/open, e.g. :vfs and :busy-timeout-ms).
  Returns the connection."
  ([path] (open path nil))
  ([path {:keys [now-inst sqlite-opts]}]
   (let [db (cond-> (sq/open path sqlite-opts)
              now-inst (assoc :now-inst now-inst))]
     (doseq [pragma ["pragma journal_mode=wal" "pragma synchronous=full" "pragma foreign_keys=on"]]
       (sq/query db pragma))
     (case (long (:user_version (first (sq/query db "pragma user_version"))))
       0 (sq/with-transaction db
           (doseq [ddl schema] (sq/execute! db ddl))
           (sq/execute! db (str "pragma user_version=" schema-version)))
       nil)
     db)))

(def close! sq/close!)

(defn- read-event [{:keys [seq at kind thread data v]}]
  (model/upcast {:seq seq :at at :kind (keyword kind) :thread thread :data (edn/read-string data) :v v}))

(defn events
  "Events in DB after seq AFTER, oldest first, optionally those of THREAD, each
  in today's format. Snapshots are the store's own and are left out."
  ([db] (events db 0 nil))
  ([db after thread]
   (mapv read-event
         (if thread
           (sq/query db ["select * from events where seq > ? and thread = ? and kind != 'snapshot' order by seq" after thread])
           (sq/query db ["select * from events where seq > ? and kind != 'snapshot' order by seq" after])))))

(defn last-seq
  "The seq of DB's newest event: a cursor for `events` that skips the past."
  [db]
  (:seq (first (sq/query db "select coalesce(max(seq), 0) as seq from events"))))

(defn replay
  "The state of DB: its newest snapshot, if any, with every later event folded in."
  [db]
  (let [from (:seq (first (sq/query db "select coalesce(max(seq), 0) as seq from events where kind = 'snapshot'")))]
    (transduce (map read-event) (completing model/fold) model/empty-state
               (sq/query db ["select * from events where seq >= ? order by seq" from]))))

(defn done?
  "Whether a command under ID has been committed."
  [db id]
  (boolean (seq (sq/query db ["select 1 from commands where id = ?" id]))))

(defn commit!
  "Run COMMAND for PRINCIPAL against STATE in one transaction. A command id
  seen before returns its stored result unchanged. Otherwise the model decides,
  the events are written, and the result is stored under the id. Returns
  {:state :result :repeat?}. A refusal rolls back and rethrows."
  [db state principal {:keys [id] :as command}]
  (sq/with-transaction db
    (model/authorize state principal command)
    (if-let [row (first (sq/query db ["select result from commands where id = ?" id]))]
      {:state state :result (edn/read-string (:result row)) :repeat? true}
      (let [{:keys [events result]} (model/decide state principal command)
            events (append! db events)]
        (sq/execute! db ["insert into commands (id, at, result) values (?, ?, ?)" id (now-str db) (pr-str result)])
        {:state (reduce model/fold state events) :result result :repeat? false}))))
