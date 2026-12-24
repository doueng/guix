(ns socratic.subjects
  "Subjects on disk: subjects/<id>.edn, built by an importer. The text is
  served to the phone once and cached; the tutor gets it in its prompt."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [socratic.refs :as refs]))

(defonce ^:private cache (atom {}))

(defn- digest
  "A short SHA-256 of S, hex."
  [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 16)))

(defn dir [] (or (System/getenv "SOCRATIC_SUBJECTS") "subjects"))

(defn ids []
  (sort (for [f (fs/glob (dir) "*.edn")
              :let [n (str (fs/file-name f))]
              :when (not (re-find #"\.meta\.edn$" n))]
          (subs n 0 (- (count n) 4)))))

(defn subject
  "The subject with ID, its ref index under :idx and under :version a digest
  of its text, which tells the phone when its cached copy is stale; or nil."
  [id]
  (or (get @cache id)
      (when (some #{id} (ids))
        (let [s (edn/read-string (slurp (str (fs/path (dir) (str id ".edn")))))
              s (assoc s :idx (refs/index (:lines s)) :version (digest (pr-str (:lines s))))]
          (swap! cache assoc id s)
          s))))

(defn summary
  "The subject without its text."
  [s]
  (dissoc s :lines :idx))
