(ns varv.web-perf-test
  "What keeps the phone's page quick to open (T253): what a first load costs,
  that the phone keeps what it has, and that listing live sessions stays fast
  with hundreds of conversations. The ^:perf test is timed, so only snabb
  test:perf runs it (T436). The browser-side numbers come from `snabb perf`."
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [varv.super.client]
            [varv.web :as web]
            [varv.web-assets :as assets]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import [java.util.zip GZIPInputStream]))

(use-fixtures :once hermetic/fixture)

(def ^:private owner {"tailscale-user-login" "owner@example.com" "host" "box.example.ts.net:8443"})

(defn- site [root]
  (web/handler (str root) (constantly "owner@example.com") (varv.super.client/super-dir)))

(defn- body-bytes ^bytes [{:keys [body headers]}]
  (let [raw (cond (string? body) (.getBytes ^String body "UTF-8")
                  (nil? body) (byte-array 0)
                  :else (.readAllBytes ^java.io.InputStream body))]
    (if (= "gzip" (get headers "Content-Encoding"))
      (.readAllBytes (GZIPInputStream. (java.io.ByteArrayInputStream. raw)))
      raw)))

(defn- get! [app uri & [headers query]]
  (app {:uri uri :request-method :get :query-string query :headers (merge owner headers)}))

(defn- page [app]
  (String. (body-bytes (get! app "/")) "UTF-8"))

(defn- named-files
  "Each file PAGE loads by path, as [path version]."
  [page]
  (for [[_ path v] (re-seq #"(?:src|href)=\"(/[^\"?]+)\?v=([^\"]+)\"" page)] [path v]))

(deftest a-first-load-fits-the-budget
  (let [app (site (fs/create-temp-dir))
        gz {"accept-encoding" "gzip, deflate, br"}
        html (page app)
        blocking (for [[path v] (named-files html) :when (not (#{"/highlights.js" "/jj.cljs" "/term.cljs" "/termgrid.cljc"} path))] [path v])
        sizes (into {"/" (count (.readAllBytes ^java.io.InputStream (:body (get! app "/" gz))))}
                    (for [[path v] blocking]
                      [path (count (.readAllBytes ^java.io.InputStream (:body (get! app path gz (str "v=" v)))))]))]
    (testing "the page needs no request for the Scittle sources"
      (is (str/includes? html "(ns app"))
      (is (not (re-find #"x-scittle\" src=" html))))
    (testing "the page and what it waits on, compressed, stay small for a 10 Mbit/s link"
      (is (= #{"/" "/style.css" "/phone.css" "/scittle.js" "/scittle.replicant.js"} (set (keys sizes))))
      (is (< (reduce + (vals sizes)) (* 300 1024)) (pr-str sizes)))
    (testing "highlights.js does not hold up the first view"
      (is (re-find #"<script async src=\"/highlights.js\?v=" html)))
    (testing "the jj and term tabs are named by version but neither inlined nor fetched (T260)"
      (is (re-find #"<link rel=\"x-varv-lazy\" data-name=\"jj\" href=\"/jj.cljs\?v=" html))
      (is (not (str/includes? html "(ns jj")))
      (is (re-find #"<link rel=\"x-varv-lazy\" data-name=\"term\" href=\"/term.cljs\?v=" html))
      (is (not (str/includes? html "(ns varv.web.term"))))))

(deftest a-file-the-page-names-is-kept-for-good-and-the-page-is-asked-again
  (let [app (site (fs/create-temp-dir))
        [path v] (first (filter #(= "/scittle.js" (first %)) (named-files (page app))))
        versioned (get! app path {"accept-encoding" "gzip"} (str "v=" v))
        index (get! app "/")]
    (is (str/includes? (get-in versioned [:headers "Cache-Control"]) "immutable"))
    (is (= "gzip" (get-in versioned [:headers "Content-Encoding"])))
    (is (= (String. (body-bytes versioned) "UTF-8") (String. (body-bytes (get! app path)) "UTF-8"))
        "the gzip unpacks to the file")
    (is (= "no-cache" (get-in index [:headers "Cache-Control"])))
    (is (= 304 (:status (get! app "/" {"if-none-match" (get-in index [:headers "ETag"])})))
        "an unchanged page is not sent again")
    (is (= 200 (:status (get! app "/" {"if-none-match" "\"other\""}))))))

(deftest the-inline-boot-script-is-allowed-by-the-pages-policy
  (let [app (site (fs/create-temp-dir))
        r (get! app "/")
        html (String. (body-bytes r) "UTF-8")
        boot (second (re-find #"<script>(.*?)</script>" html))]
    (is (str/includes? boot "/api/super/threads") "the boot script asks for the inbox")
    (is (str/includes? (get-in r [:headers "Content-Security-Policy"]) (assets/script-hash boot)))
    (is (= 200 (:status (get! app "/sw.js"))) "the service worker is served")))

(deftest json-answers-are-compressed-and-an-unchanged-one-is-a-304
  (let [root (fs/create-temp-dir)
        app (site root)]
    (doseq [i (range 30)]
      (let [d (fs/create-dirs (fs/path root (str "live-" i)))]
        (spit (str (fs/path d "agent.json"))
              (json/generate-string {:pid (.pid (java.lang.ProcessHandle/current)) :project (str "/work/a-long-project-name-" i) :busy false}))))
    (let [r (get! app "/api/agents" {"accept-encoding" "gzip"})
          agents (json/parse-string (String. (body-bytes r) "UTF-8") true)]
      (is (= 30 (count agents)))
      (is (= "gzip" (get-in r [:headers "Content-Encoding"])))
      (is (= 304 (:status (get! app "/api/agents" {"if-none-match" (get-in r [:headers "ETag"])})))))))

(defn- hundreds-of-conversations
  "A site over 400 ended sessions, whose agent.json names a pid that is gone
  or reused, and one live one, this process."
  []
  (let [root (fs/create-temp-dir)
        me (.pid (java.lang.ProcessHandle/current))]
    (doseq [i (range 400)]
      (let [d (fs/create-dirs (fs/path root (format "old-%03d" i)))]
        (spit (str (fs/path d "agent.json")) (json/generate-string {:pid (+ 4000000 i) :start "1" :project "/p" :busy false}))))
    (let [d (fs/create-dirs (fs/path root "live"))]
      (spit (str (fs/path d "agent.json")) (json/generate-string {:pid me :project "/p" :busy true})))
    (site root)))

(deftest listing-live-sessions-among-hundreds-of-conversations-lists-the-live-one
  (let [r (get! (hundreds-of-conversations) "/api/agents")]
    (is (= ["live"] (map :id (json/parse-string (String. (body-bytes r) "UTF-8") true))))))

(deftest ^:perf listing-live-sessions-stays-fast-among-hundreds-of-conversations
  (let [app (hundreds-of-conversations)]
    (get! app "/api/agents")
    (let [t (System/nanoTime)
          _ (get! app "/api/agents")
          ms (/ (- (System/nanoTime) t) 1e6)]
      ;; 400 stale agent.json files, each checked against /proc.
      (is (< ms 500) (str "took " ms " ms")))))