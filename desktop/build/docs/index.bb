#!/usr/bin/env snabb
(ns docs-index
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def repo-root
  (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))

(def docs-dir (str repo-root "/docs"))
(def out-path (str docs-dir "/index.html"))

(def essential-order
  ["make-commands.html"
   "reloading.html"
   "guix-setup-explained.html"
   "system-explained.html"
   "guix-explained.html"
   "guix-builder-explained.html"
   "remote-builder-plan.html"
   "test-display.html"
   "testing-explained.html"
   "observability.html"
   "input-stack.html"
   "brygga.html"
   "design-tokens.html"
   "keybindings.html"])

(defn html-escape [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn html-unescape [s]
  (-> (str s)
      (str/replace "&amp;" "&")
      (str/replace "&lt;" "<")
      (str/replace "&gt;" ">")
      (str/replace "&quot;" "\"")
      (str/replace "&#39;" "'")
      (str/replace "&mdash;" "\u2014")
      (str/replace "&ndash;" "\u2013")
      (str/replace "&nbsp;" " ")))

(defn extract-meta [path rel]
  (let [head (let [s (slurp (str path))]
               (subs s 0 (min (count s) 16384)))
        title (some-> (re-find #"(?is)<title[^>]*>(.*?)</title>" head)
                      second
                      (str/replace #"\s+" " ")
                      str/trim
                      html-unescape)
        desc (or (some-> (re-find #"(?is)<meta\s+[^>]*name=[\"']?description[\"']?[^>]*content=[\"']([^\"']+)[\"']" head)
                         second
                         (str/replace #"\s+" " ")
                         str/trim
                         html-unescape)
                 (some-> (re-find #"(?is)<meta\s+[^>]*content=[\"']([^\"']+)[\"'][^>]*name=[\"']?description[\"']?" head)
                         second
                         (str/replace #"\s+" " ")
                         str/trim
                         html-unescape))]
    {:href rel
     :file (fs/file-name path)
     :title (if (str/blank? title) rel title)
     :desc desc}))

(defn collect-docs [dir prefix exclude]
  (->> (when (fs/exists? dir) (fs/glob dir "*.html"))
       (map str)
       sort
       (remove #(exclude (fs/file-name %)))
       (map #(extract-meta % (str prefix (fs/file-name %))))
       vec))

(defn render-rows [docs]
  (str/join
   "\n"
   (for [{:keys [href title desc]} docs]
     (str "<tr><td><a href=\"" (html-escape href) "\">" (html-escape title) "</a>"
          "<br><span class=file>" (html-escape href) "</span></td>"
          "<td>" (if (str/blank? desc) "" (html-escape desc)) "</td></tr>"))))

(defn render-html [active archived]
  (let [by-file (into {} (map (juxt :file identity) active))
        essential (vec (keep by-file essential-order))
        essential-set (set (map :file essential))
        other (vec (remove #(essential-set (:file %)) active))]
    (str
     "<!doctype html>\n"
     "<html lang=en><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>\n"
     "<meta name=\"description\" content=\"Index of architecture guides, explainers, and archived notes in ~/guix/docs\">\n"
     "<title>Guix docs index</title>\n"
     "<link rel=\"stylesheet\" href=\"assets/tufte-fonts.css\">\n"
     "<style>\n"
     ":root{--ink:#33302e;--soft:#66605c;--rule:#ccc1b7;--faint:#e6d9ce;--link:#0d7680;--paper:#fff1e5;\n"
     " --serif:'Source Serif 4',Georgia,'Noto Serif','DejaVu Serif',serif;\n"
     " --display:'Newsreader Display','Source Serif 4',Georgia,serif;\n"
     " --mono:'JetBrains Mono',Consolas,Menlo,'Liberation Mono',monospace}\n"
     "*{box-sizing:border-box}\n"
     "html{font-size:15px}\n"
     "body{margin:0 auto;max-width:1080px;padding:0 1.5rem 4rem;background:var(--paper);color:var(--ink);font-family:var(--serif)}\n"
     "h1{font-family:var(--display);font-weight:400;font-size:2.8rem;line-height:1.05;margin:2.5rem 0 .4rem}\n"
     "h2{font-weight:400;font-style:italic;font-size:1.7rem;margin:2.2rem 0 .6rem}\n"
     ".subtitle{font-style:italic;font-size:1.25rem;color:var(--soft);margin:0 0 1.5rem}\n"
     ".nav{font-size:1rem;margin:0 0 1.5rem;color:var(--soft)}\n"
     ".nav a{margin-right:1.2rem}\n"
     "a{color:var(--link);text-underline-offset:.12em;text-decoration-thickness:.05em}a:hover{color:var(--ink)}\n"
     "table{width:100%;border-collapse:collapse;font-size:1.02rem;line-height:1.35}\n"
     "th{font-weight:400;font-style:italic;text-align:left;border-bottom:1px solid var(--ink);padding:.3rem 1rem .3rem 0}\n"
     "td{padding:.45rem 1rem .45rem 0;vertical-align:top;border-bottom:1px solid var(--faint)}\n"
     "td:first-child{width:38%}\n"
     ".file{font-family:var(--mono);font-size:.78rem;color:var(--soft)}\n"
     "footer{margin-top:2.5rem;padding-top:.8rem;border-top:1px solid var(--rule);font-size:.9rem;color:var(--soft)}\n"
     "code{font-family:var(--mono);font-size:.85em}\n"
     "</style></head>\n"
     "<body><article>\n"
     "<h1>~/guix docs</h1>\n"
      "<p class=subtitle>" (count active) " active guides and explainers, " (count archived) " archived notes.</p>\n"
      "<p>The compositor is segel, and roder handles input. Hyprland, Dusk, kanata and hyprkan are gone (T341). Pages written before that open with a <b>History</b> note, so their Hyprland details describe the setup of that time.</p>\n"
     "<p class=nav><a href='#start'>Start here (" (count essential) ")</a>"
     "<a href='#all'>More guides &amp; explainers (" (count other) ")</a>"
     "<a href='#archive'>Archive (" (count archived) ")</a></p>\n"
     "<section id=start>\n"
     "<h2>Start here</h2>\n"
     "<table>\n<tr><th>Document</th><th>Summary</th></tr>\n"
     (render-rows essential) "\n"
     "</table>\n</section>\n"
     "<section id=all>\n"
     "<h2>More guides &amp; explainers</h2>\n"
     "<table>\n<tr><th>Document</th><th>Summary</th></tr>\n"
     (render-rows other) "\n"
     "</table>\n</section>\n"
     "<section id=archive>\n"
     "<h2>Archive (historical &amp; point-in-time)</h2>\n"
     "<table>\n<tr><th>Document</th><th>Summary</th></tr>\n"
     (render-rows archived) "\n"
     "</table>\n</section>\n"
     "<footer>Generated by <code>snabb desktop/build/docs/index.bb</code>.</footer>\n"
     "</article></body></html>\n")))

(defn -main [& args]
  (let [check? (some #(= "--check" %) args)
        active (collect-docs docs-dir "" #{"index.html"})
        archived (collect-docs (str docs-dir "/archive") "archive/" #{})
        html (render-html active archived)]
    (if check?
      (if (and (fs/exists? out-path) (= (slurp out-path) html))
        (println "ok: docs/index.html is up to date (" (count active) "active," (count archived) "archived )")
        (do
          (binding [*out* *err*]
            (println "FAIL: docs/index.html is out of date; run: snabb desktop/build/docs/index.bb"))
          (System/exit 1)))
      (do
        (spit out-path html)
        (println "Wrote docs/index.html (" (count active) "active," (count archived) "archived )")))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
