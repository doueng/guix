(ns brain.github
  "Import starred GitHub repos from the JSON of
  `gh api -H Accept:application/vnd.github.star+json user/starred`, where each
  entry may also carry its README text under readme."
  (:require [babashka.fs :as fs]
            [brain.chrome :as chrome]
            [brain.db :as db]
            [brain.enrich :as enrich]
            [brain.url :as url]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.time Instant)))

(defn- epoch [timestamp]
  (try (some-> timestamp Instant/parse .getEpochSecond) (catch Exception _ nil)))

(defn- text [s]
  (when-not (str/blank? s) (subs s 0 (min enrich/max-text (count s)))))

(defn- star-save [{:keys [starred_at readme] {:keys [full_name html_url topics language] :as repo} :repo}]
  (let [description (text (:description repo))
        readme (text readme)]
    {:norm-url (url/normalize html_url) :url html_url
     :title (if description (str full_name ": " description) full_name)
     :site (url/site html_url) :kind "repo" :source "github-star" :folder ""
     :saved-at (epoch starred_at)
     :description description
     :body (or readme description)
     :replace-body? (some? readme)
     :tags (->> (cons language topics) (remove str/blank?) (map chrome/tag) distinct)
     :tag-origin "github"
     :meta-json (json/generate-string
                 {:full_name full_name :stars (:stargazers_count repo) :language language
                  :topics (vec topics) :homepage (not-empty (:homepage repo))
                  :archived (boolean (:archived repo)) :pushed_at (:pushed_at repo)})}))

(defn saves
  "The saves in the parsed export. An entry without a repo address is dropped."
  [stars]
  (for [star stars :when (url/normalize (get-in star [:repo :html_url]))]
    (star-save star)))

(defn import! [path]
  (let [copy (db/snapshot! "github" path ".json")
        found (saves (json/parse-string (slurp copy) true))]
    (assoc (db/record-saves! found) :read (count found) :snapshot copy)))

(defn main [& _]
  (let [[path] *command-line-args*]
    (when-not (and path (fs/exists? path))
      (binding [*out* *err*] (println "usage: snabb import-github starred.json"))
      (System/exit 1))
    (prn (import! path))))
