(ns brain.x-test
  (:require [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.x :as x]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest snowflake
  (is (= 1666928951 (x/snowflake-time "1585841080431321088")))
  (is (nil? (x/snowflake-time "20")) "early ids carry no time")
  (is (nil? (x/snowflake-time nil))))

(deftest likes
  (let [[a b :as saves] (x/like-saves (slurp "test/brain/fixtures/like.js"))]
    (is (= 2 (count saves)))
    (is (= "https://x.com/i/status/1585841080431321088" (:norm-url a)))
    (is (= "the bird is freed" (:title a) (:body a)))
    (is (= 1666928951 (:saved-at a)))
    (is (= "x-like" (:source a)))
    (is (= "post" (:title b)) "a like without text still imports")))

(deftest export
  (let [[a b :as saves] (x/export-saves (json/parse-string (slurp "test/brain/fixtures/x-bookmarks.json") true))]
    (is (= 2 (count saves)) "a post without a numeric id is dropped")
    (is (= "@elonmusk: the bird is freed" (:title a)))
    (is (= "https://x.com/elonmusk/status/1585841080431321088" (:url a)))
    (is (= 1666928951 (:saved-at a)))
    (is (<= (count (:title b)) 130))
    (is (str/ends-with? (:body b) "https://t.co/abc"))))

(deftest like-and-bookmark-are-one-item
  (with-db
    (x/import-likes! "test/brain/fixtures/like.js")
    (let [r (x/import-export! "test/brain/fixtures/x-bookmarks.json")]
      (is (= 3 (:items r)))
      (is (= 4 (:saves r))))
    (is (= [{:sources "x-bookmark,x-like"}]
           (db/query "SELECT group_concat(source) AS sources FROM (SELECT source FROM saves WHERE item_id = (SELECT id FROM items WHERE norm_url = 'https://x.com/i/status/1585841080431321088') ORDER BY source)")))
    (is (= 1 (count (db/query "SELECT rowid FROM items_fts WHERE items_fts MATCH 'freed'"))) "post text is searchable")))

(deftest api-response
  (let [saves (x/api-saves (json/parse-string (slurp "test/brain/fixtures/x-api.json") true))
        [a b c :as posts] (filter #(= "x-bookmark" (:source %)) saves)
        links (filter #(= "x-link" (:source %)) saves)]
    (is (= [3 3] [(count posts) (count links)]))
    (is (= "https://x.com/first/status/2003000000000000001" (:url a)))
    (is (= (str "A long post that X cuts off here, but the note goes on: a < b && c, see "
                "https://example.com/one and https://github.com/aws/neptune-memory?utm_source=x")
           (:body a))
        "the whole note, unescaped, with each short link written out")
    (is (= (str "Worth reading https://twitter.com/quoted_one/status/2001 https://x.com/second/status/2003000000000000002/photo/1"
                "\n\nQuoted @quoted_one:\nThe quoted words https://example.org/deep")
           (:body b)))
    (is (= ["https://x.com/i/status/2003000000000000003" "The quoted post is gone"] [(:url c) (:body c)])
        "an unknown author and a deleted quote still import")
    (is (= 1766397600 (:saved-at a)))
    (is (= #{"https://example.com/one" "https://github.com/aws/neptune-memory" "https://example.org/deep"}
           (set (map :norm-url links))))
    (is (= [] (x/api-saves {:meta {:result_count 0}})))))

(deftest api-import-joins-the-browser-export
  (with-db
    (let [r (x/import-api! "test/brain/fixtures/x-api.json")]
      (is (= [6 6 6] [(:read r) (:new-items r) (:new-saves r)])))
    (is (= [0 0] ((juxt :new-items :new-saves) (x/import-api! "test/brain/fixtures/x-api.json"))))
    (is (= 1 (count (db/query "SELECT rowid FROM items_fts WHERE items_fts MATCH 'body:quoted_one'"))))))

;; PROPS_N cases (default 100) from PROPS_SEED (default 933).
(def props-n (parse-long (or (System/getenv "PROPS_N") "100")))
(def props-seed (parse-long (or (System/getenv "PROPS_SEED") "933")))

(def gen-link (gen/fmap #(str "https://example.com/p" %) (gen/choose 0 30)))

(def gen-body-line
  "Lines a post may hold, most of them close to the headings around it."
  (gen/elements ["plain words" "" "1. first point" "3. at month end (3 invoices)" "Quoted @someone:"
                 "@someone is right" "@someone (2026)" "- Topic: https://example.com/in-body"
                 "see https://example.com/inline" "│  ├─ notes.md   # aligned" "→ faster 🦀"]))

(def gen-entry
  (gen/let [handle (gen/elements ["a" "bhudev03_" "Some_One"])
            day (gen/choose 1 28)
            title (gen/elements [nil nil "A Title: With (Parens) — and a dash"])
            body (gen/vector gen-body-line 0 8)
            links (gen/fmap (comp vec distinct) (gen/vector gen-link 0 3))]
    {:handle handle :date (format "2026-07-%02d" day) :title title :body body :links links}))

(def gen-issue
  (gen/let [topics (gen/vector (gen/tuple (gen/elements ["Agent Harness" "C++ & Co" "poteto agent repos"])
                                          (gen/vector gen-link 1 4)) 0 3)
            sections (gen/vector (gen/tuple (gen/elements ["Personal Memory & Context Graph" "Agent Harness"])
                                            (gen/vector gen-entry 0 4)) 0 3)
            deeper (gen/choose 0 3)]
    {:topics topics :sections sections :deeper deeper}))

(defn- render
  "The issue as Linear copies it: every line indented a little deeper than the last."
  [{:keys [topics sections deeper]}]
  (->> (concat ["[DOU-37: Twitter Research](https://linear.app/x)" "" "- Section 1: Job-Hunt Agent (13 posts)"
                "Open-Internet Further Reading" ""]
               (for [[topic links] topics] (str "- " topic ": " (str/join " | " links)))
               (mapcat (fn [n [title entries]]
                         (concat ["" (str n ". " title " (" (count entries) " Bookmarks)") ""]
                                 (mapcat (fn [{:keys [handle date title body links]}]
                                           (concat [(str "@" handle " (" date ")" (when title (str " — " title))) ""]
                                                   body
                                                   (when (seq links) ["" (str "Open-web links: " (str/join " | " links))])
                                                   [""]))
                                         entries)))
                       (iterate inc 1) sections))
       (map-indexed (fn [i line] (str (str/join (repeat (* i deeper) " ")) line)))
       (str/join "\n")))

(deftest linear-issue-round-trips
  (let [reached (atom {})
        reach! (fn [label hit?] (when hit? (swap! reached update label (fnil inc 0))))
        result
        (tc/quick-check
         props-n
         (prop/for-all [issue gen-issue]
           (let [entries (for [[title es] (:sections issue), e es] (assoc e :section title))]
             (reach! :several-sections (< 1 (count (filter (comp seq second) (:sections issue)))))
             (reach! :numbered-line-in-post (some #(some #{"3. at month end (3 invoices)"} (:body %)) entries))
             (reach! :topic-line-in-post (some #(some #{"- Topic: https://example.com/in-body"} (:body %)) entries))
             (reach! :links-and-title (some #(and (:title %) (seq (:links %))) entries))
             (= {:topics (for [[topic links] (:topics issue)] {:name topic :links links})
                 :entries (for [{:keys [body] :as e} entries]
                            (-> (select-keys e [:section :handle :date :title :links])
                                (assoc :text (str/trim (str/join "\n" body)))))}
                (x/parse-linear (render issue)))))
         :seed props-seed)]
    (is (:pass? result) (pr-str (select-keys result [:seed :shrunk :fail])))
    (is (= #{:several-sections :numbered-line-in-post :topic-line-in-post :links-and-title} (set (keys @reached)))
        "the generator reached every case the parser could confuse")))

(deftest linear-markdown-export
  (let [text (str/join "\n" ["## 2. Agent Harness (36 Bookmarks) (Part 2.1)" "" "### @tabsopen\\_ (2026-12-14) — A title" ""
                              "body" "" "**Open-web links:** [https://a.dev/x](<https://a.dev/x>)" "" "---" ""
                              "## 2. Agent Harness (36 Bookmarks) (Part 2.2)" "" "### @b (2026-12-13)" "" "hi" "" "---"
                              "## 10. Extra (17 Posts)" "### @c (2026-12-12)" "x"])]
    (is (= [{:section "Agent Harness" :handle "tabsopen_" :date "2026-12-14" :title "A title" :text "body" :links ["https://a.dev/x"]}
            {:section "Agent Harness" :handle "b" :date "2026-12-13" :title nil :text "hi" :links []}
            {:section "Extra" :handle "c" :date "2026-12-12" :title nil :text "x" :links []}]
           (:entries (x/parse-linear text))))))

(deftest linear-import-is-idempotent
  (with-db
    (let [post (fn [handle text] [(str "@" handle " (2026-12-22)") "" text ""])
          write (fn [indent lines] (let [f (str (babashka.fs/path (babashka.fs/parent db/*db*) "linear.txt"))]
                                     (babashka.fs/create-dirs (babashka.fs/parent f))
                                     (spit f (str/join "\n" (map #(str indent %) lines)))
                                     f))
          lines (concat ["- Agent Harness: https://example.com/a | https://example.com/b" ""
                         "3. Memory & Graph (3 Bookmarks)" ""]
                        (post "one" "same words") (post "two" "same words") (post "one" "other  words")
                        ["Open-web links: https://example.com/a | https://example.com/c"])
          first-time (x/import-linear! (write "" lines))
          again (x/import-linear! (write "      " lines))]
      (is (= [7 6 7] ((juxt :read :new-items :new-saves) first-time))
          "three posts and three pages, one of them saved in two places")
      (is (= [7 0 0] ((juxt :read :new-items :new-saves) again)) "indentation is not part of a post")
      (is (= [{:n 3}] (db/query "SELECT count(*) AS n FROM items WHERE kind = 'post' AND site = 'x.com'
                                 AND url GLOB 'https://x.com/*/archive/2026-12-22-????????'")))
      (is (= [{:folder "Memory & Graph" :saved_at 1797897600 :tag "memory-graph"}]
             (db/query "SELECT s.folder, s.saved_at, t.tag FROM items i JOIN saves s ON s.item_id = i.id
                        JOIN tags t ON t.item_id = i.id WHERE i.url = 'https://example.com/c'"))))))
