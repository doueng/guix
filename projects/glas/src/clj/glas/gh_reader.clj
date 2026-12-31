#!/usr/bin/env snabb
;; GLAS Tier-2 native client: GitHub notifications reader.
;; `gh_reader.clj notifications.json out.html` (or `--live out.html`, which asks `gh api notifications`)
;; writes a local HTML page that docs_reader lays out and rasterises with glas's own glyph pipeline,
;; so the page never loads the open web: only GitHub's JSON, escaped, ever reaches the renderer.

(require '[clojure.data.json :as json]
         '[clojure.string :as str])

(defn esc
  "Escape text for HTML. Titles are written by strangers, so every field goes through here."
  [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn web-url
  "Map the API url GitHub gives for a subject to the page a person would open.
  Anything that is not an api.github.com repo url falls back to the repository page."
  [{:strs [subject repository]}]
  (let [api (get subject "url")
        m (when api (re-matches #"https://api\.github\.com/repos/([^/]+/[^/]+)/(pulls|issues|commits|releases)/([^/?#]+)" api))
        fallback (str "https://github.com/" (get repository "full_name"))]
    (if m
      (let [[_ repo kind id] m
            seg ({"pulls" "pull" "issues" "issues" "commits" "commit" "releases" "releases"} kind)]
        (if (= kind "releases")
          (str "https://github.com/" repo "/releases")
          (str "https://github.com/" repo "/" seg "/" id)))
      fallback)))

(defn render-html
  "Notifications (as parsed from `gh api notifications`) to one HTML document, unread first."
  [notes]
  (let [sorted (sort-by (fn [n] [(if (get n "unread") 0 1)]) notes)
        unread (count (filter #(get % "unread") notes))]
    (str "<!doctype html><html><head><title>GitHub notifications</title>"
         "<style>body{margin:24px;font-size:16px}h1{font-size:2rem}h2{font-size:1.1rem}p{margin:4px 0}</style></head><body>"
         "<h1>GitHub notifications</h1><p>" unread " unread of " (count notes) "</p>"
         (apply str
                (for [n sorted
                      :let [s (get n "subject") r (get n "repository")]]
                  (str "<h2>" (if (get n "unread") "* " "") (esc (get r "full_name")) "</h2>"
                       "<p><a href=\"" (esc (web-url n)) "\">" (esc (get s "title")) "</a></p>"
                       "<p>" (esc (get s "type")) " - " (esc (get n "reason")) " - " (esc (get n "updated_at")) "</p>")))
         "</body></html>")))

(defn -main [& args]
  (let [[src out] args
        text (if (= src "--live")
               (:out ((requiring-resolve 'babashka.process/sh) {:out :string} "gh" "api" "notifications"))
               (slurp src))]
    (spit out (render-html (json/read-str text)))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
