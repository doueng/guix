(ns brain.web-test
  (:require [brain.chrome :as chrome]
            [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.web :as web]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- get-page [uri & [qs]]
  (web/handler {:request-method :get :uri uri :query-string qs}))

(deftest fts-query
  (is (= "\"emacs\" \"org\"*" (web/fts-query "emacs org")))
  (is (= "\"a\" \"OR\" \"b\"*" (web/fts-query "a\" OR (b*")) "operators become plain words")
  (is (nil? (web/fts-query "  ")))
  (is (nil? (web/fts-query nil))))

(deftest pages
  (with-db
    (chrome/import! "test/brain/fixtures/chrome.json")
    (let [r (get-page "/")]
      (is (= 200 (:status r)))
      (is (str/includes? (:body r) "From phone"))
      (is (str/includes? (:body r) "It&apos;s a &apos;quoted&apos; title") "titles are escaped"))
    (let [r (get-page "/" "q=baba")]
      (is (str/includes? (:body r) "Babashka") "prefix search")
      (is (not (str/includes? (:body r) "From phone"))))
    (let [r (get-page "/" "q=clojure")]
      (is (str/includes? (:body r) "Deep") "folder tags are searched"))
    (let [r (get-page "/" "source=chrome-mobile")]
      (is (str/includes? (:body r) "From phone"))
      (is (not (str/includes? (:body r) "Babashka</a>"))))
    (let [r (get-page "/" "tag=deep")]
      (is (str/includes? (:body r) ">Deep</a>"))
      (is (not (str/includes? (:body r) "From phone"))))
    (is (= 200 (:status (get-page "/" "q=%27%29%3B+DROP+TABLE+items%3B--"))) "hostile input is only words")
    (is (= 200 (:status (get-page "/" "tag=x%27+OR+1%3D1"))))
    (is (str/includes? (:body (get-page "/topics")) "clojure-stuff"))
    (is (= 200 (:status (get-page "/item/1"))))
    (db/exec! "UPDATE items SET fetch_status = 'dead', description = 'Fetched words' WHERE id = 1")
    (let [body (:body (get-page "/item/1"))]
      (is (str/includes? body "https://web.archive.org/web/https://") "a dead link offers the archive")
      (is (str/includes? body "Fetched words")))
    (is (= 404 (:status (get-page "/item/999"))))
    (is (= 404 (:status (get-page "/nope"))))
    (is (= 405 (:status (web/handler {:request-method :post :uri "/"}))))))
