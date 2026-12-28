#!/usr/bin/env snabb
(ns docs-index
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def repo-root
  (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))

(def docs-dir (str repo-root "/docs"))
(def out-path (str docs-dir "/index.html"))

(def max-active-bytes (* 200 1024))

(def valid-kinds #{"guide" "explainer" "design" "widget"})

(def guide-order
  ["make-commands.html"
   "reloading.html"
   "observability.html"
   "bygg.html"
   "input-stack.html"
   "test-display.html"
   "self-healing.html"
   "utkik-cutover.html"
   "wifi.html"
   "yt-play.html"
   "beatdrop.html"
   "post-quantum.html"
   "jobhunt.html"
   "colab-cli.html"])

(def explainer-order
  ["system-explained.html"
   "runtime-explained.html"
   "terminal-stack-explained.html"
   "guix-setup-explained.html"
   "guix-builder-explained.html"
   "zig-explained.html"
   "guix-explained.html"
   "testing-explained.html"
   "pbt-guide.html"
   "agentic-pbt.html"
   "varv-explained.html"
   "quint-explained.html"
   "io-uring.html"
   "unified-memory.html"
   "zig-dod.html"
   "zig-simd.html"
   "zig-perf-tooling.html"
   "kernel-optimizations-explained.html"
   "continuation-vs-compaction.html"])

(def generated-guides
  [{:href "../desktop/configs/keybindings/reference.html"
    :file "desktop/configs/keybindings/reference.html"
    :title "Keybindings reference (generated)"
    :desc "Every live leader, palette, segel, roder and Vimium binding, generated from leader.edn and checked by lint."
    :kind "guide"
    :status "generated"}])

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

(defn extract-metas [head]
  (into {}
        (for [tag (re-seq #"(?is)<meta\s[^>]*>" head)
              :let [attr (fn [k]
                           (some->> (re-find (re-pattern (str "(?is)\\b" k "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")) tag)
                                    rest
                                    (some identity)))
                    n (some-> (attr "name") str/lower-case)
                    v (some-> (attr "content") (str/replace #"\s+" " ") str/trim html-unescape)]
              :when (and n (some? v))]
          [n v])))

(defn infer-kind [file]
  (cond
    (str/ends-with? file "-design.html") "design"
    (str/ends-with? file "-explained.html") "explainer"
    :else "guide"))

(defn extract-meta [path rel]
  (let [head (let [s (slurp (str path))]
               (subs s 0 (min (count s) 16384)))
        title (some-> (re-find #"(?is)<title[^>]*>(.*?)</title>" head)
                      second
                      (str/replace #"\s+" " ")
                      str/trim
                      html-unescape)
        metas (extract-metas head)
        file (str (fs/file-name path))
        raw-kind (some-> (metas "doc-kind") str/lower-case)]
    {:href rel
     :file file
     :size (fs/size path)
     :title (if (str/blank? title) rel title)
     :desc (metas "description")
     :varv-doc (or (metas "varv-doc") (metas "bbh-doc"))
     :raw-kind raw-kind
     :kind (if (valid-kinds raw-kind) raw-kind (infer-kind file))
     :status (some-> (metas "doc-status") str/lower-case not-empty)}))

(defn collect-docs [dir prefix exclude]
  (->> (when (fs/exists? dir) (fs/glob dir "*.html"))
       (map str)
       sort
       (remove #(exclude (str (fs/file-name %))))
       (map #(extract-meta % (str prefix (fs/file-name %))))
       vec))

(defn active-problems [active]
  (vec
   (for [{:keys [file size desc varv-doc raw-kind]} active
         prob (concat
               (when (str/blank? desc)
                 [(str "docs/" file ": missing <meta name=\"description\" content=\"...\">")])
               (when (nil? varv-doc)
                 [(str "docs/" file ": missing <meta name=\"varv-doc\" content=\"...\"> (invisible in phone/Tern Docs)")])
               (when-not (valid-kinds raw-kind)
                 [(str "docs/" file ": missing or invalid <meta name=\"doc-kind\" content=\"guide|explainer|design|widget\">")])
               (when (> size max-active-bytes)
                 [(str "docs/" file ": " (quot size 1024) " KB exceeds " (quot max-active-bytes 1024)
                       " KB active-doc cap (move large snapshots/galleries to docs/archive/ or workflow evidence/)")]))]
     prob)))

(defn order-docs [docs preferred]
  (let [by-file (into {} (map (juxt :file identity) docs))
        first-group (vec (keep by-file preferred))
        seen (set (map :file first-group))
        rest-group (vec (remove #(seen (:file %)) docs))]
    (into first-group rest-group)))

(defn render-rows [docs]
  (str/join
   "\n"
   (for [{:keys [href file title desc status]} docs]
     (str "<tr><td><a href=\"" (html-escape href) "\">" (html-escape title) "</a>"
          (when status (str " <span class=badge>" (html-escape status) "</span>"))
          "<br><span class=file>" (html-escape (or file href)) "</span></td>"
          "<td>" (if (str/blank? desc) "" (html-escape desc)) "</td></tr>"))))

(defn render-html [active archived]
  (let [guides (into (order-docs (filter #(= "guide" (:kind %)) active) guide-order)
                     generated-guides)
        explainers (order-docs (filter #(= "explainer" (:kind %)) active) explainer-order)
        designs (vec (filter #(= "design" (:kind %)) active))
        widgets (vec (filter #(= "widget" (:kind %)) active))]
    (str
     "<!doctype html>\n"
     "<html lang=en><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>\n"
     "<meta name=\"description\" content=\"Index of living guides, evergreen explainers, architecture designs, and archived notes in ~/guix/docs\">\n"
     "<title>Guix docs index</title>\n"
     "<link rel=\"stylesheet\" href=\"assets/tufte-fonts.css\">\n"
     "<style>\n"
     ":root{--ink:#33302e;--soft:#66605c;--rule:#ccc1b7;--faint:#e6d9ce;--link:#0d7680;--paper:#fff1e5;\n"
     " --serif:'Source Serif 4',Georgia,'Noto Serif',serif;\n"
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
     ".badge{display:inline-block;font-family:var(--mono);font-size:.7rem;padding:.05rem .35rem;border:1px solid var(--rule);border-radius:3px;color:var(--soft);vertical-align:1px}\n"
     "footer{margin-top:2.5rem;padding-top:.8rem;border-top:1px solid var(--rule);font-size:.9rem;color:var(--soft)}\n"
     "code{font-family:var(--mono);font-size:.85em}\n"
     "</style></head>\n"
     "<body><article>\n"
     "<h1>~/guix docs</h1>\n"
     "<p class=subtitle>" (count active) " active docs (" (count guides) " guides, " (count explainers) " explainers, " (count designs) " designs"
     (when (seq widgets) (str ", " (count widgets) " widgets")) "), " (count archived) " archived notes.</p>\n"
     "<p>Human-facing HTML library for this M1 Guix setup (compositor: segel, input: roder, multiplexer: kaj). "
     "One-off thread reports and benchmarks live in workflow <code>evidence/</code> or <code>/tmp/</code> rather than here; "
     "in-flight design specs live in <code>~/.local/share/utkik/specs</code>.</p>\n"
     "<p class=nav><a href='#guides'>Living guides (" (count guides) ")</a>"
     "<a href='#explainers'>Evergreen explainers (" (count explainers) ")</a>"
     "<a href='#designs'>Architecture designs (" (count designs) ")</a>"
     (when (seq widgets) (str "<a href='#widgets'>Interactive widgets (" (count widgets) ")</a>"))
     "<a href='#archive'>Archive (" (count archived) ")</a></p>\n"
     "<section id=guides>\n"
     "<h2>Living guides</h2>\n"
     "<table>\n<tr><th>Document</th><th>Summary</th></tr>\n"
     (render-rows guides) "\n"
     "</table>\n</section>\n"
     "<section id=explainers>\n"
     "<h2>Evergreen explainers</h2>\n"
     "<table>\n<tr><th>Document</th><th>Summary</th></tr>\n"
     (render-rows explainers) "\n"
     "</table>\n</section>\n"
     "<section id=designs>\n"
     "<h2>Architecture designs</h2>\n"
     "<table>\n<tr><th>Document</th><th>Summary</th></tr>\n"
     (render-rows designs) "\n"
     "</table>\n</section>\n"
     (when (seq widgets)
       (str "<section id=widgets>\n"
            "<h2>Interactive widgets</h2>\n"
            "<table>\n<tr><th>Document</th><th>Summary</th></tr>\n"
            (render-rows widgets) "\n"
            "</table>\n</section>\n"))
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
      (let [probs (cond-> (active-problems active)
                    (or (not (fs/exists? out-path)) (not= (slurp out-path) html))
                    (conj "docs/index.html is out of date; run: snabb desktop/build/docs/index.bb"))]
        (if (empty? probs)
          (println "ok: docs/index.html is up to date (" (count active) "active," (count archived) "archived )")
          (do
            (binding [*out* *err*]
              (doseq [p probs] (println "FAIL:" p)))
            (System/exit 1))))
      (do
        (spit out-path html)
        (println "Wrote docs/index.html (" (count active) "active," (count archived) "archived )")))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
