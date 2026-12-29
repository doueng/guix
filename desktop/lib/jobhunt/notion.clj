(ns jobhunt.notion
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def api-version "2026-12-01")

(defn base-url []
  (str/replace (or (not-empty (System/getenv "JOBHUNT_NOTION_URL")) "https://api.notion.com")
               #"/+$" ""))

(defn token-file [] (str (fs/expand-home "~/.config/jobhunt/notion-token")))

(defn token []
  (or (not-empty (System/getenv "NOTION_API_TOKEN"))
      (let [f (token-file)]
        (when (fs/exists? f) (not-empty (str/trim (slurp f)))))
      (throw (ex-info (str "No Notion token: put it in " (token-file) " (see docs/jobhunt.html)") {}))))

(defn api
  ([method path] (api method path nil))
  ([method path body]
   (let [url (str (base-url) "/" (str/replace (str path) #"^/+" ""))
         headers (cond-> {"Authorization" (str "Bearer " (token))
                          "Notion-Version" api-version}
                   body (assoc "Content-Type" "application/json"))
         {:keys [status] resp-body :body}
         (http/request (cond-> {:method method
                                :uri url
                                :headers headers
                                :throw false}
                         body (assoc :body (json/generate-string body))))]
     (if (and status (<= 200 status 299))
       (when-not (str/blank? resp-body) (json/parse-string resp-body true))
       (throw (ex-info (str "Notion " (name method) " " path " (HTTP " status "): " (str/trim (str resp-body)))
                       {:path path :status status}))))))

(defn- chunks [s] (map #(apply str %) (partition-all 1900 (str s))))

(defn text [s] (vec (for [c (chunks s)] {:text {:content c}})))

(defn prop [kind v]
  (case kind
    :title {:title (text v)}
    :text {:rich_text (text v)}
    :url {:url (not-empty (str v))}
    :number {:number v}
    :select {:select (when v {:name v})}
    :status {:status {:name v}}
    :date {:date (when v {:start v})}))

(defn plain [p]
  (case (:type p)
    "title" (str/join (map :plain_text (:title p)))
    "rich_text" (str/join (map :plain_text (:rich_text p)))
    "url" (:url p)
    "number" (:number p)
    "select" (get-in p [:select :name])
    "status" (get-in p [:status :name])
    "date" (get-in p [:date :start])
    nil))

(defn row [page]
  (into {:id (:id page) :url (:url page)}
        (for [[k v] (:properties page)] [(name k) (plain v)])))

(defn- url-encode [s] (java.net.URLEncoder/encode (str s) "UTF-8"))

;; Notion API 2026-12-01 returns only title unless filter_properties lists the rest.
(defn query-all
  ([ds props] (query-all ds props nil))
  ([ds props filter]
   (loop [cursor nil acc []]
     (let [r (api :post (str "v1/data_sources/" ds "/query"
                             (when (seq props)
                               (str "?" (str/join "&" (map #(str "filter_properties=" (url-encode %)) props)))))
                  (cond-> {:page_size 100}
                    cursor (assoc :start_cursor cursor)
                    filter (assoc :filter filter)))
           acc (into acc (map row (:results r)))]
       (if (:has_more r) (recur (:next_cursor r) acc) acc)))))

(defn create-row!
  ([ds props] (create-row! ds props nil))
  ([ds props markdown]
   (api :post "v1/pages"
        (cond-> {:parent {:type "data_source_id" :data_source_id ds}
                 :properties (into {} (for [[k [kind v]] props :when (some? v)] [k (prop kind v)]))}
          markdown (assoc :markdown markdown)))))

(defn update-row! [page-id props]
  (api :patch (str "v1/pages/" page-id)
       {:properties (into {} (for [[k [kind v]] props] [k (prop kind v)]))}))
