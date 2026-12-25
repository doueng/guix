(ns brain.api-test
  (:require [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.props :as props]
            [brain.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def words ["emacs" "zig" "caf\u00e9"])
(def tags ["clj" "c++" "a&b"])
(def sources ["chrome" "github-star"])

(def gen-item
  (gen/hash-map :word (gen/elements words) :tags (gen/set (gen/elements tags)) :source (gen/elements sources)
                :site (gen/elements ["a.com" "b.com"]) :at (gen/choose 1 50)))

;; 21 items pass the default limit of 20 and 201 the cap of 200.
(def gen-items (gen/bind (gen/frequency [[6 (gen/choose 0 8)] [2 (gen/elements [20 21])] [1 (gen/elements [200 201])]])
                         #(gen/vector gen-item %)))

(def gen-query
  (gen/hash-map :q (gen/elements [nil "" "emacs" "ZIG" "caf" "zig emacs" "' OR 1=1 --" "absent"])
                :tag (gen/elements [nil nil "clj" "c++" "a&b" "x' OR '1'='1"])
                :source (gen/elements [nil nil "chrome" "github-star"])
                :site (gen/elements [nil nil "a.com"])
                :limit (gen/elements [nil "" "0" "1" "-3" "20" "200" "201" "99999999999999999999" "many"])))

(defn- request [method uri headers params]
  (web/handler {:request-method method :uri uri :query-string (second (str/split (web/href uri params) #"\?" 2))
                :headers headers}))

(defn- get-json [uri params]
  (let [r (request :get uri {"host" "brain.tail1.ts.net"} params)]
    (assoc (json/parse-string (:body r) true) :status (:status r))))

(defn- matches? [{:keys [q tag source site]} item]
  (and (case q (nil "") true "emacs" (= "emacs" (:word item)) "ZIG" (= "zig" (:word item))
             "caf" (= "caf\u00e9" (:word item)) false)
       (or (nil? tag) (contains? (:tags item) tag))
       (or (nil? source) (= source (:source item)))
       (or (nil? site) (= site (:site item)))))

(defn- size [limit]
  (case limit ("0" "1" "-3") 1 ("200" "201") 200 20))

(defn- answers? [items query]
  (let [r (get-json "/api/search" query)
        found (filter #(matches? query (nth items %)) (range (count items)))
        wanted (size (:limit query))
        ids (map :id (:items r))]
    (when (:more r) (props/reached! :more))
    (when (and (seq ids) (seq (:q query))) (props/reached! :searched))
    (and (= 200 (:status r))
         (= (min wanted (count found)) (count ids) (count (set ids)))
         (= (:more r) (> (count found) wanted))
         (every? (set (map inc found)) ids)
         (or (seq (:q query)) (apply >= Long/MAX_VALUE (map :added_at (:items r))))
         (every? (fn [it] (let [item (nth items (dec (:id it)))]
                            (and (= (:tags item) (set (:tags it))) (= [(:source item)] (:sources it)))))
                 (:items r)))))

(deftest search-and-recent
  (is (props/check
       "search answers exactly the items that match, up to the limit" 40 [:more :searched]
       (prop/for-all [items gen-items queries (gen/vector gen-query 1 6)]
         (with-db
           (db/record-saves! (map-indexed (fn [i {:keys [word tags source site at]}]
                                            {:norm-url (str "https://" site "/" i) :url (str "https://" site "/" i)
                                             :title (str word " " i) :site site :kind "page" :source source :saved-at at
                                             :tags (vec tags) :body "text" :meta-json "{\"stars\":7}"})
                                          items))
           (and (every? #(answers? items %) queries)
                (= (map :id (:items (get-json "/api/recent" {:limit "200"})))
                   (map :id (:items (get-json "/api/search" {:limit "200"}))))
                (= (frequencies (mapcat :tags items))
                   (into {} (map (juxt :tag :n)) (:topics (get-json "/api/topics" {}))))
                (let [it (get-json (str "/api/item/" (count items)) {})]
                  (if (seq items)
                    (= ["text" {:stars 7} 1] [(:body it) (:meta it) (count (:saves it))])
                    (= 404 (:status it))))))))))

(deftest guarded-like-the-page
  (is (props/check
       "the API refuses the hosts and methods the page refuses, and writes nothing" 100 [200 403 404 405]
       (prop/for-all [uri (gen/elements ["/api/search" "/api/recent" "/api/topics" "/api/item/1" "/api/item/9"
                                         "/api/item/99999999999999999999" "/api/item/x" "/api/" "/api/save"])
                      host (gen/elements ["127.0.0.1:8790" "b.tail1.ts.net:8443" "evil.test" "ts.net.evil.test" "" nil])
                      method (gen/frequency [[4 (gen/return :get)] [1 (gen/elements [:post :put :delete])]])]
         (with-db
           (db/record-saves! [{:norm-url "https://e.com/1" :url "https://e.com/1" :title "One" :site "e.com"
                               :kind "page" :source "chrome" :saved-at 1 :tags ["clj"]}])
           (let [headers (when host {"host" host})
                 before (db/exec! ".dump")
                 r (request method uri headers {})
                 page (request method "/topics" headers {})]
             (props/reached! (:status r))
             (and (= before (db/exec! ".dump"))
                  (if (= 200 (:status page))
                    (and (= "application/json; charset=utf-8" (get-in r [:headers "Content-Type"]))
                         (= (:status r) (if (#{"/api/search" "/api/recent" "/api/topics" "/api/item/1"} uri) 200 404)))
                    (= page r)))))))))
