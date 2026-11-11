(ns brain.x-test
  (:require [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.x :as x]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest snowflake
  (is (= 1666928951 (x/snowflake-time "1585841080431321088")))
  (is (nil? (x/snowflake-time "20")) "early ids carry no time")
  (is (nil? (x/snowflake-time nil))))

(deftest likes
  (let [[a b :as saves] (x/like-saves (slurp "test/brain/fixtures/like.js"))]
    (is (= 2 (count saves)))
    (is (= "https://x.com/i/status/1585841080431321088" (:norm-url a)))
    (is (= "the bird is freed" (:title a) (:body a)))
    (is (= 1666928951 (:saved-at a)))
    (is (= "x-like" (:source a)))
    (is (= "post" (:title b)) "a like without text still imports")))

(deftest export
  (let [[a b :as saves] (x/export-saves (json/parse-string (slurp "test/brain/fixtures/x-bookmarks.json") true))]
    (is (= 2 (count saves)) "a post without a numeric id is dropped")
    (is (= "@elonmusk: the bird is freed" (:title a)))
    (is (= "https://x.com/elonmusk/status/1585841080431321088" (:url a)))
    (is (= 1666928951 (:saved-at a)))
    (is (<= (count (:title b)) 130))
    (is (str/ends-with? (:body b) "https://t.co/abc"))))

(deftest like-and-bookmark-are-one-item
  (with-db
    (x/import-likes! "test/brain/fixtures/like.js")
    (let [r (x/import-export! "test/brain/fixtures/x-bookmarks.json")]
      (is (= 3 (:items r)))
      (is (= 4 (:saves r))))
    (is (= [{:sources "x-bookmark,x-like"}]
           (db/query "SELECT group_concat(source) AS sources FROM (SELECT source FROM saves WHERE item_id = (SELECT id FROM items WHERE norm_url = 'https://x.com/i/status/1585841080431321088') ORDER BY source)")))
    (is (= 1 (count (db/query "SELECT rowid FROM items_fts WHERE items_fts MATCH 'freed'"))) "post text is searchable")))
