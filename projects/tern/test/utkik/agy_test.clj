(ns utkik-agy-test
  "tern.utkik.agy over real files: transcripts that grow while they are read,
  and a full-text index made by sqlite3 with agy's own schema. Plain snabb
  runs it: snabb -cp src/clj test/utkik/agy_test.clj (PROP_SEED replays,
  TERN_PBT_SCALE multiplies the trials)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [tern.utkik.agy :as agy])
  (:import [java.io FileOutputStream]))

(def reach (atom {}))
(defn- saw! [k hit] (when hit (swap! reach update k (fnil inc 0))) true)

(defn- holds? [n p default-seed wanted]
  (reset! reach {})
  (let [scale (max 1 (or (some-> (System/getenv "TERN_PBT_SCALE") parse-long) 1))
        r (tc/quick-check (* n scale) p {:seed (or (some-> (System/getenv "PROP_SEED") parse-long) default-seed)})]
    (is (:pass? r)
        (str "shrunk=" (pr-str (get-in r [:shrunk :smallest]))
             " replay: PROP_SEED=" (:seed r) " snabb -cp src/clj test/utkik/agy_test.clj"))
    (is (empty? (remove @reach wanted)) (str "never reached, of " (pr-str @reach)))))

(defmacro with-dir [[d] & body]
  `(let [~d (str (fs/create-temp-dir {:prefix "tern-agy-test"}))]
     (try ~@body (finally (fs/delete-tree ~d)))))

;;; Transcripts.

(def gen-line (gen/fmap #(str/join " " %) (gen/vector (gen/elements ["plain" "* star" "#+end_example" "ünï" "日本" "\"q\"" "\\" "<b>"]) 1 4)))
(def gen-body (gen/fmap #(str/join "\n" %) (gen/vector gen-line 1 14)))

(def gen-step
  (gen/one-of
   [(gen/fmap (fn [b] {:type "USER_INPUT" :source "USER_EXPLICIT" :status "DONE"
                       :content (str "<USER_REQUEST>\n" b "\n</USER_REQUEST>\n<ADDITIONAL_METADATA>\nhidden-metadata\n</ADDITIONAL_METADATA>")})
              gen-body)
    (gen/let [b (gen/one-of [(gen/return nil) gen-body]) command gen-line status (gen/elements ["DONE" "RUNNING" "ERROR"])]
      {:type "PLANNER_RESPONSE" :source "MODEL" :status status :content b
       :tool_calls [{:name "run_command" :args {:CommandLine (json/generate-string command) :toolSummary "\"hidden-summary\""}}]})
    (gen/let [b gen-body type (gen/elements ["GENERIC" "SYSTEM_MESSAGE" "ERROR_MESSAGE" "SOMETHING_NEW"]) code (gen/elements [nil 0 2])]
      (cond-> {:type type :source "MODEL" :status "DONE" :content b} code (assoc :exit_code code)))]))

(defn- append! [file ^bytes b from to]
  (with-open [o (FileOutputStream. (str file) true)] (.write o b (int from) (int (- to from)))))

(deftest tail-reads-each-step-once
  ;; Promise: however agy's writes are cut (inside a line, inside a character),
  ;; reads between them give each complete step once and in order, a line that
  ;; is no JSON object is passed over, and a file that got shorter is read
  ;; again from its start.
  (holds? 80
          (prop/for-all [entries (gen/vector (gen/frequency [[8 gen-step] [1 (gen/elements ["" "{\"broken" "[1]"])]]) 1 8)
                         cuts (gen/vector (gen/double* {:min 0 :max 1 :NaN? false}) 0 8)
                         again gen-step]
            (with-dir [d]
              (let [file (str d "/transcript.jsonl")
                    line #(str (if (map? %) (json/generate-string %) %) "\n")
                    b (.getBytes ^String (str/join (map line entries)) "UTF-8")
                    n (alength b)
                    ends (distinct (concat (sort (map #(long (* n %)) cuts)) [n]))
                    [offset got] (reduce (fn [[offset got from] to]
                                           (append! file b from to)
                                           (saw! :inside-a-line (and (< 0 to n) (not= 10 (aget b (dec to)))))
                                           (saw! :inside-a-character (and (< to n) (= 0x80 (bit-and 0xC0 (aget b to)))))
                                           (let [r (agy/read-steps file offset)]
                                             [(:offset r) (into got (:steps r)) to]))
                                         [nil [] 0] ends)
                    steps (filterv map? entries)
                    plain #(json/parse-string (json/generate-string %) true)
                    small (.getBytes ^String (line again) "UTF-8")
                    shorter? (< (alength small) n)]
                (saw! :passed-over (not= steps entries))
                (saw! :shorter shorter?)
                (and (= n offset)
                     (= (mapv plain steps) got)
                     (or (not shorter?)
                         (do (fs/delete file)
                             (append! file small 0 (alength small))
                             (let [r (agy/read-steps file offset)]
                               (and (:reset r) (= [(plain again)] (:steps r))))))))))
          930 [:inside-a-line :inside-a-character :passed-over :shorter]))

(deftest steps-render-as-one-outline
  ;; Promise: only what the person wrote is a level-1 heading, and all of it
  ;; shows; each frame closes; a command shows whole; agy's metadata never
  ;; shows; a long result is cut and says by how much; failures are named.
  (holds? 200
          (prop/for-all [{:keys [type content status exit_code tool_calls] :as s} gen-step cols (gen/elements [30 80])]
            (let [ls (agy/step-lines s cols)
                  text (str/join "\n" ls)
                  heads (count (filter #(str/starts-with? % "* ") ls))
                  body (when content (str/split-lines content))
                  framed? (contains? #{"GENERIC" "SYSTEM_MESSAGE" "ERROR_MESSAGE" "SOMETHING_NEW"} type)
                  more (- (count body) agy/shown-lines)]
              (saw! :cut (and framed? (pos? more)))
              (saw! :failed (and (= "GENERIC" type) (= 2 exit_code)))
              (and (= heads (if (= "USER_INPUT" type) 1 0))
                   (not (str/includes? text "hidden-"))
                   (= (count (filter #(str/starts-with? % "#+begin") ls)) (count (filter #(str/starts-with? % "#+end") ls)))
                   (or (not= "USER_INPUT" type) (every? #(str/includes? text %) (remove #{"<USER_REQUEST>" "</USER_REQUEST>"} (take-while #(not= "</USER_REQUEST>" %) body))))
                   (every? #(str/includes? text (json/parse-string (get-in % [:args :CommandLine]))) tool_calls)
                   (or (not framed?) (every? #(str/includes? text %) (take agy/shown-lines body)))
                   (= (boolean (and framed? (pos? more))) (str/includes? text (str "… " more " more lines")))
                   (or (not (and (= "GENERIC" type) (= 2 exit_code))) (str/includes? text "exit 2"))
                   (or (not= ["PLANNER_RESPONSE" "ERROR"] [type status]) (str/includes? text "the reply failed")))))
          931 [:cut :failed]))

;;; Search.

(def ^:private schema
  "What agy 1.6 makes, less the columns the search leaves alone."
  "create table conversation_summaries (conversation_id text primary key, title text not null default '', preview text not null default '', last_modified_time datetime not null, workspace_uris text not null);
   create virtual table conversations_fts using fts5(conversation_id unindexed, chunk_index unindexed, title, workspace, project, user_body, agent_body, tokenize = 'unicode61 remove_diacritics 2', prefix = '1 2 3');")

(defn- q [s] (str "'" (str/replace (str s) "'" "''") "'"))

(defn- make-db! [file conversations]
  (p/shell {:in (str schema
                     "begin;"
                     (str/join (for [{:keys [id title chunks listed age]} conversations]
                                 (str (when listed
                                        (str "insert into conversation_summaries values (" (str/join "," (map q [id title "" (format "2026-12-%02d 10:00:00.5+00:00" (- 28 age)) "[\"file:///work/proj\"]"])) ");"))
                                      "insert into conversations_fts (conversation_id, chunk_index, title) values (" (q id) ",0," (q title) ");"
                                      (str/join (map-indexed (fn [i [who text]]
                                                               (str "insert into conversations_fts (conversation_id, chunk_index, " who ") values (" (q id) "," (inc i) "," (q text) ");"))
                                                             chunks)))))
                     "commit;")}
           "sqlite3" "-init" "/dev/null" file))

(def gen-word (gen/elements ["tern" "ternary" "utkik" "Fork" "café" "it's" "42" "near" "OR"]))
(def gen-words (gen/fmap #(str/join " " %) (gen/vector gen-word 0 4)))

(def gen-conversations
  (gen/let [n (gen/choose 0 6)
            ages (gen/shuffle (range 6))
            cs (gen/vector (gen/hash-map :title gen-words
                                         :listed (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]])
                                         :chunks (gen/vector (gen/tuple (gen/elements ["user_body" "agent_body"]) gen-words) 0 3)) n)]
    (vec (map-indexed (fn [i c] (assoc c :id (format "%08d-aaaa" i) :age (nth ages i))) cs))))

;; A word as typed: all of one, its start, or one with characters that mean
;; something to FTS5 or SQL.
(def gen-query
  (gen/fmap #(str/join " " %)
            (gen/vector (gen/one-of [gen-word
                                     (gen/let [w gen-word n (gen/choose 1 3)] (subs w 0 (min n (count w))))
                                     (gen/elements ["--" "\"tern" "tern*" "(utkik" "' OR 1=1" "title:tern" "NOT" "cafe"])]) 0 3)))

(defn- tokens
  "TEXT's words as unicode61 indexes them."
  [text]
  (re-seq #"[a-z0-9]+" (str/replace (str/lower-case (str text)) "é" "e")))

(defn- holds-phrase?
  "Whether TEXT has WORDS in a row, the last as a word's start."
  [text words]
  (some (fn [run] (and (= (butlast words) (butlast run)) (str/starts-with? (last run) (last words))))
        (partition (count words) 1 (tokens text))))

(deftest search-finds-each-conversation-with-every-word
  ;; Promise: the hits are exactly the conversations that hold every word
  ;; typed, each as a word's start and in any chunk or the title, newest
  ;; first, whatever characters are typed; searching leaves the index as it
  ;; was. The oracle reads the generated texts, not the index.
  (holds? 60
          (prop/for-all [cs gen-conversations queries (gen/vector gen-query 1 4)]
            (with-dir [d]
              (let [db (str d "/conversation_summaries.db")
                    _ (make-db! db cs)
                    before (vec (fs/read-all-bytes db))]
                (and (every? (fn [query]
                               (let [terms (keep (comp seq tokens) (str/split query #"\s+"))
                                     hit? (fn [{:keys [title chunks]}] (every? (fn [t] (some #(holds-phrase? % t) (cons title (map second chunks)))) terms))
                                     want (if (seq terms) (filter hit? cs) [])
                                     got (agy/search db query)
                                     listed (filter :listed want)]
                                 (saw! :found (seq want))
                                 (saw! :left-out (and (seq want) (< (count want) (count cs))))
                                 (saw! :across-chunks (and (next terms) (some (fn [{:keys [title chunks]}] (not-any? (fn [text] (every? #(holds-phrase? text %) terms)) (cons title (map second chunks)))) want)))
                                 (saw! :no-word (empty? terms))
                                 (and (= (set (map :id want)) (set (map :external-id got)))
                                      (= (count want) (count got))
                                      (= (map :id (sort-by :age listed)) (filter (set (map :id listed)) (map :external-id got)))
                                      (every? #(= "/work/proj" (get-in % [:jump :cwd])) (filter (comp (set (map :id listed)) :external-id) got)))))
                             queries)
                     (= before (vec (fs/read-all-bytes db)))))))
          932 [:found :left-out :across-chunks :no-word]))

(deftest search-without-a-usable-index
  ;; Boundary: no file, a file that is no database, and a database without the
  ;; index are nil, not an exception, and none is created.
  (with-dir [d]
    (let [missing (str d "/none.db") junk (str d "/junk.db") bare (str d "/bare.db")]
      (spit junk (str/join (repeat 200 "not a database ")))
      (p/shell "sqlite3" "-init" "/dev/null" bare "create table t (x)")
      (is (= [nil nil nil] (map #(agy/search % "tern") [missing junk bare])))
      (is (not (fs/exists? missing))))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [{:keys [fail error]} (run-tests 'utkik-agy-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
