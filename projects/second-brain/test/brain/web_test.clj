(ns brain.web-test
  (:require [brain.chrome :as chrome]
            [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.web :as web]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- get-page [uri & [qs]]
  (web/handler {:request-method :get :uri uri :query-string qs :headers {"host" "127.0.0.1:8790"}}))

(deftest fts-query
  (is (= "\"emacs\" \"org\"*" (web/fts-query "emacs org")))
  (is (= "\"a\" \"OR\" \"b\"*" (web/fts-query "a\" OR (b*")) "operators become plain words")
  (is (nil? (web/fts-query "  ")))
  (is (nil? (web/fts-query nil))))

(defn- post-form [body & [headers]]
  (web/handler {:request-method :post :uri "/save" :headers (merge {"host" "brain.tail1.ts.net"} headers)
                :body (java.io.ByteArrayInputStream. (.getBytes body))}))

(deftest capture
  (with-db
    (db/init!)
    (let [r (post-form "url=https%3A%2F%2Fexample.com%2Fnew%3Futm_source%3Dx&title=New+thing")]
      (is (= 303 (:status r)))
      (is (= "/item/1" (get-in r [:headers "Location"]))))
    (is (= [{:title "New thing" :norm_url "https://example.com/new" :source "capture"}]
           (db/query "SELECT i.title, i.norm_url, s.source FROM items i JOIN saves s ON s.item_id = i.id")))
    (is (= 303 (:status (post-form "url=https%3A%2F%2Fexample.com%2Fnew"))) "saving again is fine")
    (is (= 1 (:n (first (db/query "SELECT count(*) AS n FROM items")))))
    (is (= 400 (:status (post-form "url=javascript%3Aalert(1)"))))
    (is (= 400 (:status (post-form ""))))
    (is (= 403 (:status (post-form "url=https%3A%2F%2Fexample.com%2Fevil" {"origin" "https://evil.test"}))))
    (is (= 303 (:status (post-form "url=https%3A%2F%2Fexample.com%2Fok" {"origin" "https://brain.tail1.ts.net"}))))
    (is (= 200 (:status (get-page "/add"))))))

(deftest owner-only
  (with-db
    (db/init!)
    (with-redefs [web/owner "me@example.com"]
      (is (= 403 (:status (get-page "/"))) "no header: not through tailscale serve")
      (is (= 403 (:status (web/handler {:request-method :get :uri "/" :headers {"host" "b.t.ts.net" "tailscale-user-login" "other@example.com"}}))))
      (is (= 200 (:status (web/handler {:request-method :get :uri "/" :headers {"host" "b.t.ts.net" "tailscale-user-login" "me@example.com"}})))))))

(deftest resurfacing
  (with-db
    (chrome/import! "test/brain/fixtures/chrome.json")
    (let [a (web/resurfaced "2026-11-11")]
      (is (some? a) "old items exist in the fixture")
      (is (= a (web/resurfaced "2026-11-11")) "the same all day"))
    (is (str/includes? (:body (get-page "/")) "From your shelves today"))
    (is (not (str/includes? (:body (get-page "/" "q=baba")) "From your shelves today")))))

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
    (is (= 405 (:status (web/handler {:request-method :post :uri "/" :headers {"host" "localhost"}}))))
    (is (= 200 (:status (get-page "/" "q=%zz&page=999999999999999999"))) "bad parameters are not errors")
    (is (= 403 (:status (web/handler {:request-method :get :uri "/" :headers {"host" "evil.example:8790"}})))
        "a rebinding page names itself")
    (is (= 403 (:status (web/handler {:request-method :get :uri "/" :headers {}}))))))
