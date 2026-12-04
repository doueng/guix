(ns jobhunt.sources
  "Where new roles come from. Public job-board APIs and RSS only: each
  company's Greenhouse, Lever or Ashby board, Remotive, We Work Remotely, and
  Hacker News' monthly Who is hiring thread through the Algolia HN API.
  Each parse-* function turns one response into roles:
  {:company :role :url :location :remote? :pay :text :posted :source}."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

;; curl, not babashka.http-client: fastbb's client aborts on some Ashby
;; boards (T313).
(defn fetch [url]
  (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true :in ""}
                                        "curl" "-fsSL" "--compressed" "--max-time" "40"
                                        "-A" "jobhunt/1 (personal job search; +https://github.com/doueng)" url)]
    (if (zero? exit) out (throw (ex-info (str "fetch failed: " url " " (str/trim err)) {:url url})))))

(defn fetch-json [url] (json/parse-string (fetch url) true))

(def entities {"&amp;" "&" "&lt;" "<" "&gt;" ">" "&quot;" "\"" "&#39;" "'" "&#x27;" "'" "&#x2F;" "/" "&nbsp;" " " "&apos;" "'"})

(defn unescape [s]
  (-> (str s)
      (str/replace #"&(amp|lt|gt|quot|apos|nbsp|#39|#x27|#x2F);" #(get entities (first %) (first %)))
      (str/replace #"&#(\d+);" #(str (char (parse-long (second %)))))))

(defn html->text
  "Plain text from HTML: block ends become line breaks, tags go, entities
  are decoded. Greenhouse escapes its HTML once more, so unescape first."
  [html]
  (-> (str html)
      unescape
      (str/replace #"(?i)<\s*(br|p|/p|/li|/h\d|/div)(\s[^>]*)?\s*/?>" "\n")
      (str/replace #"(?i)<li[^>]*>" "• ")
      (str/replace #"<[^>]+>" " ")
      unescape
      (str/replace #"[ \t]+" " ")
      (str/replace #"[ \t]*\n[ \t]*" "\n")
      (str/replace #"\n\s*\n+" "\n")
      str/trim))

(def pay-re #"(?:[£$€]\s?\d[\d,.]*\s?[kK]?(?:\s?(?:-|–|to)\s?[£$€]?\s?\d[\d,.]*\s?[kK]?)?)")

(defn find-pay
  "The first salary in a text that reads as a year's pay, such as £90k–£120k
  or $150,000; an hourly rate or a stray $130 is not one."
  [text]
  (some->> (re-seq pay-re (str text))
           (filter #(re-find #"\d{2,3}\s?[kK]\b|\d{2,3},\d{3}|\d{5,}" %))
           first str/trim))

(defn- remote-word? [s] (boolean (re-find #"(?i)remote" (str s))))

(defn parse-ashby [company body]
  (for [j (:jobs body)
        :when (not (false? (:isListed j)))]
    {:company company
     :role (:title j)
     :url (:jobUrl j)
     :location (str/join "; " (remove str/blank? (cons (:location j) (map :location (:secondaryLocations j)))))
     :remote? (or (true? (:isRemote j)) (= "Remote" (:workplaceType j)))
     :pay (or (get-in j [:compensation :compensationTierSummary])
              (get-in j [:compensation :scrapeableCompensationSalarySummary])
              (find-pay (:descriptionPlain j)))
     :text (:descriptionPlain j)
     :posted (some-> (:publishedAt j) (subs 0 10))
     :source "Company board"}))

(defn parse-greenhouse [company body]
  (for [j (:jobs body)
        :let [text (html->text (:content j))]]
    {:company company
     :role (:title j)
     :url (:absolute_url j)
     :location (get-in j [:location :name])
     :remote? (remote-word? (get-in j [:location :name]))
     :pay (find-pay text)
     :text text
     :posted (some-> (or (:first_published j) (:updated_at j)) (subs 0 10))
     :source "Company board"}))

(defn parse-lever [company body]
  (for [j body
        :let [lists (str/join "\n" (for [l (:lists j)] (str (:text l) "\n" (html->text (:content l)))))
              text (str (:descriptionPlain j) "\n" lists "\n" (:additionalPlain j))
              sr (:salaryRange j)]]
    {:company company
     :role (:text j)
     :url (:hostedUrl j)
     :location (str/join "; " (remove str/blank? (cons (get-in j [:categories :location]) (get-in j [:categories :allLocations]))))
     :remote? (= "remote" (:workplaceType j))
     :pay (if sr (str (:currency sr) " " (:min sr) "–" (:max sr)) (find-pay text))
     :text text
     :posted (some-> (:createdAt j) (java.time.Instant/ofEpochMilli) str (subs 0 10))
     :source "Company board"}))

(defn parse-remotive [body]
  (for [j (:jobs body)
        :let [text (html->text (:description j))]]
    {:company (:company_name j)
     :role (:title j)
     :url (:url j)
     :location (str "Remote: " (:candidate_required_location j))
     :remote? true
     :pay (not-empty (:salary j))
     :text text
     :posted (some-> (:publication_date j) (subs 0 10))
     :source "Remotive"}))

(defn- tag [item t]
  (some-> (re-find (re-pattern (str "(?s)<" t "[^>]*>(.*?)</" t ">")) item) second
          (str/replace #"(?s)^<!\[CDATA\[(.*)\]\]>$" "$1") str/trim))

(defn parse-rss
  "We Work Remotely's RSS: titles read Company: Role."
  [xml]
  (for [[item] (re-seq #"(?s)<item>(.*?)</item>" xml)
        :let [title (unescape (tag item "title"))
              [company role] (let [[c r] (str/split title #":\s*" 2)] (if r [c r] [nil c]))
              text (html->text (tag item "description"))]]
    {:company (str/trim (str company))
     :role (str/trim (str role))
     :url (tag item "link")
     :location (str "Remote: " (or (tag item "region") ""))
     :remote? true
     :pay (find-pay text)
     :text text
     :posted (tag item "pubDate")
     :source "We Work Remotely"}))

(defn hn-first-line [text]
  (first (str/split (html->text text) #"\n")))

(defn parse-hn-comment
  "One Who is hiring comment, by the thread's convention
  Company | Role | Location | REMOTE | Pay | URL, or nil when the first line
  does not follow it."
  [{:keys [id text created_at]}]
  (when text
    (let [line (hn-first-line text)
          parts (map str/trim (str/split line #"\s*\|\s*"))]
      (when (>= (count parts) 3)
        (let [role (some #(when (re-find #"(?i)engineer|developer|swe\b" %) %) (rest parts))
              loc (str/join "; " (filter #(re-find #"(?i)london|remote|onsite|on-site|hybrid|uk\b|europe|emea|\b[A-Z][a-z]+, [A-Z]{2}\b" %) (rest parts)))
              full (html->text text)]
          {:company (first parts)
           :role (or role (second parts))
           :url (str "https://news.ycombinator.com/item?id=" id)
           :location loc
           :remote? (boolean (re-find #"(?i)remote" line))
           :pay (find-pay line)
           :text full
           :posted (some-> created_at (subs 0 10))
           :source "HN Who is hiring"})))))

(defn hn-thread-id
  "The newest Who is hiring thread, from Algolia's search of whoishiring's stories."
  [search]
  (some #(when (re-find #"(?i)who is hiring" (str (:title %))) (:objectID %)) (:hits search)))

(defn parse-hn [item]
  (keep parse-hn-comment (:children item)))

(def board-url
  {:ashby #(str "https://api.ashbyhq.com/posting-api/job-board/" % "?includeCompensation=true")
   :greenhouse #(str "https://boards-api.greenhouse.io/v1/boards/" % "/jobs?content=true")
   :lever #(str "https://api.lever.co/v0/postings/" % "?mode=json")})

(def parse-board {:ashby parse-ashby :greenhouse parse-greenhouse :lever parse-lever})

(defn parse-board-call [ats company board]
  ((parse-board ats) company (fetch-json ((board-url ats) board))))

(defn load-config
  "jobhunt/sources.edn on the classpath, or ~/.config/jobhunt/sources.edn
  when the person keeps their own."
  []
  (let [own (fs/expand-home "~/.config/jobhunt/sources.edn")]
    (edn/read-string (slurp (if (fs/exists? own) (str own) (io/resource "jobhunt/sources.edn"))))))

(defn collect
  "Every role from every source in the config. A source that fails is
  reported in :errors and skipped, so one dead board does not stop the rest."
  [{:keys [boards remotive wwr hn]}]
  (let [jobs (concat
              (for [{:keys [company ats board]} boards]
                [company #(parse-board-call ats company board)])
              (when remotive [["Remotive" #(parse-remotive (fetch-json remotive))]])
              (for [u wwr] ["We Work Remotely" #(parse-rss (fetch u))])
              (when hn [["HN Who is hiring"
                         #(let [id (hn-thread-id (fetch-json "https://hn.algolia.com/api/v1/search_by_date?tags=story,author_whoishiring&hitsPerPage=10"))]
                            (if id (parse-hn (fetch-json (str "https://hn.algolia.com/api/v1/items/" id))) []))]]))
        results (doall (pmap (fn [[name f]]
                               (try {:roles (doall (f))}
                                    (catch Exception e {:error (str name ": " (ex-message e))})))
                             jobs))]
    {:roles (vec (mapcat :roles results))
     :errors (vec (keep :error results))}))
