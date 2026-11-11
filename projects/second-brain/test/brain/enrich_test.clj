(ns brain.enrich-test
  (:require [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.enrich :as enrich]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [org.httpkit.server :as server]))

(def article
  "<html><head><title>Plain &amp; Title</title>
<meta name=\"description\" content=\"A short description.\">
<meta property='og:title' content='Better title'>
<script>var secret = 'tracking';</script><style>p{color:red}</style></head>
<body><nav>Home About</nav>
<article><h1>Heading</h1><p>First paragraph about zettelkasten.</p><p>Second&nbsp;one.</p></article>
<footer>Copyright</footer></body></html>")

(deftest extraction
  (let [{:keys [title description body]} (enrich/extract article)]
    (is (= "Better title" title))
    (is (= "A short description." description))
    (is (= "Heading\nFirst paragraph about zettelkasten.\nSecond one." body))
    (is (not (str/includes? body "tracking")))
    (is (not (str/includes? body "Copyright")))))

(deftest extraction-without-article
  (let [{:keys [title body]} (enrich/extract "<title>T</title><body><div>Just a body</div></body>")]
    (is (= "T" title))
    (is (= "Just a body" body)))
  (is (nil? (:body (enrich/extract "")))))

(deftest private-hosts
  (is (enrich/private-host? "localhost"))
  (is (enrich/private-host? "127.0.0.1"))
  (is (enrich/private-host? "192.168.1.1"))
  (is (enrich/private-host? "10.0.0.8"))
  (is (enrich/private-host? "100.74.116.113") "tailnet addresses")
  (is (enrich/private-host? "guix-builder.tailbf68ad.ts.net"))
  (is (enrich/private-host? "169.254.169.254"))
  (is (not (enrich/private-host? "93.184.216.34")))
  (is (= {:status "skipped"} (enrich/fetch "http://127.0.0.1:1/x")) "a port does not hide a private host")
  (with-redefs [enrich/private-host? #(= % "www.inside.example")]
    (is (= {:status "skipped"} (enrich/fetch "http://www.inside.example/"))
        "the name checked is the name fetched, www and all")))

(defn- site [{:keys [uri]}]
  (case uri
    "/article" {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"} :body article}
    "/gone" {:status 404 :body "nope"}
    "/moved" {:status 302 :headers {"Location" "/article"}}
    "/inward" {:status 302 :headers {"Location" "http://169.254.169.254/latest"}}
    "/loop" {:status 302 :headers {"Location" "/loop"}}
    "/boom" {:status 500 :body "oops"}
    "/image" {:status 200 :headers {"Content-Type" "image/png"} :body "png"}
    "/latin1" {:status 200 :headers {"Content-Type" "text/html; charset=iso-8859-1"}
               :body (java.io.ByteArrayInputStream. (.getBytes "<body>caf\u00e9</body>" "ISO-8859-1"))}
    {:status 404}))

(deftest fetch-and-apply
  (let [stop (server/run-server site {:ip "127.0.0.1" :port 0})
        base (str "http://127.0.0.1:" (:local-port (meta stop)))]
    (try
      (is (= {:status "skipped"} (enrich/fetch (str base "/article"))) "loopback is refused by default")
      (binding [enrich/*allow-private* true]
        (is (= "ok" (:status (enrich/fetch (str base "/article")))))
        (is (= {:status "dead"} (enrich/fetch (str base "/gone"))))
        (is (= "ok" (:status (enrich/fetch (str base "/moved")))) "redirects are followed")
        (is (= {:status "error 302"} (enrich/fetch (str base "/loop"))) "but not for ever")
        (is (= {:status "error 500"} (enrich/fetch (str base "/boom"))))
        (is (= {:status "skipped"} (enrich/fetch (str base "/image"))))
        (is (= "caf\u00e9" (:body (enrich/fetch (str base "/latin1")))))
        (is (= {:status "dead"} (enrich/fetch "http://no-such-host.invalid/")))
        (with-db
          (db/record-saves!
           (for [[path title] [["/article" "Saved title"] ["/gone" "Gone"] ["/boom" "Boom"]]]
             {:norm-url (str base path) :url (str base path) :title title :site "127.0.0.1"
              :kind "page" :source "chrome" :saved-at 1 :tags []}))
          (db/record-saves! [{:norm-url "https://x.com/i/status/1" :url "https://x.com/i/status/1" :title "post"
                              :site "x.com" :kind "post" :source "x-like" :saved-at 1 :tags [] :body "text"}])
          (is (= {"ok" 1 "dead" 1 "error" 1} (enrich/enrich! {:delay-ms 0})))
          (is (= {} (enrich/enrich! {:delay-ms 0})) "nothing is fetched twice")
          (let [[it] (db/query (str "SELECT * FROM items WHERE url = '" base "/article'"))]
            (is (= "Saved title" (:title it)) "the person's title wins")
            (is (= "A short description." (:description it)))
            (is (str/includes? (:body it) "zettelkasten")))
          (is (= 1 (count (db/query "SELECT rowid FROM items_fts WHERE items_fts MATCH 'body:zettelkasten'"))))
          (is (= [{:fetch_status "dead"}] (db/query "SELECT fetch_status FROM items WHERE title = 'Gone'")))))
      (with-redefs [enrich/private-host? #(not= % "127.0.0.1")]
        (is (= "ok" (:status (enrich/fetch (str base "/moved")))))
        (is (= {:status "skipped"} (enrich/fetch (str base "/inward")))
            "a redirect to a private address is refused"))
      (finally (stop)))))
