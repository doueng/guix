(ns socratic.guide-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.properties :as prop]
            [socratic.gens.guide :as g]
            [socratic.guide :as guide]
            [socratic.refs :as refs]
            [socratic.spec :refer [defspec reached!]]
            [socratic.subjects :as subjects]
            [socratic.sync :as sync]
            [socratic.tutor :as tutor]
            [socratic.vocab :as vocab]))

(def laptop (delay (subjects/subject "laptop")))

(deftest the-built-subject-matches-its-source
  (let [built (guide/compile-guide (slurp "subjects/laptop.guide") (edn/read-string (slurp "subjects/laptop.meta.edn")))]
    (is (= built (dissoc @laptop :idx :version))
        "subjects/laptop.edn is stale: snabb -cp src tools/import_guide.clj subjects/laptop.guide subjects/laptop.meta.edn subjects/laptop.edn")))

(deftest the-guide-is-a-whole-course
  (let [s @laptop
        v (vocab/of s)]
    (is (= :guide (vocab/kind s)))
    (is (<= 10 (count (:parts s))) "chapters from the chip up to varv")
    (testing "every section opens with a question, as the tutor climbs from it"
      (doseq [u (:units s)]
        (is (= :question (:kind (first (refs/passage (:idx s) (:first u)))))
            (str "section " (:act u) "." (:scene u) " " (:title u)))))
    (testing "diagrams are there, as figure lines"
      (is (<= 5 (count (filter #(= :figure (:kind %)) (:lines s)))))
      (doseq [f (filter #(= :figure (:kind %)) (:lines s))]
        (is (<= (apply max (map count (str/split-lines (:text f)))) 44)
            (str "figure " (:ref f) " fits a phone's width in monospace"))))
    (testing "the starter cards are sound: known kinds, refs in the text, unique ids, facts cited"
      (is (<= 50 (count (:cards s))))
      (is (apply distinct? (map :id (:cards s))))
      (doseq [c (:cards s)]
        (is (contains? (:card-kinds v) (:kind c)) (:front c))
        (is (every? #(refs/valid? (:idx s) %) (:refs c)) (:front c))
        (is (seq (:refs c)) (str "every starter card points at its lines: " (:front c)))
        (is (sync/valid-card? (assoc c :subject "laptop" :created-at 1 :updated-at 1))
            "the server accepts it when the phone adds it")))))

(def ^:private path-re #"/home/engstrand/[A-Za-z0-9_./-]+")

(deftest every-file-it-names-exists
  ;; The guide points at real files on this laptop; on another machine there is nothing to check.
  (when (fs/exists? "/home/engstrand/guix")
    (let [s @laptop
          texts (concat (map :text (:lines s)) (mapcat (juxt :front :back) (:cards s)))
          paths (distinct (for [t texts, p (re-seq path-re t)] (str/replace p #"[.]+$" "")))]
      (is (< 30 (count paths)))
      (doseq [p paths]
        (is (fs/exists? p) (str "the guide names a file that is not there: " p))))))

(deftest the-tutor-is-told-what-a-guide-is
  (let [p (tutor/system-prompt @laptop)]
    (is (str/includes? p "chapter.section.line"))
    (is (str/includes? p "Lines\n  starting Q:"))
    (is (str/includes? p "## Chapter 1, Section 1: Which machine is this?"))
    (is (re-find #"\n1\.1\.\d+ Q: " p) "questions are marked")
    (is (re-find #"\[figure\]\n" p) "figures are marked")
    (is (str/includes? p "  - fact: ") "the guide's card kinds")
    (is (not (str/includes? p "  - rhetoric: ")) "not the play's"))
  (testing "the play keeps its own words"
    (let [p (tutor/system-prompt (subjects/subject "julius-caesar"))]
      (is (str/includes? p "act.scene.line"))
      (is (str/includes? p "  - rhetoric: "))
      (is (not (str/includes? p "Lines\n  starting Q:"))))))

(deftest the-tutors-cards-follow-the-guides-kinds
  (let [app (tutor/parse-app @laptop
                             "{\"cards\": [{\"kind\": \"fact\", \"refs\": [\"1.4.4\"], \"front\": \"Q\", \"back\": \"A\"},
                                         {\"kind\": \"fact\", \"refs\": [], \"front\": \"Q\", \"back\": \"A\"},
                                         {\"kind\": \"design\", \"front\": \"Q\", \"back\": \"A\"},
                                         {\"kind\": \"quote\", \"refs\": [\"1.4.4\"], \"front\": \"Q\", \"back\": \"A\"}]}")]
    (is (= [{:kind "fact" :front "Q" :back "A" :refs ["1.4.4"]} {:kind "design" :front "Q" :back "A" :refs []}]
           (:cards app)))
    (is (= 2 (:dropped app)) "a fact with no line, and a play's kind")))

(deftest the-format-refuses-mistakes
  (let [meta {:id "t" :title "T"}
        err (fn [text] (try (guide/compile-guide text meta) nil (catch Exception e (ex-message e))))]
    (is (re-find #"line 1: a line before" (err "Hello")))
    (is (re-find #"anchor #a twice" (err "# C\n## S\nOne {#a}\nTwo {#a}")))
    (is (re-find #"no anchor #b" (err "# C\n## S\nOne {#a}\n+ fact [b] Q => A")))
    (is (re-find #"@figure without @end" (err "# C\n## S\n@figure\n x")))
    (is (re-find #"section 1.2 has no lines" (err "# C\n## S\nOne\n## Empty")))))

(deftest anchors-become-refs
  (let [s (guide/compile-guide "# C\n## S\n? Why? {#q}\nOne {#a}\n@figure\n  a -> b\n    c\n@end\n# D\n## T\nTwo {#b}\n+ concept [q..a b] Q => A\n+ design [a..b] Q2 => A2"
                               {:id "t"})]
    (is (= ["1.1.1" "1.1.2" "1.1.3" "2.1.1"] (map :ref (:lines s))))
    (is (= "a -> b\n  c" (:text (nth (:lines s) 2))) "a figure keeps its shape, less the common indent")
    (is (= [["1.1.1-2" "2.1.1"] ["1.1.2-2.1.1"]] (map :refs (:cards s))))
    (is (= {:act 1 :scene 1 :title "S" :first "1.1.1" :last "1.1.3" :lines 3} (first (:units s))))))

(defspec compiled-lines-match-source-and-index-roundtrip 150
  {:reach #{:prose :question :figure :anchored-figure :comment :unicode}}
  (prop/for-all [{:keys [text meta expected-parts expected-lines has-comment? has-anchored-figure?]} g/gen-valid-guide]
    (let [s (guide/compile-guide text meta)
          idx (refs/index (:lines s))]
      (reached! :prose (boolean (some #(= :prose (:kind %)) (:lines s))))
      (reached! :question (boolean (some #(= :question (:kind %)) (:lines s))))
      (reached! :figure (boolean (some #(= :figure (:kind %)) (:lines s))))
      (reached! :anchored-figure has-anchored-figure?)
      (reached! :comment has-comment?)
      (reached! :unicode (boolean (re-find #"[^\x00-\x7F]" text)))
      (and (= :guide (:kind s))
           (= expected-parts (:parts s))
           (= expected-lines (:lines s))
           (every? #(= [%] (refs/passage idx (:ref %))) (:lines s))))))

(defspec compiled-units-span-exact-section-passages 150
  {:reach #{:multi-chapter :multi-section :single-line-section}}
  (prop/for-all [{:keys [text meta expected-units]} g/gen-valid-guide]
    (let [s (guide/compile-guide text meta)
          idx (refs/index (:lines s))]
      (reached! :multi-chapter (> (count (:parts s)) 1))
      (reached! :multi-section (> (count (:units s)) (count (:parts s))))
      (reached! :single-line-section (boolean (some #(= 1 (:lines %)) (:units s))))
      (and (= expected-units (:units s))
           (every? (fn [u]
                     (let [span-ref (if (= (:first u) (:last u))
                                      (:first u)
                                      (str (:first u) "-" (last (str/split (:last u) #"\."))))
                           sec-lines (vec (filter #(and (= (:act u) (:act %)) (= (:scene u) (:scene %))) (:lines s)))]
                       (= sec-lines (refs/passage idx span-ref))))
                   (:units s))))))

(defspec compiled-cards-are-valid-normalised-and-resolvable 150
  {:reach #{:empty :single :same-range :range-same-section :range-cross-section}}
  (prop/for-all [{:keys [text meta card-modes]} g/gen-valid-guide]
    (let [s (guide/compile-guide text meta)
          idx (refs/index (:lines s))
          guide-kinds (:card-kinds (vocab/of {:kind :guide}))]
      (doseq [m card-modes] (reached! m))
      (every? (fn [c]
                (and (contains? guide-kinds (:kind c))
                     (sync/valid-card? (assoc c :subject (:id meta) :created-at 1 :updated-at 1))
                     (every? #(and (refs/valid? idx %)
                                   (= % (refs/normalise %)))
                             (:refs c))))
              (:cards s)))))

(defspec invalid-guides-throw-exception-info 200
  {:reach #{:line-before-section :section-before-chapter :dup-anchor :missing-anchor
            :backwards-range :over-80-range :malformed-range :bad-kind :blank-front-back
            :malformed-card :blank-heading :unclosed-figure :bad-figure-header :empty-section}}
  (prop/for-all [{:keys [kind text]} g/gen-invalid-guide]
    (reached! kind)
    (try
      (guide/compile-guide text {:id "g" :title "G"})
      false
      (catch clojure.lang.ExceptionInfo _
        true))))
