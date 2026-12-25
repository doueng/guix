;; What agy keeps on disk about its conversations, read for Tern's utkik view:
;; each one's transcript.jsonl and the full-text index over all of them.
;; Read-only, and with no editor in it, so plain snabb tests it
;; (test/utkik/agy_test.clj).
(ns tern.utkik.agy
  (:require [clojure.string :as str]
            [tern.varv.md :as md]
            [tern.varv.view :as vv]))

(defn- agy-home [& path]
  (str/join "/" (concat [(System/getProperty "user.home") ".gemini" "antigravity-cli"] path)))

(defn brain-dir
  "AGY_BRAIN_DIR, else ~/.gemini/antigravity-cli/brain."
  []
  (or (not-empty (System/getenv "AGY_BRAIN_DIR")) (agy-home "brain")))

(defn summaries-db
  "AGY_SUMMARIES_DB, else ~/.gemini/antigravity-cli/conversation_summaries.db."
  []
  (or (not-empty (System/getenv "AGY_SUMMARIES_DB")) (agy-home "conversation_summaries.db")))

(defn transcript-file [brain conversation]
  (str brain "/" conversation "/.system_generated/logs/transcript.jsonl"))

(defn- parse-json [s]
  (try ((requiring-resolve 'cheshire.core/parse-string) s true) (catch Exception _ nil)))

;; The transcript.

(def first-bytes
  "How much of a transcript's end a view starts from."
  (* 4 1024 1024))

(defn read-steps
  "The steps FILE gained since OFFSET (nil: its last first-bytes), as
  {:steps :offset :reset}. OFFSET only ever moves past whole lines, so a line
  or a character agy is still writing is read once it is complete. RESET
  when FILE is shorter than OFFSET and so was read from its start."
  [file offset]
  (let [f (java.io.File. (str file))
        n (.length f)
        reset (boolean (and offset (< n offset)))
        from (cond reset 0 offset offset :else (max 0 (- n first-bytes)))]
    (if (= n from)
      {:steps [] :offset from :reset reset}
      (with-open [r (java.io.RandomAccessFile. f "r")]
        (let [b (byte-array (- n from))
              _ (do (.seek r from) (.readFully r b))
              end (inc (or (str/last-index-of (String. b "ISO-8859-1") "\n") -1))
              lines (str/split (String. b 0 end "UTF-8") #"\n")
              cut? (and (nil? offset) (pos? from))]
          {:steps (vec (filter map? (keep parse-json (if cut? (rest lines) lines))))
           :offset (+ from end)
           :reset reset})))))

(def shown-lines
  "How many lines of a tool result or system message show."
  8)

(def ^:private shown-columns
  "Where such a line is cut: a result can be one line of a megabyte."
  500)

(defn- text-lines [s] (str/split-lines (str/replace (str/trim (str s)) "\r" "")))

(defn- cut-frame [label text]
  (let [ls (map #(if (> (count %) shown-columns) (str (subs % 0 shown-columns) "…") %) (text-lines text))
        more (- (count ls) shown-lines)]
    (vv/frame label (if (pos? more) (conj (vec (take shown-lines ls)) (str "… " more " more lines")) ls))))

(defn- user-text
  "What the person wrote in a USER_INPUT's CONTENT, without the tagged
  metadata agy adds."
  [content]
  (str/trim (or (second (re-find #"(?s)<USER_REQUEST>(.*)</USER_REQUEST>" (str content)))
                (str/replace (str content) #"(?s)<([A-Z_]+)>.*?</\1>" ""))))

(defn- arg-text
  "Tool argument V as text. agy writes a string argument as JSON inside the
  JSON."
  [v]
  (let [inner (when (and (string? v) (str/starts-with? v "\"")) (parse-json v))]
    (cond (string? inner) inner (string? v) v :else (pr-str v))))

(defn- tool-lines [{:keys [name args]}]
  (vv/frame name
            (if-let [command (:CommandLine args)]
              (text-lines (arg-text command))
              (for [[k v] (sort-by key (dissoc args :toolSummary :toolAction))
                    :let [[l & more] (text-lines (arg-text v))
                          long? (> (count l) 160)]]
                (str (clojure.core/name k) ": " (if long? (subs l 0 160) l) (when (or long? more) " …"))))))

(defn- outcome
  "How step S went, for its frame's label, or nil when it went well."
  [{:keys [status exit_code]}]
  (cond (= "RUNNING" status) "running"
        (and exit_code (not= 0 exit_code)) (str "exit " exit_code)
        (not (contains? #{nil "DONE"} status)) (str/lower-case status)))

(defn step-lines
  "Transcript step S as lines of Org, replies wrapped to COLS: what the
  person wrote is a heading, a reply is its text under it, and tool calls,
  results, system messages and errors are frames."
  [{:keys [type content tool_calls error] :as s} cols]
  (let [label #(str/join " · " (remove nil? [% (outcome s)]))
        trouble (when error (cut-frame "error" error))]
    (vec (case type
           "USER_INPUT" (vv/message-lines {:role "user" :content (user-text content)} nil)
           "PLANNER_RESPONSE" (concat (when-not (str/blank? content) (md/convert (str/trim content) {:level 1 :cols cols}))
                                      (mapcat tool-lines tool_calls)
                                      (or trouble (when (= "ERROR" (:status s)) (vv/frame "error" ["the reply failed"]))))
           "ERROR_MESSAGE" (or trouble (cut-frame "error" content))
           "GENERIC" (concat (cut-frame (label "result") (str/replace (str content) #"^(?:(?:Created|Completed) At: .*\n?)+" "")) trouble)
           "SYSTEM_MESSAGE" (cut-frame "system" (or (second (re-find #"(?s)\n<SYSTEM_MESSAGE>\n(.*?)(?:</SYSTEM_MESSAGE>|$)" (str content))) content))
           (concat (cut-frame (label (str/lower-case (str (or type "step")))) content) trouble)))))

;; Full-text search.

(def ^:private max-terms 8)
(def ^:private max-hits 500)

(defn- sql-string [s] (str "'" (str/replace s "'" "''") "'"))

(defn search-sql
  "The query for the conversations that hold each word of QUERY, as a word's
  start, or nil when QUERY has no word. A conversation's text is indexed in
  chunks, its title in one of its own, so the words are looked up one by
  one: one MATCH for all would miss words in different chunks."
  [query]
  (when-let [words (seq (filter #(re-find #"[\p{L}\p{N}]" %) (str/split (str/replace (str query) "\u0000" " ") #"\s+")))]
    (str "with hit(id) as ("
         (str/join " intersect "
                   (for [w (take max-terms (distinct words))]
                     (str "select distinct conversation_id from conversations_fts where conversations_fts match "
                          (sql-string (str "\"" (str/replace w "\"" "\"\"") "\"*")))))
         ") select h.id, s.title, s.preview, s.workspace_uris, s.last_modified_time from hit h"
         " left join conversation_summaries s on s.conversation_id = h.id"
         " order by s.last_modified_time desc limit " max-hits)))

(defn- hit-thread
  "A search hit as a thread row. :unlisted marks it as agy's own record,
  which utkik may not have."
  [{:keys [id title preview workspace_uris last_modified_time]}]
  (let [cwd (some-> (first (parse-json (str workspace_uris))) (str/replace-first #"^file://" ""))]
    {:id (str "agy:" id) :source :agy :external-id id :handle (subs id 0 (min 8 (count id)))
     :title (or (not-empty (str title)) (not-empty (str preview)) id)
     :preview (str preview)
     :project (last (str/split (str cwd) #"/"))
     :bucket :quiet :status :quiet :unlisted true
     :updated-at (some-> last_modified_time (str/replace-first " " "T") (str/replace-first #"\+00:00$" "Z"))
     :jump (cond-> {:kind :agy :conversation id} (not-empty cwd) (assoc :cwd cwd))}))

(defn search
  "The conversations in the index DB that hold every word of QUERY, newest
  first, as thread rows; nil when the index cannot be read. Tern has no
  SQLite of its own, so the sqlite3 program reads it."
  [db query]
  (when (.exists (java.io.File. (str db)))
    (if-let [sql (search-sql query)]
      (try
        (let [{:keys [exit out]} @((requiring-resolve 'babashka.process/process)
                                   {:out :string :err :string :in ""}
                                   "sqlite3" "-init" "/dev/null" "-readonly" "-json" "-cmd" ".timeout 100" (str db) sql)]
          (when (zero? exit) (if (str/blank? out) [] (mapv hit-thread (parse-json out)))))
        (catch Exception _ nil))
      [])))
