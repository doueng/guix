(ns brain.x
  "Import saves from X. Likes come from the data archive's like.js (or the
  archive zip). Bookmarks are not in the archive, so they come from the JSON
  that tools/x-export.js downloads in the person's own browser, or from the
  official API (brain.x-api). Older ones survive only in a Linear issue."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [brain.db :as db]
            [brain.url :as url]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.security MessageDigest)
           (java.time Instant LocalDate ZoneOffset)))

(defn snowflake-time
  "Epoch seconds when post ID was made, read from the id itself, or nil for
  ids older than the scheme."
  [id]
  (when-let [n (some-> id str parse-long)]
    (when (> n 30000000000)
      (quot (+ (bit-shift-right n 22) 1288834974657) 1000))))

(defn- headline [handle text]
  (let [line (str/replace (str/trim (str text)) #"\s+" " ")
        line (if (> (count line) 120) (str (subs line 0 119) "…") line)]
    (str (when (seq handle) (str "@" handle ": ")) (if (seq line) line "post"))))

(defn- post-save [source {:keys [id handle text time links]}]
  (let [link (str "https://x.com/" (if (seq handle) handle "i") "/status/" id)]
    {:norm-url (url/normalize link) :url link :title (headline handle text)
     :site "x.com" :kind "post" :source source :folder ""
     :saved-at (or (try (some-> time Instant/parse .getEpochSecond) (catch Exception _ nil))
                   (snowflake-time id))
     :tags []
     :body (not-empty (str/join "\n" (cons (str text) (distinct links))))}))

(defn like-saves
  "The saves in the text of an archive's like.js, which is JSON behind an assignment."
  [text]
  (for [{:keys [like]} (json/parse-string (subs text (str/index-of text "[")) true)
        :when (and (:tweetId like) (re-matches #"\d+" (:tweetId like)))]
    (post-save "x-like" {:id (:tweetId like) :text (:fullText like)})))

(defn export-saves
  "The saves in the parsed JSON that tools/x-export.js writes."
  [{:keys [source posts]}]
  (let [source (if (#{"x-bookmark" "x-like"} source) source "x-bookmark")]
    (for [post posts :when (re-matches #"\d+" (str (:id post)))]
      (post-save source (update post :handle #(when (and % (re-matches #"\w+" %)) %))))))

(defn- link-saves
  "One save for each distinct web address in LINKS, sharing the keys of SAVE."
  [save links]
  (for [[norm link] (into {} (keep #(when-let [norm (url/normalize %)] [norm %])) links)]
    (merge {:norm-url norm :url link :site (url/site link) :kind (url/kind link)} save)))

(defn- x-host? [link]
  (boolean (some->> (url/raw-host link) (re-find #"(^|\.)(x\.com|twitter\.com|t\.co|twimg\.com)$"))))

(defn- api-post
  "The full text of an API v2 post with its t.co links written out, and those links."
  [{:keys [text note_tweet entities]}]
  (let [urls (->> (concat (get-in note_tweet [:entities :urls]) (:urls entities))
                  (filter #(and (seq (:url %)) (seq (:expanded_url %))))
                  ;; Longest first, so that no short link is replaced inside a longer one.
                  (sort-by (comp - count :url)))
        plain (-> (str (or (not-empty (:text note_tweet)) text))
                  ;; X escapes these three; &amp; goes last so that &amp;lt; stays &lt;.
                  (str/replace "&lt;" "<") (str/replace "&gt;" ">") (str/replace "&amp;" "&"))]
    {:text (reduce (fn [s {:keys [url expanded_url]}] (str/replace s url expanded_url)) plain urls)
     :links (map :expanded_url urls)}))

(defn api-saves
  "The saves in a parsed API v2 bookmarks response: each post, and each page
  outside X that it or the post it quotes links to. The API does not say when a
  post was bookmarked, so the time is the post's own."
  [{:keys [data includes]}]
  (let [tweets (into {} (map (juxt :id identity)) (:tweets includes))
        handles (into {} (for [{:keys [id username]} (:users includes)
                               :when (re-matches #"\w+" (str username))]
                           [id username]))]
    (mapcat
     (fn [{:keys [id author_id created_at referenced_tweets] :as post}]
       (let [quoted (some #(when (= "quoted" (:type %)) (tweets (:id %))) referenced_tweets)
             {:keys [text links]} (api-post post)
             quotation (some-> quoted api-post)
             save (post-save "x-bookmark" {:id id :handle (handles author_id) :text text :time created_at})]
         (cons (cond-> save
                 quotation (assoc :body (str text "\n\nQuoted "
                                         (if-let [h (handles (:author_id quoted))] (str "@" h) "post")
                                         ":\n" (:text quotation))))
               (link-saves {:source "x-link" :folder "" :saved-at (:saved-at save) :tags []}
                           (remove x-host? (concat links (:links quotation)))))))
     (filter #(re-matches #"\d+" (str (:id %))) data))))

(defn- slug [s]
  (-> (str/lower-case s) (str/replace #"[^\p{L}\p{N}]+" "-") (str/replace #"^-+|-+$" "")))

(defn- sha256-8 [s]
  (->> (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String s "UTF-8"))
       (take 4) (map #(format "%02x" %)) str/join))

(defn- day-start [date]
  (try (.toEpochSecond (.atStartOfDay (LocalDate/parse date) ZoneOffset/UTC)) (catch Exception _ nil)))

(defn parse-linear
  "The Linear issue's text as {:topics [{:name :links}] :entries [{:section
  :handle :date :title :text :links}]}. Linear's copy indents lines deeper and
  deeper after each list, so leading spaces mean nothing and are dropped. Only
  a heading that ends in a bookmark count opens a section, and only a handle
  followed by a date opens an entry: posts hold numbered lists and handles too."
  [text]
  (let [links #(vec (re-seq #"https?://[^\s|<>()\[\]]+" %))]
    (loop [[line & more :as lines] (map #(str/replace (str/trim %) #"^#{1,6}\s+" "") (str/split-lines text)), section nil, entry nil
           found {:topics [] :entries []}]
      (let [close #(cond-> found
                     entry (update :entries conj
                                   (update entry :text (fn [ls] (str/trim (str/join "\n" ls))))))]
        (if (empty? lines)
          (close)
          (let [[_ heading] (re-matches #"\d+\.\s+(.+?)\s+\(\d+ (?:Bookmark|Post)s?\)(?:\s+\(Part [^)]*\))*" line)
                [_ handle date title] (re-matches #"@((?:\w|\\_)+) \((\d{4}-\d\d-\d\d)\)(?:\s+—\s+(.+))?" line)
                [_ entry-links] (when entry (re-matches #"(?:\*\*)?Open-web links:(?:\*\*)?\s*(.+)" line))
                [_ topic topic-links] (when-not entry
                                        (re-matches #"- (.+?): (https?://\S+(?: \| https?://\S+)*)" line))]
            (cond
              heading (recur more heading nil (close))
              handle (recur more section {:section section :handle (str/replace handle "\\_" "_") :date date :title title
                                          :text [] :links []}
                            (close))
              entry-links (recur more section (update entry :links #(vec (distinct (into % (links entry-links))))) found)
              (and entry (= line "---")) (recur more section entry found)
              entry (recur more section (update entry :text conj line) found)
              topic (recur more section nil (update found :topics conj {:name topic :links (links topic-links)}))
              :else (recur more section nil found))))))))

(defn linear-saves
  "The saves in the Linear issue's text. Its posts carry no ids, so each gets an
  address made from its handle, date and text, which no real post can have and
  which stays the same on the next import."
  [text]
  (let [{:keys [topics entries]} (parse-linear text)
        filed (fn [folder at] {:source "linear-twitter" :folder (str folder) :saved-at at
                               :tags (remove str/blank? [(slug (str folder))])})]
    (concat
     (mapcat (fn [{:keys [name links]}] (link-saves (filed name nil) links)) topics)
     (mapcat
      (fn [{:keys [section handle date title text links]}]
        (let [text (or (not-empty text) title "")
              base (filed section (day-start date))
              flat (str/replace text #"\s+" " ")
              link (str "https://x.com/" handle "/archive/" date "-" (sha256-8 (str/join "\n" [handle date flat])))]
          (cons (merge base {:norm-url (url/normalize link) :url link :title (headline handle (or title text))
                             :site "x.com" :kind "post" :body (not-empty text)})
                (link-saves base links))))
      entries))))

(defn- like-js
  "The path of like.js for PATH, which may be the archive zip. The member is
  written beside the db, and nothing else in the zip is read."
  [path]
  (if (str/ends-with? (str/lower-case path) ".zip")
    (let [out (str (fs/create-temp-file {:prefix "like" :suffix ".js"}))
          r @(p/process {:out (fs/file out) :err :string} "unzip" "-p" path "data/like.js")]
      (when-not (zero? (:exit r)) (throw (ex-info (str "no data/like.js in " path) {})))
      out)
    path))

(defn- import! [source path ext saves-in]
  (let [copy (db/snapshot! source path ext)
        found (saves-in (slurp copy))]
    (assoc (db/record-saves! found) :read (count found) :snapshot copy)))

(defn import-likes! [path] (import! "x-likes" (like-js path) ".js" like-saves))
(defn import-export! [path] (import! "x-export" path ".json" #(export-saves (json/parse-string % true))))
(defn import-api! [path] (import! "x-api" path ".json" #(api-saves (json/parse-string % true))))
(defn import-linear! [path] (import! "x-linear" path ".txt" linear-saves))

(def importers
  {"likes" import-likes! "export" import-export! "api" import-api! "linear" import-linear!})

(defn main [& _]
  (let [[kind path] *command-line-args*]
    (when-not (and (importers kind) path (fs/exists? path))
      (binding [*out* *err*]
        (println "usage: snabb import-x likes <like.js or archive.zip>")
        (println "       snabb import-x export <x-bookmarks.json from tools/x-export.js>")
        (println "       snabb import-x api <json from the X API, as second-brain-push x-api sends it>")
        (println "       snabb import-x linear <linear_twitter.txt>"))
      (System/exit 1))
    (prn ((importers kind) path))))
