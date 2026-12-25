(ns utkik.store
  "The only SQL. utkik.db holds the append-only events, the idempotent
  command results, and the transactional outbox for outbound effects. The
  state is `utkik.model/fold` over every event. `commit!` runs one command
  and enqueues its outbound effects in one SQLite transaction, so a crash
  leaves either all of its events and outbox rows or none."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [utkik.model :as model]
            [utkik.sqlite :as sq])
  (:import [java.time Instant]))

(def ^:private schema-version 2)

(def ^:private schema-v1
  ["create table if not exists events (seq integer primary key, at text not null, kind text not null, thread text, data text not null)"
   "create table if not exists commands (id text primary key, at text not null, result text not null)"
   "create index if not exists events_thread on events (thread, seq)"])

(def ^:private schema-v2
  ["create table if not exists outbox (id text primary key, seq integer not null, thread text, source text, payload text not null, state text not null, attempts integer not null default 0, next_at integer not null, last_error text, created_at text not null, updated_at text not null)"
   "create index if not exists outbox_due on outbox (state, next_at, seq)"])

(defn open
  "Opens or creates the database at PATH (nil for memory) in WAL mode with
  synchronous=full, migrating to the current schema version. SQLITE-OPTS go to
  utkik.sqlite/open. Returns the connection."
  [path & [sqlite-opts]]
  (when path (fs/create-dirs (fs/parent (fs/absolutize path))))
  (let [db (sq/open path sqlite-opts)]
    (doseq [pragma ["pragma journal_mode=wal" "pragma synchronous=full"]]
      (sq/query db pragma))
    (let [ver (long (:user_version (first (sq/query db "pragma user_version"))))]
      (when (< ver schema-version)
        (sq/with-transaction db
          (when (zero? ver)
            (doseq [ddl schema-v1] (sq/execute! db ddl)))
          (when (< ver 2)
            (doseq [ddl schema-v2] (sq/execute! db ddl)))
          (sq/execute! db (str "pragma user_version=" schema-version)))))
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

(defn- parse-ms [iso]
  (try (.toEpochMilli (Instant/parse iso))
       (catch Exception _ (System/currentTimeMillis))))

(defn- read-outbox [{:keys [id seq thread source payload state attempts next_at last_error created_at updated_at]}]
  {:id id :seq seq :thread thread
   :source (when source (keyword source))
   :payload (edn/read-string payload)
   :state (keyword state)
   :attempts attempts :next-at next_at :last-error last_error
   :created-at created_at :updated-at updated_at})

(defn due-outbox
  "Pending outbox rows whose :next-at <= NOW-MS, oldest first."
  [db now-ms limit]
  (mapv read-outbox
        (sq/query db ["select * from outbox where state = 'pending' and next_at <= ? order by seq, id limit ?"
                      (long now-ms) (long (or limit 64))])))

(defn outbox-rows
  "Outbox rows filtered by optional :state, :thread and :limit, oldest first."
  [db & [{:keys [state thread limit]}]]
  (let [clauses (cond-> []
                  state (conj ["state = ?" (name state)])
                  thread (conj ["thread = ?" (str thread)]))
        where (when (seq clauses) (str " where " (apply str (interpose " and " (map first clauses)))))
        params (mapv second clauses)
        sql (str "select * from outbox" where " order by seq, id limit ?")]
    (mapv read-outbox (sq/query db (into [sql] (conj params (long (or limit 200))))))))

(defn mark-outbox-done! [db id now-iso]
  (sq/execute! db ["update outbox set state = 'done', last_error = null, updated_at = ? where id = ?" now-iso id]))

(defn mark-outbox-retry! [db id attempts next-at err now-iso]
  (sq/execute! db ["update outbox set state = 'pending', attempts = ?, next_at = ?, last_error = ?, updated_at = ? where id = ?"
                   (long attempts) (long next-at) (str err) now-iso id]))

(defn mark-outbox-dead! [db id attempts err now-iso]
  (sq/execute! db ["update outbox set state = 'dead', attempts = ?, last_error = ?, updated_at = ? where id = ?"
                   (long attempts) (str err) now-iso id]))

(defn commit!
  "Runs DECIDE, a function from state to {:events :result :outbound ...},
  against STATE in one transaction under command ID. If ID ran before,
  returns its stored result and writes nothing. Any :outbound decisions are
  inserted into the outbox table in the same transaction. Returns
  {:state :result :events :repeat? :outbox ...}. SETTLE (fn [db]) writes more
  in the same transaction, also for an ID that ran before. A refusal rolls
  back and rethrows."
  [db state id now-iso decide & [settle]]
  (sq/with-transaction db
    (when settle (settle db))
    (if-let [row (first (sq/query db ["select result from commands where id = ?" id]))]
      {:state state :result (edn/read-string (:result row)) :events [] :outbox [] :repeat? true}
      (let [{:keys [events result outbound] :as answer} (decide state)
            base (:last-seq state)
            events (vec (map-indexed (fn [i e] (assoc e :seq (+ base i 1) :at now-iso)) events))
            new-state (reduce model/fold state events)
            now-ms (parse-ms now-iso)
            out-seq (:last-seq new-state)
            outbox-ids (vec (for [[i d] (map-indexed vector outbound)]
                              (let [oid (str id "/dispatch-" i)
                                    tid (:thread d)
                                    src (or (:source d) (get-in new-state [:threads tid :source]))]
                                (sq/execute! db ["insert into outbox (id, seq, thread, source, payload, state, attempts, next_at, created_at, updated_at) values (?, ?, ?, ?, ?, 'pending', 0, ?, ?, ?)"
                                                 oid out-seq tid (some-> src name) (pr-str d) now-ms now-iso now-iso])
                                oid)))]
        (doseq [{:keys [seq at kind thread data]} events]
          (sq/execute! db ["insert into events (seq, at, kind, thread, data) values (?, ?, ?, ?, ?)"
                           seq at (name kind) thread (pr-str data)]))
        (sq/execute! db ["insert into commands (id, at, result) values (?, ?, ?)" id now-iso (pr-str result)])
        (assoc answer :state new-state :events events :outbox outbox-ids :repeat? false)))))
