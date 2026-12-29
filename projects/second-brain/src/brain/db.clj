(ns brain.db
  "The store: one SQLite file, driven through the sqlite3 command.
  An item is one normalized URL; a save is one time a source held it."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:dynamic *db* (or (System/getenv "BRAIN_DB") "data/brain.db"))

(def schema
  "PRAGMA journal_mode=WAL;
CREATE TABLE IF NOT EXISTS items (
  id INTEGER PRIMARY KEY,
  norm_url TEXT NOT NULL UNIQUE,
  url TEXT NOT NULL,
  title TEXT,
  site TEXT,
  kind TEXT,
  status TEXT NOT NULL DEFAULT 'inbox',
  summary TEXT,
  body TEXT,
  added_at INTEGER,
  fetched_at INTEGER,
  fetch_status TEXT,
  description TEXT,
  summarized_at INTEGER,
  meta_json TEXT,
  retry_count INTEGER,
  retry_after INTEGER
);
CREATE TABLE IF NOT EXISTS saves (
  id INTEGER PRIMARY KEY,
  item_id INTEGER NOT NULL REFERENCES items(id),
  source TEXT NOT NULL,
  folder TEXT NOT NULL DEFAULT '',
  title TEXT,
  saved_at INTEGER,
  UNIQUE (item_id, source, folder)
);
CREATE TABLE IF NOT EXISTS tags (
  item_id INTEGER NOT NULL REFERENCES items(id),
  tag TEXT NOT NULL,
  origin TEXT NOT NULL DEFAULT 'folder',
  PRIMARY KEY (item_id, tag)
);
CREATE TABLE IF NOT EXISTS item_links (
  from_item_id INTEGER NOT NULL REFERENCES items(id),
  to_item_id INTEGER NOT NULL REFERENCES items(id),
  relation TEXT NOT NULL DEFAULT 'links',
  PRIMARY KEY (from_item_id, to_item_id, relation)
);
CREATE TABLE IF NOT EXISTS proposals (
  id INTEGER PRIMARY KEY,
  slug TEXT NOT NULL UNIQUE,
  kind TEXT NOT NULL,
  title TEXT NOT NULL,
  rationale TEXT NOT NULL,
  target_project TEXT,
  source_item_ids TEXT,
  status TEXT NOT NULL DEFAULT 'new',
  varv_thread TEXT,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS tags_tag ON tags(tag);
CREATE INDEX IF NOT EXISTS items_added ON items(added_at);
CREATE VIRTUAL TABLE IF NOT EXISTS items_fts USING fts5(
  title, tags, summary, url, body, tokenize='unicode61 remove_diacritics 2');
")

(defn lit [x]
  (cond (nil? x) "NULL"
        (number? x) (str x)
        :else (str "'" (str/replace (str/replace (str x) "\u0000" "") "'" "''") "'")))

(defn exec!
  "Run the SQL script, which may hold many statements."
  [sql]
  (let [r @(p/process {:in sql :out :string :err :string} "sqlite3" "-bail" *db*)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "sqlite3: " (:err r)) {:sql (subs sql 0 (min 400 (count sql)))})))
    (:out r)))

(defn query
  "Rows of one SELECT, as maps with keyword keys."
  [sql]
  (let [r @(p/process {:in sql :out :string :err :string} "sqlite3" "-bail" "-json" *db*)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "sqlite3: " (:err r)) {:sql sql})))
    (if (str/blank? (:out r)) [] (json/parse-string (:out r) true))))

(def added-columns
  [["items" "fetch_status" "TEXT"]
   ["items" "description" "TEXT"]
   ["items" "summarized_at" "INTEGER"]
   ["items" "meta_json" "TEXT"]
   ["items" "retry_count" "INTEGER"]
   ["items" "retry_after" "INTEGER"]])

(defn init! []
  (when-let [dir (fs/parent *db*)] (fs/create-dirs dir))
  (exec! schema)
  (let [tables (group-by first added-columns)]
    (doseq [[table cols] tables
            :let [have (set (map :name (query (str "PRAGMA table_info(" table ")"))))
                  missing (remove #(have (second %)) cols)]
            :when (seq missing)]
      (exec! (str/join ";\n" (map (fn [[t col typ]] (str "ALTER TABLE " t " ADD COLUMN " col " " typ)) missing))))))

(defn snapshot!
  "Copy the file at PATH into the raw directory of SOURCE, named by its
  content hash, and return the copy. Imports parse the copy, so the db can
  be rebuilt from data/raw."
  [source path ext]
  (let [bytes (fs/read-all-bytes path)
        sha (apply str (map #(format "%02x" %)
                            (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)))
        dir (fs/path (or (fs/parent *db*) ".") "raw" source)
        dest (fs/path dir (str (subs sha 0 16) ext))]
    (fs/create-dirs dir)
    (when-not (fs/exists? dest) (fs/write-bytes dest bytes))
    (str dest)))

(def ^:private index-items-sql
  "INSERT INTO items_fts (rowid, title, tags, summary, url, body)
SELECT i.id, i.title,
       (SELECT group_concat(tag, ' ') FROM tags t WHERE t.item_id = i.id),
       coalesce(i.summary, i.description), i.url, i.body
FROM items i")

(defn reindex! []
  (exec! (str "BEGIN;\nDELETE FROM items_fts;\n" index-items-sql ";\nCOMMIT;\n")))

(defn- reindex-sql [ids]
  (str "DELETE FROM items_fts WHERE rowid IN (" ids ");\n"
       index-items-sql " WHERE i.id IN (" ids ");\n"))

(defn reindex-items!
  "Refresh the index rows of the items IDS. Given SQL, the writes that changed
  them, run it in the same transaction, so a crash cannot leave the index behind."
  ([ids] (reindex-items! ids ""))
  ([ids sql]
   (exec! (str "BEGIN;\n" sql (reindex-sql (str/join ", " (map lit ids))) "COMMIT;\n"))))

(defn now [] (quot (System/currentTimeMillis) 1000))

(defn- id-list [ids] (str/join ", " (map lit ids)))

(defn known-ids
  "The IDS that name an item, as a set."
  [ids]
  (into #{} (map :id) (when (seq ids) (query (str "SELECT id FROM items WHERE id IN (" (id-list ids) ")")))))

(def ^:private meta-object
  "CASE WHEN json_valid(meta_json) THEN meta_json ELSE '{}' END")

(defn- summary-sql [{:keys [id summary tags actionability related_projects]}]
  (let [judged (cond-> {}
                 actionability (assoc :actionability actionability)
                 (seq related_projects) (assoc :related_projects related_projects))]
    (str "UPDATE items SET summary = " (lit summary) ", summarized_at = " (now)
         (when (seq judged)
           (str ", meta_json = json_patch(" meta-object ", " (lit (json/generate-string judged)) ")"))
         " WHERE id = " (lit id) ";\n"
         (str/join (for [t tags]
                     (str "INSERT OR IGNORE INTO tags (item_id, tag, origin) VALUES (" (lit id) ", " (lit t) ", 'model');\n"))))))

(defn apply-summaries!
  "Store well-formed summary RECORDS, each {:id :summary :tags} with an optional
  :actionability and :related_projects, in one transaction with their index
  rows. A record for an item that does not exist is skipped. Returns counts."
  [records]
  (let [known (known-ids (map :id records))
        found (filter (comp known :id) records)]
    (when (seq found)
      (reindex-items! (distinct (map :id found)) (str/join (map summary-sql found))))
    {:applied (count found) :skipped (- (count records) (count found))}))

(def statuses #{"new" "saved" "dismissed" "promoted"})
(def active #{"new" "saved"})

(defn upsert-proposals!
  "Store PROPOSALS by slug. A proposal made again takes the new wording and
  sources, but its status and thread are the person's and stay as they are."
  [proposals]
  (let [t (now)]
    (exec! (str "BEGIN;\n"
                (str/join
                 (for [{:keys [slug kind title rationale target_project source_item_ids]} proposals]
                   (str "INSERT INTO proposals (slug, kind, title, rationale, target_project, source_item_ids, created_at, updated_at) VALUES ("
                        (str/join ", " (map lit [slug kind title rationale target_project
                                                 (json/generate-string source_item_ids) t t]))
                        ") ON CONFLICT (slug) DO UPDATE SET kind = excluded.kind, title = excluded.title,"
                        " rationale = excluded.rationale, target_project = excluded.target_project,"
                        " source_item_ids = excluded.source_item_ids, updated_at = excluded.updated_at;\n")))
                "COMMIT;\n"))))

(defn proposals
  "The proposals whose status is in STATUSES, newest first, each with
  :source_items, the {:id :title :url} of the saves it came from."
  [statuses]
  (let [rows (map #(update % :source_item_ids json/parse-string)
                  (query (str "SELECT * FROM proposals WHERE status IN (" (id-list statuses) ") ORDER BY created_at DESC, id DESC")))
        ids (distinct (mapcat :source_item_ids rows))
        items (when (seq ids)
                (into {} (map (juxt :id identity))
                      (query (str "SELECT id, title, url FROM items WHERE id IN (" (id-list ids) ")"))))]
    (mapv #(assoc % :source_items (vec (keep items (:source_item_ids %)))) rows)))

(defn set-proposal-status!
  "Set the status of proposal ID, and its thread when VARV-THREAD is given.
  True when there is such a proposal."
  ([id status] (set-proposal-status! id status nil))
  ([id status varv-thread]
   (= [{:n 1}]
      (query (str "UPDATE proposals SET status = " (lit status) ", updated_at = " (now)
                  (when varv-thread (str ", varv_thread = " (lit varv-thread)))
                  " WHERE id = " (lit id) ";\nSELECT changes() AS n;")))))

(defn- item-id-sql [norm-url]
  (str "(SELECT id FROM items WHERE norm_url = " (lit norm-url) ")"))

(def ^:private preserve-judged-meta-sql
  (str "CASE WHEN excluded.meta_json IS NULL THEN items.meta_json"
       " WHEN json_valid(items.meta_json) THEN json_patch(excluded.meta_json, json_object("
       "'actionability', json_extract(items.meta_json, '$.actionability'),"
       " 'related_projects', json(json_extract(items.meta_json, '$.related_projects'))))"
       " ELSE excluded.meta_json END"))

(defn save-sql
  "Statements that record one save. SAVE has :norm-url :url :title :site :kind
  :source :folder :saved-at (epoch seconds), :tags and, when the source carries
  the text itself (a post), :body. :replace-body? says the source keeps that
  text current (a README), so it replaces what an earlier save or fetch left.
  Optional: :description, :meta-json (a JSON string) and :tag-origin."
  [{:keys [norm-url url title site kind source folder saved-at tags body
           replace-body? description meta-json tag-origin]
    :or {tag-origin "folder"}}]
  (let [item (item-id-sql norm-url)
        folder (or folder "")]
    (str
     "INSERT INTO items (norm_url, url, title, site, kind, added_at, body, description, meta_json) VALUES ("
     (str/join ", " (map lit [norm-url url title site kind saved-at body description meta-json]))
     ") ON CONFLICT (norm_url) DO UPDATE SET"
     " title = coalesce(nullif(items.title, ''), excluded.title),"
     (if replace-body?
       " body = coalesce(excluded.body, items.body),"
       " body = coalesce(items.body, excluded.body),")
     " description = coalesce(excluded.description, items.description),"
     " meta_json = " preserve-judged-meta-sql ","
     " added_at = min(coalesce(items.added_at, excluded.added_at), coalesce(excluded.added_at, items.added_at));\n"
     "INSERT INTO saves (item_id, source, folder, title, saved_at) VALUES ("
     item ", " (str/join ", " (map lit [source folder title saved-at]))
     ") ON CONFLICT (item_id, source, folder) DO UPDATE SET"
     " title = excluded.title, saved_at = excluded.saved_at;\n"
     (str/join (for [t (distinct tags)]
                 (str "INSERT OR IGNORE INTO tags (item_id, tag, origin) VALUES ("
                      item ", " (lit t) ", " (lit tag-origin) ");\n"))))))

(defn record-saves!
  "Record SAVES in one transaction and incrementally refresh only the touched
  items' FTS5 rows (avoiding O(N_total) full FTS5 rebuilds on batch saves).
  Returns counts."
  [saves]
  (init!)
  (let [before (first (query "SELECT (SELECT count(*) FROM items) AS items, (SELECT count(*) FROM saves) AS saves"))]
    (when (seq saves)
      (let [urls (vec (distinct (keep :norm-url saves)))
            reindex-part (str/join
                          (for [chunk (partition-all 400 urls)]
                            (reindex-sql (str "SELECT id FROM items WHERE norm_url IN ("
                                              (str/join ", " (map lit chunk)) ")"))))]
        (exec! (str "BEGIN;\n" (str/join (map save-sql saves)) reindex-part "COMMIT;\n"))))
    (let [after (first (query "SELECT (SELECT count(*) FROM items) AS items, (SELECT count(*) FROM saves) AS saves"))]
      {:items (:items after) :saves (:saves after)
       :new-items (- (:items after) (:items before))
       :new-saves (- (:saves after) (:saves before))})))
