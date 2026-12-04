(ns jobhunt.cv
  "The person's CV (~/projects/cv/cv.org, or JOBHUNT_CV) as data: its
  bullets, which become a role's proof lines, and its whole text, which says
  what the person has."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn cv-path []
  (or (System/getenv "JOBHUNT_CV") (str (fs/expand-home "~/projects/cv/cv.org"))))

(defn- first-sentence
  "A bullet's first sentence, so a proof line stays one line."
  [s]
  (let [s (str/trim s)
        m (re-find #"^.+?[.!?](?=\s|$)" s)]
    (or m s)))

(defn parse
  "{:bullets [..] :text \"..\"} from cv.org's text. Bullets are the `- `
  lines and the project paragraphs, each cut to its first sentence."
  [org]
  (let [lines (str/split-lines org)
        bullets (keep #(when-let [[_ b] (re-find #"^\s*- (.+)$" %)] (first-sentence b)) lines)
        projects (->> (partition-by #(str/starts-with? % "** ") lines)
                      (partition 2 1)
                      (keep (fn [[h body]]
                              (when (str/starts-with? (first h) "** ")
                                (some #(when (re-find #"^[A-Z]" %) (first-sentence %)) body)))))]
    {:bullets (vec (distinct (concat bullets projects)))
     :text (str/lower-case org)}))

(defn load-cv [] (parse (slurp (cv-path))))
