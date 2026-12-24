(ns brain.chrome-test
  (:require [babashka.fs :as fs]
            [brain.chrome :as chrome]
            [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]))

(def fixture "test/brain/fixtures/chrome.json")

(deftest parses-saves
  (let [saves (chrome/saves (json/parse-string (slurp fixture) true))
        by-title (into {} (map (juxt :title identity)) saves)]
    (is (= 5 (count saves)) "the bookmarklet is skipped")
    (is (= "chrome-mobile" (:source (by-title "From phone"))))
    (is (= "chrome" (:source (by-title "Babashka"))))
    (is (= "Clojure Stuff/deep" (:folder (by-title "Deep"))))
    (is (= ["clojure-stuff" "deep"] (:tags (by-title "Deep"))))
    (is (nil? (:saved-at (by-title "Deep"))) "a zero date is unknown")
    (is (= 1655526400 (:saved-at (by-title "Babashka"))))
    (is (= (:norm-url (by-title "Babashka")) (:norm-url (by-title "Babashka again"))))))

(deftest import-dedupes-and-replays
  (with-db
    (let [r (chrome/import! fixture)]
      (is (= 5 (:read r)))
      (is (= 4 (:items r)))
      (is (= 5 (:saves r)))
      (is (fs/exists? (:snapshot r)))
      (is (= (slurp fixture) (slurp (:snapshot r)))))
    (let [r (chrome/import! fixture)]
      (is (= 0 (:new-items r)))
      (is (= 0 (:new-saves r))))
    (is (= 1 (count (fs/list-dir (fs/path (fs/parent db/*db*) "raw" "chrome")))))
    (is (= [{:title "It's a 'quoted' title"}]
           (db/query "SELECT title FROM items WHERE norm_url = 'https://example.com/quote'")))))
