(ns utkik.store
  "Single-transaction SQLite WAL EventSink (T3 Code + Jido Directive outbox).
   Uses desk_events / desk_directives / desk_receipts tables so existing v2
   utkik.db files upgrade cleanly without clobbering legacy history."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [sqlite :as sq]))

(def ^:private schema-version 3)

(def ^:private schema-v3
  ["create table if not exists desk_events (
      seq integer primary key,
      at integer not null,
      kind text not null,
      subject text,
      signal_id text,
      causation_id text,
      correlation_id text,
      data text not null)"
   "create index if not exists desk_events_subject on desk_events (subject, seq)"
   "create table if not exists desk_directives (
      id text primary key,
      seq integer not null,
      lane text not null,
      subject text,
      kind text not null,
      payload text not null,
      state text not null,
      attempts integer not null default 0,
      next_at integer not null,
      last_error text,
      created_at integer not null,
      updated_at integer not null)"
   "create index if not exists desk_directives_due on desk_directives (state, lane, next_at, seq)"
   "create table if not exists desk_receipts (
      id text primary key,
      at integer not null,
      result text not null)"])

(defn open
  [path & [opts]]
  (when path (fs/create-dirs (fs/parent (fs/absolutize path))))
  (let [db (sq/open path opts)]
    (doseq [p ["pragma journal_mode=wal"
               "pragma synchronous=full"
               "pragma busy_timeout=5000"]]
      (sq/query db p))
    (let [ver (long (or (:user_version (first (sq/query db "pragma user_version"))) 0))]
      (when (< ver schema-version)
        (sq/with-transaction db
          (doseq [ddl schema-v3] (sq/execute! db ddl))
          (sq/execute! db (str "pragma user_version=" schema-version)))))
    db))

(def close! sq/close!)

(defn- decode-event [{:keys [seq at kind subject signal_id causation_id correlation_id data]}]
  {:seq seq
   :at at
   :kind (keyword kind)
   :subject subject
   :signal-id signal_id
   :causation-id causation_id
   :correlation-id correlation_id
   :data (edn/read-string data)})

(defn- decode-directive [{:keys [id seq lane subject kind payload state attempts next_at last_error created_at updated_at]}]
  {:id id
   :seq seq
   :lane (keyword lane)
   :subject subject
   :kind (keyword kind)
   :payload (edn/read-string payload)
   :state (keyword state)
   :attempts attempts
   :next-at next_at
   :last-error last_error
   :created-at created_at
   :updated-at updated_at})

(defn last-seq [db]
  (long (or (:seq (first (sq/query db "select coalesce(max(seq), 0) as seq from desk_events"))) 0)))

(defn all-events [db]
  (mapv decode-event (sq/query db "select * from desk_events order by seq")))

(defn events-since [db after & [limit]]
  (mapv decode-event
        (sq/query db ["select * from desk_events where seq > ? order by seq limit ?"
                      (long after) (long (or limit 500))])))

(defn receipt [db id]
  (when-let [row (first (sq/query db ["select result from desk_receipts where id = ?" (str id)]))]
    (edn/read-string (:result row))))

(defn commit!
  "Atomically appends EVENTS, enqueues DIRECTIVES, and optionally records RECEIPT."
  [db {:keys [events directives receipt-id receipt-result now-ms]}]
  (let [ts (long (or now-ms (System/currentTimeMillis)))]
    (sq/with-transaction db
      (let [base-seq (last-seq db)
            numbered (map-indexed (fn [i ev] (assoc ev :seq (+ base-seq i 1))) events)]
        (doseq [{:keys [seq at kind subject signal-id causation-id correlation-id data]} numbered]
          (sq/execute! db
                       ["insert into desk_events (seq, at, kind, subject, signal_id, causation_id, correlation_id, data) values (?, ?, ?, ?, ?, ?, ?, ?)"
                        seq (long (or at ts)) (subs (str kind) 1) subject signal-id causation-id correlation-id (pr-str data)]))
        (let [final-seq (if (seq numbered) (:seq (last numbered)) base-seq)]
          (doseq [{:keys [id lane subject kind payload next-at]} directives]
            (sq/execute! db
                         ["insert or ignore into desk_directives (id, seq, lane, subject, kind, payload, state, attempts, next_at, last_error, created_at, updated_at) values (?, ?, ?, ?, ?, ?, 'pending', 0, ?, null, ?, ?)"
                          id final-seq (name (or lane :provider)) subject (subs (str kind) 1)
                          (pr-str payload) (long (or next-at ts)) ts ts]))
          (when receipt-id
            (sq/execute! db
                         ["insert or replace into desk_receipts (id, at, result) values (?, ?, ?)"
                          (str receipt-id) ts (pr-str receipt-result)]))
          {:seq final-seq :events (vec numbered)})))))

(defn due-directives
  [db & [{:keys [lane now-ms limit]}]]
  (let [ts (long (or now-ms (System/currentTimeMillis)))
        lim (long (or limit 64))]
    (mapv decode-directive
          (if lane
            (sq/query db ["select * from desk_directives where state = 'pending' and lane = ? and next_at <= ? order by seq, id limit ?"
                          (name lane) ts lim])
            (sq/query db ["select * from desk_directives where state = 'pending' and next_at <= ? order by seq, id limit ?"
                          ts lim])))))

(defn directives-by-state [db & [state]]
  (mapv decode-directive
        (if state
          (sq/query db ["select * from desk_directives where state = ? order by seq, id limit 200" (name state)])
          (sq/query db "select * from desk_directives order by seq desc limit 200"))))

(defn mark-directive-done! [db id now-ms]
  (sq/execute! db ["update desk_directives set state = 'done', last_error = null, updated_at = ? where id = ?"
                   (long now-ms) id]))

(defn mark-directive-retry! [db id attempts next-at err now-ms]
  (sq/execute! db ["update desk_directives set state = 'pending', attempts = ?, next_at = ?, last_error = ?, updated_at = ? where id = ?"
                   (long attempts) (long next-at) (str err) (long now-ms) id]))

(defn mark-directive-dead! [db id err now-ms]
  (sq/execute! db ["update desk_directives set state = 'dead', last_error = ?, updated_at = ? where id = ?"
                   (str err) (long now-ms) id]))
