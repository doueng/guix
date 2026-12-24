(ns brain.html
  "Import a Netscape bookmarks file (Bookmarks.html), the format Safari,
  Firefox and every other browser export."
  (:require [babashka.fs :as fs]
            [brain.chrome :as chrome]
            [brain.db :as db]
            [brain.url :as url]
            [clojure.string :as str]))

(defn unescape [s]
  (-> (str s)
      (str/replace #"&#(?:[xX]([0-9a-fA-F]{1,6})|(\d{1,7}));"
                   (fn [[whole hex dec]]
                     (let [cp (if hex (Long/parseLong hex 16) (parse-long dec))]
                       (if (and (pos? cp) (Character/isValidCodePoint cp))
                         (String. (Character/toChars cp))
                         whole))))
      (str/replace "&lt;" "<") (str/replace "&gt;" ">") (str/replace "&quot;" "\"")
      (str/replace "&#39;" "'") (str/replace "&apos;" "'") (str/replace "&amp;" "&")))

(defn- attr [attrs k]
  (some-> (re-find (re-pattern (str "(?i)\\b" k "\\s*=\\s*\"([^\"]*)\"")) attrs) second unescape))

(def ^:private token
  #"(?is)<H3[^>]*>(.*?)</H3>|<A\s([^>]*)>(.*?)</A>|<(DL)\b[^>]*>|</(DL)>")

(defn saves
  "The saves in the text of a bookmarks file, each under SOURCE."
  [source text]
  (loop [[[_ folder attrs title open close] & more] (re-seq token text)
         path [] pending nil depth [] out []]
    (cond
      (and (nil? folder) (nil? attrs) (nil? open) (nil? close)) out
      folder (recur more path (str/trim (unescape folder)) depth out)
      ;; A list opens: it belongs to the heading before it, if any.
      open (recur more (if pending (conj path pending) path) nil (conj depth (boolean pending)) out)
      close (recur more (if (peek depth) (pop path) path) nil (if (seq depth) (pop depth) depth) out)
      :else
      (let [href (attr attrs "HREF")
            norm (url/normalize href)]
        (recur more path nil depth
               (cond-> out
                 norm (conj {:norm-url norm :url href :title (str/trim (unescape title))
                             :site (url/site href) :kind (url/kind href)
                             :source source :folder (str/join "/" path)
                             :saved-at (some-> (attr attrs "ADD_DATE") parse-long (#(when (pos? %) %)))
                             :tags (remove str/blank? (map chrome/tag path))})))))))

(defn import!
  [source path]
  (let [copy (db/snapshot! source path ".html")
        found (saves source (slurp copy))]
    (assoc (db/record-saves! found) :read (count found) :snapshot copy)))

(defn main [& _]
  (let [[path source] *command-line-args*]
    (when-not (and path (fs/exists? path))
      (binding [*out* *err*] (println "usage: snabb import-html Bookmarks.html [source, default safari]"))
      (System/exit 1))
    (prn (import! (or source "safari") path))))
