(ns brain.html-test
  (:require [brain.db-test :refer [with-db]]
            [brain.html :as html]
            [clojure.test :refer [deftest is]]))

(def fixture "test/brain/fixtures/bookmarks.html")

(deftest parses-folders
  (let [saves (html/saves "safari" (slurp fixture))
        by-title (into {} (map (juxt :title identity)) saves)]
    (is (= 5 (count saves)) "the bookmarklet is skipped")
    (is (= "Favorites" (:folder (by-title "Fav & more"))))
    (is (= "https://example.com/fav" (:norm-url (by-title "Fav & more"))))
    (is (= 1600000001 (:saved-at (by-title "Fav & more"))))
    (is (= "Favorites/Nested Folder" (:folder (by-title "Nested"))))
    (is (= "Favorites" (:folder (by-title "After nested"))) "a closed folder is left")
    (is (= "" (:folder (by-title "Top level"))))
    (is (= ["reading-list"] (:tags (by-title "Read later"))))
    (is (every? #(= "safari" (:source %)) saves))))

(deftest entities
  (is (= "smile \uD83D\uDE00 'q' &#99999999;" (html/unescape "smile &#128512; &#x27;q&#39; &#99999999;")))
  (is (= 1 (count (html/saves "safari" "<A HREF=\"https://b.com\">smile &#128512;</A>")))))

(deftest imports
  (with-db
    (let [r (html/import! "safari" fixture)]
      (is (= 5 (:items r)))
      (is (= 0 (:new-items (html/import! "safari" fixture)))))))
