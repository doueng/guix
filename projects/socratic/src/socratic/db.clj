(ns socratic.db
  "The store: one SQLite file. Every write of a card or review log takes the
  next value of a change counter, seq, so a client asks for everything after
  the seq it last saw."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [socratic.sqlite :as sq]
            [socratic.sync :as sync]))

(def schema
  ["pragma journal_mode = wal"
   "create table if not exists meta (k text primary key, v text)"
   "create table if not exists cards (id text primary key, subject text not null, kind text not null,
      front text not null, back text not null, refs text not null default '[]', origin text,
      created_at integer not null, updated_at integer not null, suspended integer not null default 0,
      deleted integer not null default 0, seq integer not null)"
   "create index if not exists cards_seq on cards(seq)"
   "create table if not exists review_logs (id text primary key, card text not null, rating integer not null,
      at integer not null, duration_ms integer, device text, seq integer not null)"
   "create index if not exists logs_seq on review_logs(seq)"
   "create index if not exists logs_card on review_logs(card, at)"
   "create table if not exists sessions (id text primary key, subject text not null, focus text not null,
      phase text not null, skills text not null default '[]', claude_session text, title text,
      created_at integer not null, updated_at integer not null)"
   "create table if not exists messages (id text primary key, session text not null, n integer not null,
      role text not null, text text not null, app text, at integer not null)"
   "create index if not exists messages_session on messages(session, n)"
   "create table if not exists params (id integer primary key autoincrement, model text not null,
      w text not null, reviews integer not null, loss_before real, loss_after real, accepted integer not null,
      trained_at integer not null, note text)"])

(defonce ^:private conn (atom nil))
(def ^:private lock (Object.))

(defn open!
  "Open (and create) the store at PATH; nil is in memory."
  [path]
  (locking lock
    (when-let [c @conn] (sq/close! c))
    (let [c (sq/open path)]
      (doseq [s schema] (sq/execute! c s))
      (reset! conn c))))

(defn close! [] (locking lock (when-let [c @conn] (sq/close! c) (reset! conn nil))))

(defn q [query] (locking lock (sq/query @conn query)))
(defn x! [stmt] (locking lock (sq/execute! @conn stmt)))
(defmacro tx [& body] `(locking lock (sq/with-transaction @conn ~@body)))

(defn now [] (System/currentTimeMillis))

(defn- next-seq! []
  (let [v (some-> (q ["select v from meta where k = 'seq'"]) first :v parse-long)
        n (inc (or v 0))]
    (x! ["insert into meta(k, v) values ('seq', ?) on conflict(k) do update set v = excluded.v" (str n)])
    n))

(defn seq-now [] (or (some-> (q ["select v from meta where k = 'seq'"]) first :v parse-long) 0))

(defn meta-get [k] (some-> (q ["select v from meta where k = ?" k]) first :v json/parse-string))
(defn meta-set! [k v] (x! ["insert into meta(k, v) values (?, ?) on conflict(k) do update set v = excluded.v" k (json/generate-string v)]))

;; Cards and logs

(defn- row->card [r]
  {:id (:id r) :subject (:subject r) :kind (:kind r) :front (:front r) :back (:back r)
   :refs (json/parse-string (:refs r)) :origin (some-> (:origin r) (json/parse-string true))
   :created-at (:created_at r) :updated-at (:updated_at r)
   :suspended (= 1 (:suspended r)) :deleted (= 1 (:deleted r))})

(defn- row->log [r]
  {:id (:id r) :card (:card r) :rating (:rating r) :at (:at r) :duration-ms (:duration_ms r) :device (:device r)})

(defn- put-card! [c s]
  (x! ["insert into cards(id, subject, kind, front, back, refs, origin, created_at, updated_at, suspended, deleted, seq)
        values (?,?,?,?,?,?,?,?,?,?,?,?)
        on conflict(id) do update set subject=excluded.subject, kind=excluded.kind, front=excluded.front,
          back=excluded.back, refs=excluded.refs, origin=excluded.origin, updated_at=excluded.updated_at,
          suspended=excluded.suspended, deleted=excluded.deleted, seq=excluded.seq"
       (:id c) (:subject c) (:kind c) (:front c) (:back c) (json/generate-string (vec (:refs c)))
       (some-> (:origin c) json/generate-string) (:created-at c) (:updated-at c)
       (if (:suspended c) 1 0) (if (:deleted c) 1 0) s]))

(defn- put-log! [l s]
  (x! ["insert or ignore into review_logs(id, card, rating, at, duration_ms, device, seq) values (?,?,?,?,?,?,?)"
       (:id l) (:card l) (:rating l) (:at l) (:duration-ms l) (:device l) s]))

(defn- in-clause [n] (str "(" (str/join "," (repeat n "?")) ")"))

(defn- stored-cards [ids]
  (into {}
        (for [chunk (partition-all 500 ids)
              r (q (into [(str "select * from cards where id in " (in-clause (count chunk)))] chunk))]
          [(:id r) (row->card r)])))

(defn- stored-log-ids [ids]
  (into #{}
        (for [chunk (partition-all 500 ids)
              r (q (into [(str "select id from review_logs where id in " (in-clause (count chunk)))] chunk))]
          (:id r))))

(defn apply-batch!
  "Merge a batch {:cards :logs} from a client; returns the merge result."
  [{:keys [cards logs] :as batch}]
  (tx
   (let [card-ids (distinct (keep #(when (and (map? %) (string? (:id %))) (:id %)) cards))
         log-ids (distinct (keep #(when (and (map? %) (string? (:id %))) (:id %)) logs))
         m (sync/merge-batch {:stored-cards (stored-cards card-ids)
                              :stored-log-ids (stored-log-ids log-ids)}
                             batch)]
     (doseq [c (:cards m)] (put-card! c (next-seq!)))
     (doseq [l (:logs m)] (put-log! l (next-seq!)))
     m)))

(defn changes-since
  "Cards and logs written after seq CURSOR, and the new cursor."
  [cursor]
  (tx
   {:cards (mapv row->card (q ["select * from cards where seq > ? order by seq" cursor]))
    :logs (mapv row->log (q ["select * from review_logs where seq > ? order by seq" cursor]))
    :cursor (seq-now)}))

(defn all-logs [] (mapv row->log (q ["select * from review_logs order by card, at"])))
(defn review-count [] (:n (first (q ["select count(*) as n from review_logs"]))))
(defn card [id] (some-> (q ["select * from cards where id = ?" id]) first row->card))

;; Sessions and messages

(defn- row->session [r]
  {:id (:id r) :subject (:subject r) :focus (json/parse-string (:focus r) true) :phase (:phase r)
   :skills (json/parse-string (:skills r) true) :claude-session (:claude_session r) :title (:title r)
   :created-at (:created_at r) :updated-at (:updated_at r)})

(defn create-session! [{:keys [id subject focus title]}]
  (let [t (now)]
    (x! ["insert into sessions(id, subject, focus, phase, skills, title, created_at, updated_at) values (?,?,?,?,?,?,?,?)"
         id subject (json/generate-string focus) "diagnostic" "[]" title t t])
    id))

(defn session [id] (some-> (q ["select * from sessions where id = ?" id]) first row->session))
(defn sessions [subject] (mapv row->session (q ["select * from sessions where subject = ? order by updated_at desc" subject])))

(defn update-session! [id {:keys [phase skills claude-session]}]
  (let [s (session id)]
    (x! ["update sessions set phase = ?, skills = ?, claude_session = ?, updated_at = ? where id = ?"
         (or phase (:phase s)) (json/generate-string (or skills (:skills s)))
         (or claude-session (:claude-session s)) (now) id])))

(defn add-message! [{:keys [id session role text app]}]
  (let [n (inc (or (:n (first (q ["select max(n) as n from messages where session = ?" session]))) 0))]
    (x! ["insert into messages(id, session, n, role, text, app, at) values (?,?,?,?,?,?,?)"
         id session n role text (some-> app json/generate-string) (now)])
    n))

(defn messages [session]
  (mapv (fn [r] {:id (:id r) :n (:n r) :role (:role r) :text (:text r)
                 :app (some-> (:app r) (json/parse-string true)) :at (:at r)})
        (q ["select * from messages where session = ? order by n" session])))

;; Parameters

(defn add-params! [{:keys [model w reviews loss-before loss-after accepted note]}]
  (x! ["insert into params(model, w, reviews, loss_before, loss_after, accepted, trained_at, note) values (?,?,?,?,?,?,?,?)"
       model (json/generate-string w) reviews loss-before loss-after (if accepted 1 0) (now) note]))

(defn- row->params [r]
  {:model (:model r) :w (json/parse-string (:w r)) :reviews (:reviews r) :loss-before (:loss_before r)
   :loss-after (:loss_after r) :accepted (= 1 (:accepted r)) :trained-at (:trained_at r) :note (:note r)})

(defn params-history [] (mapv row->params (q ["select * from params order by id desc limit 50"])))

(defn current-params
  "The newest accepted parameters for MODEL, or nil for the defaults."
  [model]
  (some-> (q ["select * from params where model = ? and accepted = 1 order by id desc limit 1" model]) first row->params))
