(ns brain.web
  "The phone page: search, recent saves, topics and one item. Server-rendered,
  no script, bound to loopback. The same reads answer as JSON under /api/."
  (:require [brain.db :as db]
            [brain.radar :as radar]
            [brain.summarize :as summarize]
            [brain.url :as url]
            [cheshire.core :as json]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [org.httpkit.server :as http])
  (:import (java.net URLDecoder URLEncoder)
           (java.time Instant ZoneId)
           (java.time.format DateTimeFormatter)))

(def page-size 50)

;; --- queries

(defn fts-query
  "The user's words as an FTS5 query: every word must match, the last as a prefix."
  [q]
  (let [words (re-seq #"[\p{L}\p{N}_]+" (or q ""))]
    (when (seq words)
      (str (str/join " " (map #(str \" % \") words)) "*"))))

(defn page-number [params]
  (-> (or (some-> (:page params) parse-long) 0) (max 0) (min 100000)))

(def item-columns
  "i.id, i.url, i.title, i.site, i.kind, i.added_at, coalesce(i.summary, i.description) AS summary,
   i.status, i.fetch_status,
   (SELECT group_concat(DISTINCT source) FROM saves s WHERE s.item_id = i.id) AS sources,
   (SELECT group_concat(tag, ' ') FROM tags t WHERE t.item_id = i.id) AS tags")

(defn items
  "One page of items for the filters, newest first, or best match first when
  searching, with one item more than SIZE when there is a next page."
  [{:keys [q tag source site page size] :or {size page-size}}]
  (let [match (fts-query q)
        page (page-number {:page page})
        where (cond-> []
                match (conj (str "items_fts MATCH " (db/lit match)))
                (seq tag) (conj (str "i.id IN (SELECT item_id FROM tags WHERE tag = " (db/lit tag) ")"))
                (seq source) (conj (str "i.id IN (SELECT item_id FROM saves WHERE source = " (db/lit source) ")"))
                (seq site) (conj (str "i.site = " (db/lit site))))]
    (db/query
     (str "SELECT " item-columns " FROM items i"
          (when match " JOIN items_fts ON items_fts.rowid = i.id")
          (when (seq where) (str " WHERE " (str/join " AND " where)))
          " ORDER BY " (if match "bm25(items_fts, 10.0, 6.0, 4.0, 2.0, 1.0)" "i.added_at DESC NULLS LAST, i.id DESC")
          " LIMIT " (inc size) " OFFSET " (* page size)))))

(defn item [id]
  (when-let [it (first (db/query (str "SELECT " item-columns ", i.body, i.meta_json FROM items i WHERE i.id = " (db/lit id))))]
    (assoc it :saves (db/query (str "SELECT source, folder, title, saved_at FROM saves WHERE item_id = "
                                    (db/lit id) " ORDER BY saved_at")))))

(defn resurfaced
  "One older item for TODAY (a date string): the same all day, another tomorrow."
  [today]
  (let [where (str " FROM items i WHERE i.added_at < " (- (quot (System/currentTimeMillis) 1000) (* 90 86400))
                   " AND coalesce(i.fetch_status, '') <> 'dead'")
        n (:n (first (db/query (str "SELECT count(*) AS n" where))))]
    (when (pos? n)
      (first (db/query (str "SELECT " item-columns where " ORDER BY i.id LIMIT 1 OFFSET "
                            (mod (hash today) n)))))))

(defn capture!
  "Record LINK as saved now from the phone or the page. Returns the item id, or nil when it is not a web address."
  [link title]
  (when-let [norm (url/normalize link)]
    (db/record-saves! [{:norm-url norm :url (str/trim link) :title (not-empty (str/trim (or title "")))
                        :site (url/site link) :kind (url/kind link) :source "capture"
                        :saved-at (quot (System/currentTimeMillis) 1000) :tags []}])
    (:id (first (db/query (str "SELECT id FROM items WHERE norm_url = " (db/lit norm)))))))

(defn topics []
  (db/query "SELECT tag, count(*) AS n FROM tags GROUP BY tag ORDER BY n DESC, tag"))

(defn sources []
  (db/query "SELECT source, count(DISTINCT item_id) AS n FROM saves GROUP BY source ORDER BY n DESC"))

;; --- pages

(def css
  "body{font:17px/1.45 Georgia,serif;background:#fff1e5;color:#33302e;max-width:44rem;margin:0 auto;padding:.6rem .9rem 3rem}
a{color:#0d7680;text-decoration:none}h1{font-size:1.3rem;margin:.3rem 0 .6rem}h1 a{color:inherit}
nav,.meta,.chips,label,.pager{font:600 .74rem/1.6 system-ui,sans-serif;letter-spacing:.04em;text-transform:uppercase}
nav{display:flex;gap:1.1rem;border-bottom:1px solid #ccc1b7;padding-bottom:.45rem;margin-bottom:.7rem}
nav a{color:#66605c}nav a.on{color:#990f3d}
form.search{display:flex;gap:.4rem;margin:.6rem 0}
input[type=search]{flex:1;font:inherit;padding:.5rem .6rem;border:1px solid #ccc1b7;border-radius:4px;background:#fffaf5;min-width:0}
button{font:600 .8rem system-ui,sans-serif;padding:0 .9rem;border:0;border-radius:4px;background:#33302e;color:#fff1e5}
.chips{display:flex;flex-wrap:wrap;gap:.35rem;margin:.8rem 0 .5rem}
.chips a{border:1px solid #b3a9a0;color:#4d4845;border-radius:999px;padding:.1rem .6rem}.tag{background:#f2dfce;color:#4d4845;border-radius:3px;padding:.05rem .45rem;white-space:nowrap;display:inline-block}
.chips a.on{background:#990f3d;border-color:#990f3d;color:#fff}
article{border-bottom:1px solid #e6d9ce;padding:.65rem 0}
article h2{font-size:1.02rem;margin:0;font-weight:normal;overflow-wrap:anywhere}article h2 a{color:#33302e}
.meta{color:#807973;margin-top:.15rem}.meta a{color:#807973}.meta .tag{margin-left:.3rem;text-transform:none;letter-spacing:0}
.meta a.dead{color:#990f3d}
.again{background:#f2dfce;border-radius:6px;padding:.5rem .7rem;margin:.6rem 0}.again article{border:0;padding:.2rem 0}.again .tag{background:#fff1e5}
form.add{display:flex;flex-direction:column;gap:.4rem}form.add input{font:inherit;padding:.5rem .6rem;border:1px solid #ccc1b7;border-radius:4px;background:#fffaf5}form.add button{padding:.7rem;margin-top:.5rem}
.summary{font-size:.92rem;margin:.25rem 0 0;color:#4d4845}
.kind{background:#990f3d;color:#fff}.kind.project{background:#0d7680}
form.act{display:inline-block;margin:.5rem .4rem 0 0}form.act button{padding:.55rem .9rem}form.act button.quiet{background:#f2dfce;color:#33302e}
.from{font-size:.88rem;margin:.35rem 0 0;padding-left:1.1rem;overflow-wrap:anywhere}
.pager{display:flex;justify-content:space-between;margin-top:1rem}
.count{color:#807973;font-size:.85rem;margin:.3rem 0}
.topics{columns:2;column-gap:1.5rem;padding:0;list-style:none}.topics li{break-inside:avoid;padding:.15rem 0}
.topics span{color:#66605c;font-size:.85rem}
.body{white-space:pre-wrap;font-size:.95rem}dl{font-size:.9rem}dt{font:600 .72rem system-ui,sans-serif;text-transform:uppercase;color:#807973;margin-top:.6rem}dd{margin:0;overflow-wrap:anywhere}")

(defn enc [s] (URLEncoder/encode (str s) "UTF-8"))

(defn href
  "A link to PATH carrying the non-blank PARAMS."
  [path params]
  (let [qs (for [[k v] params :when (and v (not= "" (str v)))] (str (name k) "=" (enc v)))]
    (str path (when (seq qs) (str "?" (str/join "&" qs))))))

(def ^:private day (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd") (ZoneId/systemDefault)))

(defn date [epoch]
  (if epoch (.format day (Instant/ofEpochSecond epoch)) "undated"))

(defn layout [title current & content]
  (str "<!doctype html>"
       (h/html
        [:html {:lang "en"}
         [:head [:meta {:charset "utf-8"}]
          [:meta {:name "viewport" :content "width=device-width,initial-scale=1"}]
          [:meta {:name "referrer" :content "no-referrer"}]
          [:title title]
          [:style (h/raw css)]]
         [:body
          [:h1 [:a {:href "/"} "Second brain"]]
          [:nav (for [[id label path] [[:recent "Recent" "/"] [:topics "Topics" "/topics"] [:ideas "Ideas" "/ideas"] [:add "Add" "/add"]]]
                  [:a {:href path :class (when (= id current) "on")} label])]
          content]])))

(defn card [it]
  [:article
   [:h2 [:a {:href (str "/item/" (:id it))} (if (str/blank? (:title it)) (:url it) (:title it))]]
   [:div.meta
    [:a {:href (:url it) :rel "noreferrer"} (or (:site it) "link")] " · " (date (:added_at it))
    " · " (str/replace (or (:sources it) "") "," ", ")
    (when (= "dead" (:fetch_status it))
      (list " · " [:a.dead {:href (str "https://web.archive.org/web/" (:url it)) :rel "noreferrer"} "dead, see archive"]))
    (for [t (some-> (:tags it) (str/split #" "))]
      [:a.tag {:href (href "/" {:tag t})} t])]
   (when-not (str/blank? (:summary it)) [:p.summary (:summary it)])])

(defn list-page [params]
  (let [params (into {} (remove (comp str/blank? val)) params)
        rows (items params)
        page (page-number params)
        filters (select-keys params [:q :tag :source :site])]
    (layout "Second brain" :recent
            [:form.search {:action "/" :method "get"}
             [:input {:type "search" :name "q" :value (:q params) :placeholder "Search your saves"
                      :autocapitalize "off" :autocomplete "off"}]
             (for [k [:tag :source :site] :when (seq (k params))]
               [:input {:type "hidden" :name (name k) :value (k params)}])
             [:button "Search"]]
            [:div.chips
             (for [{:keys [source n]} (sources)
                   :let [on (= source (:source params))]]
               [:a {:class (when on "on") :href (href "/" (assoc filters :source (when-not on source)))}
                source " " n])
             (for [k [:tag :site] :when (seq (k params))]
               [:a.on {:href (href "/" (dissoc filters k))} (k params) " ×"])]
            (when (and (zero? page) (empty? filters))
              (when-let [it (resurfaced (date (quot (System/currentTimeMillis) 1000)))]
                [:section.again [:label "From your shelves today"] (card it)]))
            (when (empty? rows) [:p.count "Nothing saved matches."])
            (map card (take page-size rows))
            [:div.pager
             (if (pos? page) [:a {:href (href "/" (assoc filters :page (dec page)))} "← Newer"] [:span])
             (when (> (count rows) page-size)
               [:a {:href (href "/" (assoc filters :page (inc page)))} "Older →"])])))

(defn topics-page []
  (layout "Topics" :topics
          [:ul.topics
           (for [{:keys [tag n]} (topics)]
             [:li [:a {:href (href "/" {:tag tag})} tag] " " [:span n]])]))

(def idea-views ["active" "new" "saved" "promoted" "dismissed" "all"])

(defn- idea-view [status] (or (some #{status} idea-views) "active"))

(defn ideas
  "The proposals a view of the ideas page shows. An unknown view is the active one."
  [status]
  (let [view (idea-view status)]
    (db/proposals (case view "active" db/active "all" db/statuses #{view}))))

(def ^:private idea-actions
  "What the person can press on a proposal, by its status."
  {"new" [["saved" "Save"] ["dismissed" "Dismiss"]]
   "saved" [["dismissed" "Dismiss"] ["new" "Reopen"]]
   "dismissed" [["new" "Reopen"]]
   "promoted" [["new" "Reopen"]]})

(defn- idea-card [view {:keys [id kind title rationale target_project status varv_thread source_items]}]
  [:article
   [:h2 title]
   [:div.meta [:span.tag.kind {:class kind} kind]
    (when target_project [:span.tag target_project])
    (when varv_thread [:span.tag varv_thread])
    " #" id " · " status]
   [:p.summary rationale]
   [:ul.from (for [it source_items]
               [:li [:a {:href (str "/item/" (:id it))} (if (str/blank? (:title it)) (:url it) (:title it))]])]
   (for [[to label] (idea-actions status)]
     [:form.act {:action (str "/ideas/" id "/status") :method "post"}
      [:input {:type "hidden" :name "view" :value view}]
      [:button {:name "status" :value to :class (when (not= "saved" to) "quiet")} label]])])

(defn ideas-page [status]
  (let [view (idea-view status) found (ideas view)]
    (layout "Ideas" :ideas
            [:div.chips (for [v idea-views]
                          [:a {:class (when (= v view) "on") :href (href "/ideas" (when (not= "active" v) {:status v}))} v])]
            (when (empty? found) [:p.count "No ideas here."])
            (map (partial idea-card view) found))))

(defn add-page [error]
  (layout "Add" :add
          (when error [:p.count error])
          [:form.add {:action "/save" :method "post"}
           [:label "Link"] [:input {:type "url" :name "url" :required true :placeholder "https://"}]
           [:label "Title, if you like"] [:input {:type "text" :name "title"}]
           [:button "Save"]]))

(defn item-page [it]
  (layout (or (:title it) (:url it)) nil
          (card it)
          [:dl
           [:dt "Link"] [:dd [:a {:href (:url it) :rel "noreferrer"} (:url it)]]
           [:dt "Saved"]
           (for [s (:saves it)]
             [:dd (date (:saved_at s)) " · " (:source s) (when (seq (:folder s)) (str " · " (:folder s)))])]
          (when-not (str/blank? (:body it)) [:div.body (:body it)])))

;; --- api

(defn- api-item [it]
  (-> it
      (update :sources #(if % (str/split % #",") []))
      (update :tags #(if % (str/split % #" ") []))))

(defn- whole
  "The number in S from 1 to MOST, or OTHERWISE when it is unreadable."
  [s otherwise most]
  (-> (or (some-> s parse-long) otherwise) (max 1) (min most)))

(defn- api-items
  "The items for the request's PARAMS. An absent or unreadable limit is 20."
  [params]
  (let [size (whole (:limit params) 20 200)
        rows (items (assoc (select-keys params [:q :tag :source :site]) :size size))]
    {:items (map api-item (take size rows)) :more (> (count rows) size)}))

(defn- api-item-by-id [id]
  (when-let [it (some-> id parse-long item)]
    (-> (api-item it)
        (assoc :meta (some-> (:meta_json it) json/parse-string))
        (dissoc :meta_json))))

(defn- api-answer
  "The data for an /api/ address, or nil when there is none."
  [uri params]
  (case uri
    "/api/search" (api-items params)
    "/api/recent" (api-items (select-keys params [:limit]))
    "/api/topics" {:topics (topics)}
    "/api/ideas" {:ideas (ideas (:status params))}
    "/api/pending-summaries" {:items (summarize/pending (whole (:limit params) 20 200)) :tags (summarize/known-tags)}
    "/api/radar-input" (radar/input {:days (whole (:days params) 14 3650) :limit (whole (:limit params) 60 200)})
    (api-item-by-id (second (re-matches #"/api/item/(\d+)" uri)))))

;; --- http

(defn parse-params [query-string]
  (let [decode #(try (URLDecoder/decode % "UTF-8") (catch IllegalArgumentException _ nil))]
    (into {}
          (for [kv (some-> query-string (str/split #"&")) :when (seq kv)
                :let [[k v] (str/split kv #"=" 2)
                      k (decode k) v (decode (or v ""))]
                :when (and (seq k) v)]
            [(keyword k) v]))))

(defn- html [status body]
  {:status status
   :headers {"Content-Type" "text/html; charset=utf-8"
             "Content-Security-Policy" "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'"
             "X-Content-Type-Options" "nosniff"}
   :body body})

(defn- api [uri params]
  (let [answer (api-answer uri params)]
    {:status (if answer 200 404)
     :headers {"Content-Type" "application/json; charset=utf-8"
               "X-Content-Type-Options" "nosniff"}
     :body (json/generate-string (or answer {:error "no such item or address"}))}))

(def owner
  "When set, the tailnet login that may use the page. tailscale serve names
  the caller in a header; a request without it did not come through serve."
  (System/getenv "BRAIN_OWNER"))

(defn- known-host?
  "True when the request names this page by loopback or a tailnet name. A page
  on another site that points its own name at this port names itself instead."
  [headers]
  (boolean (re-matches #"(?i)(127\.0\.0\.1|localhost|\[::1\]|[a-z0-9-]+(\.[a-z0-9-]+)*\.ts\.net)(:\d+)?"
                       (str (get headers "host")))))

(defn- same-origin?
  "False when a browser says the request comes from another site."
  [headers]
  (let [origin (get headers "origin")]
    (or (nil? origin) (= (str/replace origin #"^https?://" "") (get headers "host")))))

(defn- decide
  "Answer the ideas page's buttons: set the status of proposal ID from FORM."
  [id {:keys [status view]}]
  (cond
    ;; Promoting needs a thread, so it comes from the laptop and not from here.
    (not (#{"new" "saved" "dismissed"} status)) (html 400 "Unknown status.")
    (not (some-> id parse-long (db/set-proposal-status! status))) (html 404 "No such idea.")
    :else {:status 303 :headers {"Location" (href "/ideas" (when (not= "active" (idea-view view)) {:status (idea-view view)}))} :body ""}))

(defn handler [{:keys [request-method uri query-string headers body]}]
  (let [params (parse-params query-string)]
    (cond
      (not (known-host? headers)) (html 403 "Unknown host.")
      (and owner (not= owner (get headers "tailscale-user-login"))) (html 403 "Not yours.")
      (and (= :post request-method) (or (= uri "/save") (re-matches #"/ideas/\d+/status" uri)))
      (let [form (parse-params (some-> body slurp))]
        (cond
          (not (same-origin? headers)) (html 403 "Cross-site request refused.")
          (not= uri "/save") (decide (second (re-matches #"/ideas/(\d+)/status" uri)) form)
          :else (if-let [id (capture! (:url form) (:title form))]
                  {:status 303 :headers {"Location" (str "/item/" id)} :body ""}
                  (html 400 (add-page "That is not a web address.")))))
      (not= :get request-method) (html 405 "Method not allowed")
      (str/starts-with? uri "/api/") (api uri params)
      (= uri "/add") (html 200 (add-page nil))
      (= uri "/") (html 200 (list-page params))
      (= uri "/topics") (html 200 (topics-page))
      (= uri "/ideas") (html 200 (ideas-page (:status params)))
      :else (if-let [it (some-> (re-matches #"/item/(\d+)" uri) second parse-long item)]
              (html 200 (item-page it))
              (html 404 (layout "Not found" nil [:p "No such page."]))))))

(defn main [& _]
  (let [args (apply hash-map *command-line-args*)
        port (parse-long (get args "--port" "8790"))]
    (db/init!)
    (http/run-server #'handler {:ip "127.0.0.1" :port port})
    (println (str "second-brain on http://127.0.0.1:" port))
    @(promise)))
