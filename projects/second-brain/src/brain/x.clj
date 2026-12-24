(ns brain.x
  "Import saves from X. Likes come from the data archive's like.js (or the
  archive zip). Bookmarks are not in the archive, so they come from the JSON
  that tools/x-export.js downloads in the person's own browser."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [brain.db :as db]
            [brain.url :as url]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.time Instant)))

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

(defn import-likes! [path]
  (let [copy (db/snapshot! "x-likes" (like-js path) ".js")
        found (like-saves (slurp copy))]
    (assoc (db/record-saves! found) :read (count found) :snapshot copy)))

(defn import-export! [path]
  (let [copy (db/snapshot! "x-export" path ".json")
        found (export-saves (json/parse-string (slurp copy) true))]
    (assoc (db/record-saves! found) :read (count found) :snapshot copy)))

(defn main [& _]
  (let [[kind path] *command-line-args*]
    (when-not (and (#{"likes" "export"} kind) path (fs/exists? path))
      (binding [*out* *err*]
        (println "usage: snabb import-x likes <like.js or archive.zip>")
        (println "       snabb import-x export <x-bookmarks.json from tools/x-export.js>"))
      (System/exit 1))
    (prn (if (= kind "likes") (import-likes! path) (import-export! path)))))
