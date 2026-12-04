(ns jobhunt.notion
  "Notion through ntn, Notion's CLI: `ntn api PATH` with the JSON body on
  stdin. The token comes from ~/.config/jobhunt/notion-token (mode 600,
  outside every repo) or NOTION_API_TOKEN, and goes to ntn in its
  environment only."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def api-version "2026-12-01")

(defn token-file [] (str (fs/expand-home "~/.config/jobhunt/notion-token")))

(defn token []
  (or (not-empty (System/getenv "NOTION_API_TOKEN"))
      (let [f (token-file)]
        (when (fs/exists? f) (not-empty (str/trim (slurp f)))))
      (throw (ex-info (str "No Notion token: put it in " (token-file) " (see docs/jobhunt.html)") {}))))

(defn ntn-bin [] (or (System/getenv "JOBHUNT_NTN") "ntn"))

(defn api
  "Call Notion's API. Returns the parsed response, or throws with ntn's
  error. GET without a body; anything else sends the body as JSON."
  ([method path] (api method path nil))
  ([method path body]
   (let [{:keys [exit out err]}
         (apply p/shell {:out :string :err :string :continue true
                         ;; ntn reads stdin as a body when it is not empty.
                         :in (if body (json/generate-string body) "")
                         :extra-env {"NOTION_API_TOKEN" (token) "NOTION_API_VERSION" api-version}}
                (ntn-bin) "api" path "-X" (str/upper-case (name method))
                (when body ["--data" "@-"]))]
     (if (zero? exit)
       (when-not (str/blank? out) (json/parse-string out true))
       (throw (ex-info (str "Notion " (name method) " " path ": " (str/trim err)) {:path path}))))))

;; Values in and out of page properties.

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

(defn row
  "A page's properties as {\"Name\" value}, with :id and :url."
  [page]
  (into {:id (:id page) :url (:url page)}
        (for [[k v] (:properties page)] [(name k) (plain v)])))

(defn- url-encode [s] (java.net.URLEncoder/encode (str s) "UTF-8"))

(defn query-all
  "Every page of a data source, optionally filtered, as rows with the named
  properties. From API version 2026-12-01 a query returns only the title
  unless it names the rest in filter_properties."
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
  "A new page in a data source. props is {\"Name\" [kind value]}."
  ([ds props] (create-row! ds props nil))
  ([ds props markdown]
   (api :post "v1/pages"
        (cond-> {:parent {:type "data_source_id" :data_source_id ds}
                 :properties (into {} (for [[k [kind v]] props :when (some? v)] [k (prop kind v)]))}
          markdown (assoc :markdown markdown)))))

(defn update-row! [page-id props]
  (api :patch (str "v1/pages/" page-id)
       {:properties (into {} (for [[k [kind v]] props] [k (prop kind v)]))}))
