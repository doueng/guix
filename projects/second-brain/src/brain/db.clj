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
  fetched_at INTEGER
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
CREATE INDEX IF NOT EXISTS tags_tag ON tags(tag);
CREATE INDEX IF NOT EXISTS items_added ON items(added_at);
CREATE VIRTUAL TABLE IF NOT EXISTS items_fts USING fts5(
  title, tags, summary, url, body, tokenize='unicode61 remove_diacritics 2');
")

(defn lit
  "X as an SQL literal."
  [x]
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
  "Columns added after the first schema, as [table column type]."
  [["items" "fetch_status" "TEXT"]
   ["items" "description" "TEXT"]
   ["items" "summarized_at" "INTEGER"]
   ["items" "meta_json" "TEXT"]
   ["items" "retry_count" "INTEGER"]
   ["items" "retry_after" "INTEGER"]])

(defn init! []
  (when-let [dir (fs/parent *db*)] (fs/create-dirs dir))
  (exec! schema)
  (doseq [[table column type] added-columns
          :when (not-any? #(= column (:name %)) (query (str "PRAGMA table_info(" table ")")))]
    (exec! (str "ALTER TABLE " table " ADD COLUMN " column " " type))))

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

(defn reindex!
  "Rebuild the full-text index from the items and tags."
  []
  (exec! (str "BEGIN;\nDELETE FROM items_fts;\n" index-items-sql ";\nCOMMIT;\n")))

(defn- reindex-sql
  "Statements that refresh the index rows of the items in IDS, an SQL list or subquery."
  [ids]
  (str "DELETE FROM items_fts WHERE rowid IN (" ids ");\n"
       index-items-sql " WHERE i.id IN (" ids ");\n"))

(defn reindex-items!
  "Refresh the index rows of the items IDS. Given SQL, the writes that changed
  them, run it in the same transaction, so a crash cannot leave the index behind."
  ([ids] (reindex-items! ids ""))
  ([ids sql]
   (exec! (str "BEGIN;\n" sql (reindex-sql (str/join ", " (map lit ids))) "COMMIT;\n"))))

(defn- item-id-sql [norm-url]
  (str "(SELECT id FROM items WHERE norm_url = " (lit norm-url) ")"))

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
     " meta_json = coalesce(excluded.meta_json, items.meta_json),"
     " added_at = min(coalesce(items.added_at, excluded.added_at), coalesce(excluded.added_at, items.added_at));\n"
     "INSERT INTO saves (item_id, source, folder, title, saved_at) VALUES ("
     item ", " (str/join ", " (map lit [source folder title saved-at]))
     ") ON CONFLICT (item_id, source, folder) DO UPDATE SET"
     " title = excluded.title, saved_at = excluded.saved_at;\n"
     (str/join (for [t (distinct tags)]
                 (str "INSERT OR IGNORE INTO tags (item_id, tag, origin) VALUES ("
                      item ", " (lit t) ", " (lit tag-origin) ");\n"))))))

(defn record-saves!
  "Record SAVES in one transaction and refresh the index: one row for a single
  save, all of it for an import. Returns counts."
  [saves]
  (init!)
  (let [before (first (query "SELECT (SELECT count(*) FROM items) AS items, (SELECT count(*) FROM saves) AS saves"))]
    (if (= 1 (count saves))
      (exec! (str "BEGIN;\n" (save-sql (first saves)) (reindex-sql (item-id-sql (:norm-url (first saves)))) "COMMIT;\n"))
      (do (exec! (str "BEGIN;\n" (str/join (map save-sql saves)) "COMMIT;\n"))
          (reindex!)))
    (let [after (first (query "SELECT (SELECT count(*) FROM items) AS items, (SELECT count(*) FROM saves) AS saves"))]
      {:items (:items after) :saves (:saves after)
       :new-items (- (:items after) (:items before))
       :new-saves (- (:saves after) (:saves before))})))
