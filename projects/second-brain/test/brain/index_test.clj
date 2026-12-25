(ns brain.index-test
  "The full-text index holds exactly what the items and tags say after every
  write, though only the written items are indexed again."
  (:require [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.props :as props]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def gen-text (gen/elements [nil "" "plain" "it's; COMMIT;" "caf\u00e9 \u7b14\u8bb0" "two\nlines"]))

(def gen-save
  (gen/let [n (gen/choose 0 5)
            save (gen/hash-map :title gen-text :body gen-text :description gen-text
                               :replace-body? gen/boolean
                               :tags (gen/vector (gen/elements ["clj" "a'b" "\u00e5"]) 0 3))]
    (merge save {:norm-url (str "https://e.com/" n) :url (str "https://e.com/" n) :site "e.com"
                 :kind "page" :source "chrome" :saved-at n})))

(def command-gens
  {:save (gen/tuple (gen/return :save) gen-save)
   :import (gen/tuple (gen/return :import) (gen/vector gen-save 0 6))
   ;; Ids up to 8 when at most 6 exist: refreshing an absent item must add no row.
   :update (gen/tuple (gen/return :update) (gen/vector (gen/choose 1 8) 0 3) gen-text)})

(def gen-commands
  (gen/let [active (gen/not-empty (gen/set (gen/elements (keys command-gens))))
            n (gen/elements [1 3 8 15])]
    (gen/vector (gen/one-of (mapv command-gens (sort active))) 1 n)))

(defn- run! [[op a b]]
  (case op
    :save (db/record-saves! [a])
    :import (db/record-saves! a)
    :update (do (when (> (count a) 1) (props/reached! :several-updated))
                (db/reindex-items! a (apply str (for [id a] (str "UPDATE items SET summary = " (db/lit b)
                                                                 ", body = " (db/lit b) " WHERE id = " id ";"))))))
  (props/reached! op))

(defn- expected []
  (let [tags (group-by :item_id (db/query "SELECT item_id, tag FROM tags"))]
    (set (for [{:keys [id title summary description url body]} (db/query "SELECT * FROM items")]
           [id title (set (map :tag (tags id))) (if (nil? summary) description summary) url body]))))

(defn- indexed []
  (let [tags (group-by :rowid (db/query "SELECT f.rowid, t.tag FROM items_fts f JOIN tags t ON t.item_id = f.rowid AND ' ' || f.tags || ' ' LIKE '% ' || t.tag || ' %'"))
        rows (db/query "SELECT rowid, * FROM items_fts")]
    (when (= (count rows) (count (distinct (map :rowid rows))))
      (set (for [{:keys [rowid title summary url body] :as row} rows]
             [rowid title (if (:tags row) (set (map :tag (tags rowid))) #{}) summary url body])))))

(deftest index-follows-every-write
  (is (props/check
       "the index equals the items after every write" 30 [:save :import :update :several-updated]
       (prop/for-all [commands gen-commands]
         (with-db
           (db/init!)
           (every? (fn [command]
                     (run! command)
                     (db/exec! "INSERT INTO items_fts (items_fts) VALUES ('integrity-check');")
                     (= (expected) (indexed)))
                   commands))))))
