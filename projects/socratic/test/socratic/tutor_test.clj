(ns socratic.tutor-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [socratic.refs :as refs]
            [socratic.spec :refer [defspec reached!]]
            [socratic.subjects :as subjects]
            [socratic.tutor :as tutor]
            [socratic.vocab :as vocab]))

(def jc (delay (subjects/subject "julius-caesar")))
(def laptop (delay (subjects/subject "laptop")))

(deftest the-prompt-carries-the-skill-and-the-text
  (let [p (tutor/system-prompt @jc)]
    (testing "Jane Street's skill, unchanged and credited"
      (is (str/includes? p (tutor/skill-text)))
      (is (str/includes? p "Ask ONE question at a time"))
      (is (str/includes? p "github.com/janestreet/agent_skills")))
    (testing "every spoken line with its reference"
      (is (str/includes? p "3.2.82 Friends, Romans, countrymen, lend me your ears."))
      (is (str/includes? p "5.5.81 And say to all the world “This was a man.”")))
    (is (not (str/includes? p "Focus:")) "the focus is in the first message, so sessions share the cached prompt")))

(deftest the-app-block
  (let [jc @jc
        block "{\"phase\": \"teaching\", \"skills\": [{\"id\": \"irony\", \"name\": \"Irony\", \"level\": 2}, {\"name\": \"Bad level\", \"level\": 9}],
                 \"cards\": [{\"kind\": \"rhetoric\", \"refs\": [\"3.2.82-3.2.96\"], \"front\": \" Q \", \"back\": \"A\"},
                             {\"kind\": \"quote\", \"refs\": [\"9.9.9\"], \"front\": \"Q\", \"back\": \"A\"},
                             {\"kind\": \"quote\", \"refs\": [], \"front\": \"Q\", \"back\": \"A\"},
                             {\"kind\": \"theme\", \"front\": \"Q\", \"back\": \"A\"},
                             {\"kind\": \"gossip\", \"refs\": [], \"front\": \"Q\", \"back\": \"A\"}]}"
        app (tutor/parse-app jc block)]
    (is (= "teaching" (:phase app)))
    (is (= [{:id "irony" :name "Irony" :level 2}] (:skills app)) "a level outside 0-5 is dropped, not clamped")
    (is (= [{:kind "rhetoric" :front "Q" :back "A" :refs ["3.2.82-96"]} {:kind "theme" :front "Q" :back "A" :refs []}]
           (:cards app)))
    (is (= 3 (:dropped app)) "a wrong ref, a quote with no ref and an unknown kind")
    (is (:error (tutor/parse-app jc "not json")))
    (is (:error (tutor/parse-app jc nil)))))

(deftest replies-split-at-the-block
  (is (= ["Why?" "{}"] (tutor/split-reply "Why?\n<app>{}</app>")))
  (is (= ["Why?" nil] (tutor/split-reply "Why?")))
  (is (= ["Why?" "{\"a\""] (tutor/split-reply "Why?<app>{\"a\"")) "an unclosed block is still hidden"))

(def gen-visible-piece
  (gen/frequency
   [[4 (gen/fmap #(str/replace % "<app>" "<x>") gen/string-ascii)]
    [3 (gen/elements ["<" "<a" "<ap" "<app" "<x>" "a < b" "</app>"])]
    [2 (gen/elements ["Brutè—Caesar" "“quote”" "café" "→"])]]))

(def gen-visible-text
  (gen/fmap #(str/replace (apply str %) "<app>" "<x>")
            (gen/vector gen-visible-piece 0 4)))

(def gen-app-body
  (gen/fmap #(str/replace % "</app>" "") gen/string-ascii))

(def gen-reply-case
  (gen/let [visible gen-visible-text
            app gen-app-body
            mode (gen/elements [:closed :unclosed :absent])]
    {:visible visible
     :app app
     :mode mode
     :reply (case mode
              :closed (str visible "<app>" app "</app>")
              :unclosed (str visible "<app>" app)
              :absent visible)}))

(defspec streaming-prefix-is-monotonic-and-never-leaks-app 250
  {:reach #{:closed :unclosed :absent :partial-tag :unicode}}
  (prop/for-all [{:keys [visible mode reply]} gen-reply-case]
    (let [shown (mapv #(tutor/visible-prefix (subs reply 0 %)) (range (inc (count reply))))
          monotonic? (every? (fn [[a b]] (str/starts-with? b a)) (partition 2 1 shown))
          no-leak? (every? #(str/starts-with? visible %) shown)
          final (peek shown)
          final-ok? (if (= mode :absent)
                      (str/starts-with? visible final)
                      (= visible final))]
      (reached! mode)
      (reached! :partial-tag (boolean (re-find #"<(?:a|ap|app)?(?:[^a-z>]|$)|<x>" visible)))
      (reached! :unicode (boolean (re-find #"[^\x00-\x7F]" visible)))
      (and monotonic? no-leak? final-ok?))))

(defspec split-reply-agrees-with-visible-prefix-and-handles-nil 200
  {:reach #{:closed :unclosed :absent :partial-tag :unicode}}
  (prop/for-all [{:keys [visible app mode reply]} gen-reply-case]
    (let [[vis extracted] (tutor/split-reply reply)]
      (reached! mode)
      (reached! :partial-tag (str/includes? visible "<"))
      (reached! :unicode (boolean (re-find #"[^\x00-\x7F]" visible)))
      (and (= ["" nil] (tutor/split-reply nil))
           (= "" (tutor/visible-prefix nil))
           (= (str/trimr visible) vis)
           (if (= mode :absent)
             (nil? extracted)
             (and (= app extracted)
                  (= (str/trimr (tutor/visible-prefix reply)) vis)))))))

(defn- gen-app-payload [subj-key valid-ref]
  (let [good-kinds (if (= subj-key :play)
                     ["quote" "speaker" "theme" "rhetoric" "causality"]
                     ["concept" "mechanism" "design" "fact"])
        wrong-kind (if (= subj-key :play) "fact" "quote")
        no-ref-kind (if (= subj-key :play) "theme" "design")
        needs-ref-kind (if (= subj-key :play) "quote" "fact")
        gen-good-card (gen/let [k (gen/elements good-kinds)
                                f (gen/elements ["Question?" "  Recall this  "])
                                b (gen/elements ["Answer." "  Because  "])]
                        {:ok? true
                         :card {"kind" k
                                "refs" (if (contains? #{"quote" "speaker" "rhetoric" "fact"} k)
                                         [valid-ref]
                                         [])
                                "front" f
                                "back" b}})
        gen-bad-card (gen/elements
                      [{:ok? false :tag :non-map-card :card 123}
                       {:ok? false :tag :non-string-refs :card {"kind" no-ref-kind "refs" [123] "front" "Q" "back" "A"}}
                       {:ok? false :tag :non-string-refs :card {"kind" needs-ref-kind "refs" [valid-ref 42] "front" "Q" "back" "A"}}
                       {:ok? false :tag :non-string-refs :card {"kind" no-ref-kind "refs" valid-ref "front" "Q" "back" "A"}}
                       {:ok? false :tag :blank-back :card {"kind" no-ref-kind "refs" [] "front" "Q" "back" "   "}}
                       {:ok? false :tag :blank-front :card {"kind" no-ref-kind "refs" [] "front" "  " "back" "A"}}
                       {:ok? false :tag :wrong-kind :card {"kind" wrong-kind "refs" [valid-ref] "front" "Q" "back" "A"}}
                       {:ok? false :tag :missing-ref :card {"kind" needs-ref-kind "refs" [] "front" "Q" "back" "A"}}
                       {:ok? false :tag :bad-ref :card {"kind" needs-ref-kind "refs" ["99.99.99"] "front" "Q" "back" "A"}}])
        gen-skill (gen/elements
                   [{:ok? true :skill {"id" "s1" "name" "Irony" "level" 2}}
                    {:ok? true :skill {"name" "Close Reading" "level" 0}}
                    {:ok? false :tag :hostile-skills :skill 123}
                    {:ok? false :tag :hostile-skills :skill "not-a-map"}
                    {:ok? false :tag :hostile-skills :skill [1 2]}
                    {:ok? false :tag :punct-skill :skill {"name" "!!!" "level" 2}}
                    {:ok? false :tag :bad-level :skill {"name" "High" "level" 6}}
                    {:ok? false :tag :bad-level :skill {"name" "Low" "level" -1}}])]
    (gen/one-of
     [(gen/elements [{:non-object? true :raw nil}
                     {:non-object? true :raw "not json"}
                     {:non-object? true :raw "null"}
                     {:non-object? true :raw "[1, 2, 3]"}
                     {:non-object? true :raw "42"}
                     {:non-object? true :raw "\"hello\""}])
      (gen/let [phase (gen/elements ["diagnostic" "teaching" "assessment" "done" "bogus" nil 123])
                focus (gen/elements ["s1" nil 42])
                skills (gen/vector gen-skill 0 5)
                cards (gen/vector (gen/frequency [[2 gen-good-card] [3 gen-bad-card]]) 0 6)]
        {:non-object? false
         :phase phase
         :focus focus
         :skills skills
         :cards cards
         :raw (json/generate-string
               {"phase" phase
                "focus" focus
                "skills" (mapv :skill skills)
                "cards" (mapv :card cards)})})])))

(defspec parse-app-accepts-valid-and-rejects-hostile-json 250
  {:reach #{:play :guide :non-object :hostile-skills :punct-skill :non-string-refs :blank-back :valid-card :dropped-card}}
  (prop/for-all [[subj-key payload]
                 (gen/let [sk (gen/elements [:play :guide])
                           p (gen-app-payload sk (if (= sk :play) "3.2.82" "1.1.1"))]
                   [sk p])]
    (let [subj (if (= subj-key :play) @jc @laptop)
          res (tutor/parse-app subj (:raw payload))
          {:keys [card-kinds needs-ref]} (vocab/of subj)]
      (reached! subj-key)
      (if (:non-object? payload)
        (do (reached! :non-object)
            (string? (:error res)))
        (let [exp-good-cards (count (filter :ok? (:cards payload)))
              exp-bad-cards (count (remove :ok? (:cards payload)))
              exp-good-skills (count (filter :ok? (:skills payload)))]
          (doseq [s (:skills payload)]
            (when (:tag s) (reached! (:tag s))))
          (doseq [c (:cards payload)]
            (when (:tag c) (reached! (:tag c))))
          (reached! :valid-card (pos? exp-good-cards))
          (reached! :dropped-card (pos? exp-bad-cards))
          (and (nil? (:error res))
               (= exp-good-cards (count (:cards res)))
               (= exp-bad-cards (:dropped res))
               (= exp-good-skills (count (:skills res)))
               (every? (fn [sk]
                         (and (string? (:id sk)) (seq (:id sk))
                              (string? (:name sk)) (not (str/blank? (:name sk)))
                              (int? (:level sk)) (<= 0 (:level sk) 5)))
                       (:skills res))
               (every? (fn [c]
                         (and (contains? card-kinds (:kind c))
                              (string? (:front c)) (not (str/blank? (:front c)))
                              (string? (:back c)) (not (str/blank? (:back c)))
                              (every? #(and (refs/valid? (:idx subj) %) (= % (refs/normalise %))) (:refs c))
                              (or (seq (:refs c)) (not (needs-ref (:kind c))))))
                       (:cards res))))))))

(defspec focus-label-covers-all-kinds-and-malformed-scene 200
  {:reach #{:scene :act :character :theme :whole :passage :other :malformed-scene :play :guide}}
  (prop/for-all [subj-key (gen/elements [:play :guide])
                 kind (gen/elements ["scene" "act" "character" "theme" "whole" "passage" "other"])
                 malformed-scene? (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])
                 bad-scene (gen/elements ["3" "" "a.b" "3." ".2" nil])]
    (let [subj (if (= subj-key :play) @jc @laptop)
          value (case kind
                  "scene" (if malformed-scene? bad-scene "1.1")
                  "act" "1"
                  "character" (or (:id (first (:characters subj))) "brutus")
                  "theme" (or (:id (first (:themes subj))) "power")
                  "whole" nil
                  "passage" "1.1.1"
                  "custom-focus")
          label (tutor/focus-label subj {:kind kind :value value})]
      (reached! subj-key)
      (reached! (keyword kind))
      (reached! :malformed-scene (and (= kind "scene") malformed-scene?))
      (and (string? label)
           (if (and (= kind "scene") (not malformed-scene?))
             (not (str/starts-with? label "## "))
             true)))))
