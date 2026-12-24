(ns brain.db-test
  (:require [babashka.fs :as fs]
            [brain.db :as db]
            [clojure.test :refer [deftest is]]))

(defmacro with-db
  "Run BODY against a fresh database in a temporary directory."
  [& body]
  `(let [dir# (fs/create-temp-dir {:prefix "brain-test"})]
     (try (binding [db/*db* (str (fs/path dir# "data" "brain.db"))] ~@body)
          (finally (fs/delete-tree dir#)))))

(defn- save [m]
  (merge {:norm-url "https://example.com/a" :url "https://example.com/a" :title "A"
          :site "example.com" :kind "page" :source "chrome" :folder "" :saved-at 100 :tags []}
         m))

(deftest literals
  (is (= "NULL" (db/lit nil)))
  (is (= "7" (db/lit 7)))
  (is (= "'it''s'" (db/lit "it's"))))

(deftest one-item-many-saves
  (with-db
    (let [r (db/record-saves! [(save {})
                               (save {:source "x-like" :saved-at 50 :title "Other title"})
                               (save {:folder "clj" :tags ["clj"]})])]
      (is (= {:items 1 :saves 3 :new-items 1 :new-saves 3} r)))
    (let [[item] (db/query "SELECT * FROM items")]
      (is (= "A" (:title item)))
      (is (= 50 (:added_at item)) "the earliest save dates the item")
      (is (= "inbox" (:status item))))))

(deftest replay-changes-nothing
  (with-db
    (let [saves [(save {}) (save {:norm-url "https://example.com/b" :url "https://example.com/b" :title "B"})]]
      (db/record-saves! saves)
      (is (= {:items 2 :saves 2 :new-items 0 :new-saves 0} (db/record-saves! saves))))))

(deftest full-text
  (with-db
    (db/record-saves! [(save {:title "Zettelkasten's method" :tags ["notes"]})
                       (save {:norm-url "https://example.com/b" :url "https://example.com/b" :title "Other"})])
    (is (= 1 (count (db/query "SELECT rowid FROM items_fts WHERE items_fts MATCH 'zettelkasten'"))))
    (is (= 1 (count (db/query "SELECT rowid FROM items_fts WHERE items_fts MATCH 'tags:notes'"))))))
