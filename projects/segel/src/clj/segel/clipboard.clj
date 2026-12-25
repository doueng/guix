(ns segel.clipboard
  "In-process SQLite FTS5 clipboard history (replaces cliphist + clipboard-history watch).
  Backed by snabb's statically compiled SQLite 3.53 with FTS5."
  (:require [clojure.string :as str]
            [segel.core :as core]))

(def max-items 500)
(def max-bytes (* 1024 1024))

(def secret-class-re
  #"1password|bitwarden|keepass|enpass|proton.?pass|passwordsafe|org\.gnome\.world\.secrets|seahorse|pinentry|gcr-prompter|polkit")

(def secret-title-re
  #"1password|bitwarden|keepassxc|proton pass|password manager")

(defn secret-window?
  "True when the focused window looks like a password manager or secret prompt."
  [win]
  (boolean (and (map? win)
                (or (re-find secret-class-re (str/lower-case (str (:class win))))
                    (re-find secret-title-re (str/lower-case (str (:title win))))))))

(def ^:private schema-sql
  "CREATE TABLE IF NOT EXISTS clipboard (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     ts INTEGER NOT NULL,
     content TEXT NOT NULL UNIQUE
   );
   CREATE VIRTUAL TABLE IF NOT EXISTS clipboard_fts USING fts5(
     content,
     content='clipboard',
     content_rowid='id'
   );
   CREATE TABLE IF NOT EXISTS keylog (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     ts INTEGER NOT NULL,
     kind TEXT NOT NULL,
     keys TEXT NOT NULL,
     effect TEXT NOT NULL
   );")

(defn init! [db-path]
  (when (core/db-open! db-path)
    (core/db-exec! schema-sql)))

(defn- rebuild-fts! []
  (core/db-exec! "INSERT INTO clipboard_fts(clipboard_fts) VALUES('rebuild')"))

(defn record!
  "Store a clipboard entry (deduplicated, newest first, capped at max-bytes)
  and update the FTS5 index. Returns true if stored."
  [text]
  (if (and (string? text)
           (not (str/blank? text))
           (<= (alength (.getBytes text "UTF-8")) max-bytes))
    (let [now (quot (System/currentTimeMillis) 1000)]
      (core/db-exec! "DELETE FROM clipboard WHERE content = ?" [text])
      (core/db-exec! "INSERT INTO clipboard (ts, content) VALUES (?, ?)" [now text])
      (core/db-exec! "DELETE FROM clipboard WHERE id NOT IN (SELECT id FROM clipboard ORDER BY id DESC LIMIT ?)" [max-items])
      (rebuild-fts!)
      true)
    false))

(defn handle-copy!
  "Record TEXT from the Wayland selection unless FOCUSED-WIN is a secret window."
  [text focused-win]
  (if (secret-window? focused-win)
    false
    (record! text)))

(defn forget-latest!
  "Forget the newest clipboard entry (called when a client clears the selection)."
  []
  (core/db-exec! "DELETE FROM clipboard WHERE id = (SELECT id FROM clipboard ORDER BY id DESC LIMIT 1)")
  (rebuild-fts!))

(defn wipe!
  "Clear the entire clipboard history."
  []
  (core/db-exec! "DELETE FROM clipboard")
  (rebuild-fts!))

(defn search
  "Full-text search clipboard history using SQLite FTS5, or latest 50 when query is blank."
  [query]
  (let [rows (if (str/blank? query)
               (core/db-query "SELECT id, content FROM clipboard ORDER BY id DESC LIMIT 50")
               (let [q (str "\"" (str/replace query "\"" "\"\"") "\"*")]
                 (or (seq (core/db-query
                           "SELECT c.id, c.content FROM clipboard_fts f JOIN clipboard c ON c.id = f.rowid WHERE clipboard_fts MATCH ? ORDER BY c.id DESC LIMIT 50"
                           [q]))
                     (core/db-query
                      "SELECT id, content FROM clipboard WHERE content LIKE ? ORDER BY id DESC LIMIT 50"
                      [(str "%" query "%")]))))]
    (mapv (fn [[id content]]
            {:id id
             :label (-> (str/replace content #"\s+" " ")
                        (as-> s (if (> (count s) 96) (str (subs s 0 93) "...") s)))
             :value content
             :source "clip"})
          rows)))

(defn log-key!
  "Zero-fork in-process keylog insert (replaces spawning ~/.local/bin/keylog on every chord)."
  [kind keys-str effect]
  (let [now (quot (System/currentTimeMillis) 1000)]
    (core/db-exec! "INSERT INTO keylog (ts, kind, keys, effect) VALUES (?, ?, ?, ?)"
                   [now (name kind) (or keys-str "") (or effect "")])))
