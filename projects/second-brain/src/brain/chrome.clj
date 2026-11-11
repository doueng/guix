(ns brain.chrome
  "Import Chrome's bookmarks JSON. The profile is only read: the file is
  copied to data/raw/chrome first, and the copy is what gets parsed."
  (:require [babashka.fs :as fs]
            [brain.db :as db]
            [brain.url :as url]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def profile
  (str (System/getProperty "user.home")
       "/.var/app/com.google.Chrome/config/google-chrome/Default/"))

(defn default-path
  "Chrome keeps bookmarks in AccountBookmarks when they live in the Google
  account and in Bookmarks when they are local."
  []
  (first (filter fs/exists? [(str profile "AccountBookmarks") (str profile "Bookmarks")])))

(defn- epoch
  "Chrome's microseconds since 1601 as epoch seconds."
  [date-added]
  (when-let [us (some-> date-added str parse-long)]
    (when (pos? us) (- (quot us 1000000) 11644473600))))

(defn tag
  "A folder name as a tag."
  [folder]
  (-> folder str/trim str/lower-case (str/replace #"\s+" "-")))

(defn- walk [source path node]
  (case (:type node)
    "url" (when-let [norm (url/normalize (:url node))]
            [{:norm-url norm :url (:url node) :title (:name node)
              :site (url/site (:url node)) :kind (url/kind (:url node))
              :source source :folder (str/join "/" path)
              :saved-at (epoch (:date_added node))
              :tags (remove str/blank? (map tag path))}])
    "folder" (mapcat #(walk source (conj path (:name node)) %) (:children node))
    nil))

(defn saves
  "The saves in a parsed bookmarks file. Bookmarks under the mobile root
  came from the phone."
  [bookmarks]
  (for [[root node] (:roots bookmarks)
        :when (map? node)
        child (:children node)
        save (walk (if (= root :synced) "chrome-mobile" "chrome") [] child)]
    save))

(defn snapshot!
  "Copy PATH into RAW-DIR under its content hash and return the copy."
  [path raw-dir]
  (let [bytes (fs/read-all-bytes path)
        sha (apply str (map #(format "%02x" %)
                            (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)))
        dest (fs/path raw-dir (str (subs sha 0 16) ".json"))]
    (fs/create-dirs raw-dir)
    (when-not (fs/exists? dest) (fs/write-bytes dest bytes))
    (str dest)))

(defn import!
  [path]
  (let [copy (snapshot! path (fs/path (or (fs/parent db/*db*) ".") "raw" "chrome"))
        found (saves (json/parse-string (slurp copy) true))]
    (assoc (db/record-saves! found) :read (count found) :snapshot copy)))

(defn main [& _]
  (let [path (or (first *command-line-args*) (default-path))]
    (when-not (and path (fs/exists? path))
      (binding [*out* *err*] (println "import-chrome: no bookmarks file at" path))
      (System/exit 1))
    (prn (import! path))))
