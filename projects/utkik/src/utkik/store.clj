(ns utkik.store
  "The only SQL. utkik.db holds the append-only events and, for each
  command id already run, the result it returned. The state is
  `utkik.model/fold` over every event. `commit!` runs one command as one
  transaction, so a crash leaves either all of its events or none."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [utkik.model :as model]
            [utkik.sqlite :as sq]))

(def ^:private schema-version 1)

(def ^:private schema
  ["create table if not exists events (seq integer primary key, at text not null, kind text not null, thread text, data text not null)"
   "create table if not exists commands (id text primary key, at text not null, result text not null)"
   "create index if not exists events_thread on events (thread, seq)"])

(defn open
  "Opens or creates the database at PATH (nil for memory) in WAL mode with
  synchronous=full, creating the schema in a new one. Returns the connection."
  [path]
  (when path (fs/create-dirs (fs/parent (fs/absolutize path))))
  (let [db (sq/open path)]
    (doseq [pragma ["pragma journal_mode=wal" "pragma synchronous=full"]]
      (sq/query db pragma))
    (when (zero? (long (:user_version (first (sq/query db "pragma user_version")))))
      (sq/with-transaction db
        (doseq [ddl schema] (sq/execute! db ddl))
        (sq/execute! db (str "pragma user_version=" schema-version))))
    db))

(def close! sq/close!)

(defn- read-event [{:keys [seq at kind thread data]}]
  {:seq seq :at at :kind (keyword kind) :thread thread :data (edn/read-string data)})

(defn last-seq [db]
  (:seq (first (sq/query db "select coalesce(max(seq), 0) as seq from events"))))

(defn events
  "Up to LIMIT events after seq AFTER, oldest first, only THREAD's when given."
  [db {:keys [after thread limit] :or {after 0 limit 1000}}]
  (mapv read-event
        (if thread
          (sq/query db ["select * from events where seq > ? and thread = ? order by seq limit ?" after thread limit])
          (sq/query db ["select * from events where seq > ? order by seq limit ?" after limit]))))

(defn replay
  "The state of DB: every event folded into the empty state."
  [db]
  (transduce (map read-event) (completing model/fold) model/empty-state
             (sq/query db "select * from events order by seq")))

(defn commit!
  "Runs DECIDE, a function from state to {:events :result ...}, against STATE
  in one transaction under command ID. If ID ran before, returns its stored
  result and writes nothing. Returns {:state :result :events :repeat? ...}
  with the rest of DECIDE's answer. A refusal rolls back and rethrows."
  [db state id now-iso decide]
  (sq/with-transaction db
    (if-let [row (first (sq/query db ["select result from commands where id = ?" id]))]
      {:state state :result (edn/read-string (:result row)) :events [] :repeat? true}
      (let [{:keys [events result] :as answer} (decide state)
            base (:last-seq state)
            events (vec (map-indexed (fn [i e] (assoc e :seq (+ base i 1) :at now-iso)) events))]
        (doseq [{:keys [seq at kind thread data]} events]
          (sq/execute! db ["insert into events (seq, at, kind, thread, data) values (?, ?, ?, ?, ?)"
                           seq at (name kind) thread (pr-str data)]))
        (sq/execute! db ["insert into commands (id, at, result) values (?, ?, ?)" id now-iso (pr-str result)])
        (assoc answer :state (reduce model/fold state events) :events events :repeat? false)))))
