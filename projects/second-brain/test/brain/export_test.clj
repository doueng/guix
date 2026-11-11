(ns brain.export-test
  (:require [babashka.fs :as fs]
            [brain.chrome :as chrome]
            [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.export :as export]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest slugs
  (is (= "clojure-stuff" (export/slug "clojure-stuff")))
  (is (re-matches #"etc-passwd-[0-9a-f]{6}" (export/slug "../../etc/passwd")))
  (is (re-matches #"topic-[0-9a-f]{6}" (export/slug "..")))
  (is (not= (export/slug "c++") (export/slug "c#")))
  (is (= "hemförsäkring" (export/slug "hemförsäkring"))))

(deftest lines
  (is (= "- [A  b  title](<https://example.com/a>): Sum mary (1970-01-02, chrome, dead)"
         (export/item-line {:title "A [b] title" :url "https://example.com/a" :summary "Sum\nmary"
                            :added_at 86400 :sources "chrome" :fetch_status "dead"}))))

(deftest tree
  (with-db
    (chrome/import! "test/brain/fixtures/chrome.json")
    (with-redefs [export/min-topic 2]
      (let [{:keys [dir maps]} (export/export!)
            index (slurp (str (fs/path dir "BRAIN.md")))
            topic (slurp (str (fs/path dir "maps" "clojure-stuff.md")))]
        (is (= 1 maps) "only clojure-stuff has two items")
        (is (str/includes? index "4 items: 3 chrome, 1 chrome-mobile."))
        (is (str/includes? index "[clojure-stuff](maps/clojure-stuff.md) 3"))
        (is (< (count (str/split-lines index)) 200))
        (is (str/includes? topic "- [It's a 'quoted' title](<https://example.com/quote>)"))
        (is (fs/directory? (fs/path dir "inbox")))
        (is (seq (fs/list-dir (fs/path dir "log"))))
        (spit (str (fs/path dir "atoms" "mine.md")) "my note")
        (export/export!)
        (is (= "my note" (slurp (str (fs/path dir "atoms" "mine.md")))) "your notes are left alone")))))
