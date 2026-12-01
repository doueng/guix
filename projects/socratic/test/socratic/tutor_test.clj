(ns socratic.tutor-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [socratic.spec :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [socratic.subjects :as subjects]
            [socratic.tutor :as tutor]))

(def jc (delay (subjects/subject "julius-caesar")))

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
  (let [idx (:idx @jc)
        block "{\"phase\": \"teaching\", \"skills\": [{\"id\": \"irony\", \"name\": \"Irony\", \"level\": 2}, {\"name\": \"Bad level\", \"level\": 9}],
                 \"cards\": [{\"kind\": \"rhetoric\", \"refs\": [\"3.2.82-3.2.96\"], \"front\": \" Q \", \"back\": \"A\"},
                             {\"kind\": \"quote\", \"refs\": [\"9.9.9\"], \"front\": \"Q\", \"back\": \"A\"},
                             {\"kind\": \"quote\", \"refs\": [], \"front\": \"Q\", \"back\": \"A\"},
                             {\"kind\": \"theme\", \"front\": \"Q\", \"back\": \"A\"},
                             {\"kind\": \"gossip\", \"refs\": [], \"front\": \"Q\", \"back\": \"A\"}]}"
        app (tutor/parse-app idx block)]
    (is (= "teaching" (:phase app)))
    (is (= [{:id "irony" :name "Irony" :level 2}] (:skills app)) "a level outside 0-5 is dropped, not clamped")
    (is (= [{:kind "rhetoric" :front "Q" :back "A" :refs ["3.2.82-96"]} {:kind "theme" :front "Q" :back "A" :refs []}]
           (:cards app)))
    (is (= 3 (:dropped app)) "a wrong ref, a quote with no ref and an unknown kind")
    (is (:error (tutor/parse-app idx "not json")))
    (is (:error (tutor/parse-app idx nil)))))

(deftest replies-split-at-the-block
  (is (= ["Why?" "{}"] (tutor/split-reply "Why?\n<app>{}</app>")))
  (is (= ["Why?" nil] (tutor/split-reply "Why?")))
  (is (= ["Why?" "{\"a\""] (tutor/split-reply "Why?<app>{\"a\"")) "an unclosed block is still hidden"))

(def gen-text (gen/fmap #(str/replace % "<" "‹") gen/string-ascii))

(defspec streaming-never-shows-the-block 300
  (prop/for-all [visible gen-text app gen/string-ascii cut gen/nat]
    (let [reply (str visible "<app>" app "</app>")
          shown (map #(tutor/visible-prefix (subs reply 0 %)) (range (inc (count reply))))]
      (and (every? #(not (str/includes? % "<app")) shown)
           (every? #(str/starts-with? visible %) shown)
           (= visible (tutor/visible-prefix reply))))))
