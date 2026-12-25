(ns brain.github-test
  (:require [babashka.fs :as fs]
            [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.enrich :as enrich]
            [brain.github :as github]
            [brain.props :as props]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def gen-text
  (gen/elements [nil "" "  " "Plain words" "It's \"quoted\"; DROP TABLE items;--" "caf\u00e9 \ud83e\udde0 \u7b14\u8bb0"
                 "line\nline" "<b>&amp;</b>"]))

(def gen-readme
  (gen/frequency [[3 gen-text] [2 (gen/fmap #(str "# Version " %) gen/nat)]
                  [1 (gen/fmap #(str/join (repeat % "r")) (gen/elements [199999 200000 200001]))]]))

(def gen-star
  (gen/let [n (gen/choose 0 4)
            star (gen/hash-map :description gen-text :readme gen-readme
                               :topics (gen/vector (gen/elements ["cli" "Zig" "zig" "jupyter-notebook" "\u00e5"]) 0 4)
                               :language (gen/elements [nil "Zig" "C++" "Jupyter Notebook"])
                               :stars (gen/elements [0 1 99999]) :archived gen/boolean
                               :homepage (gen/elements [nil "" "https://home.example"])
                               :address? (gen/frequency [[9 (gen/return true)] [1 (gen/return false)]]))]
    (assoc star :n n)))

(def gen-exports (gen/vector (gen/vector-distinct-by :n gen-star {:max-elements 5}) 1 4))

(defn- entry [{:keys [n description readme topics language stars archived homepage address?]}]
  (cond-> {:starred_at (str "2026-01-0" (inc n) "T00:00:00Z")
           :repo {:id n :full_name (str "own/r" n) :html_url (when address? (str "https://github.com/own/r" n))
                  :description description :topics topics :language language :stargazers_count stars
                  :archived archived :homepage homepage :pushed_at "2026-02-02T00:00:00Z" :forks_url "noise"}}
    readme (assoc :readme readme)))

(defn- import! [stars]
  (fs/with-temp-dir [dir {}]
    (let [file (str (fs/path dir "stars.json"))]
      (spit file (json/generate-string (map entry stars)))
      (github/import! file))))

(defn- present [s] (when-not (str/blank? s) s))

(defn- step
  "The model: what each repo should hold after one more export."
  [model {:keys [n description readme topics language stars archived homepage address?]}]
  (if-not address?
    model
    (let [old (model n)
          readme (some-> (present readme) (as-> r (subs r 0 (min 200000 (count r)))))]
      (when (and old readme (not= readme (:body old))) (props/reached! :readme-replaced))
      (when (and (:readme? old) (not readme)) (props/reached! :readme-kept))
      (when (and (nil? readme) (nil? old) (present description)) (props/reached! :description-is-body))
      (assoc model n
             {:title (or (:title old) (if (present description) (str "own/r" n ": " description) (str "own/r" n)))
              :kind "repo"
              :added_at (+ 1767225600 (* 86400 n))
              :description (or (present description) (:description old))
              :readme? (or (some? readme) (:readme? old))
              :body (or readme (:body old) (present description))
              :tags (into (or (:tags old) #{})
                          (map #(str/replace (str/lower-case %) " " "-") (remove nil? (conj topics language))))
              :meta {"full_name" (str "own/r" n) "stars" stars "language" language "topics" topics
                     "homepage" (present homepage) "archived" archived "pushed_at" "2026-02-02T00:00:00Z"}}))))

(defn- stored []
  (into {}
        (for [it (db/query "SELECT * FROM items")]
          [(parse-long (subs (:url it) (count "https://github.com/own/r")))
           (assoc (select-keys it [:title :kind :added_at :description :body])
                  :tags (set (map :tag (db/query (str "SELECT tag FROM tags WHERE origin = 'github' AND item_id = " (:id it)))))
                  :meta (json/parse-string (:meta_json it)))])))

(deftest exports-round-trip
  (is (props/check
       "every starred repo is stored as the exports describe it" 40
       [:readme-replaced :readme-kept :description-is-body]
       (prop/for-all [exports gen-exports]
         (with-db
           (db/init!)
           (loop [model {} [stars & more] exports]
             (import! stars)
             (let [model (reduce step model stars)]
               (cond
                 (not= (stored) (update-vals model #(dissoc % :readme?))) false
                 (seq (enrich/pending 100 0)) false
                 more (recur model more)
                 :else (= 0 (:new-saves (import! stars)))))))))))
