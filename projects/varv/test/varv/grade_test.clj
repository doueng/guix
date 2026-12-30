(ns varv.grade-test
  (:require [babashka.fs :as fs]
            [varv.conversation :as conversation]
            [varv.grade :as grade]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(use-fixtures :once hermetic/fixture)

(defn- jsonl [f ms] (spit f (str/join (for [m ms] (str (json/generate-string m) "\n")))))

(defn- call [id code] {:id id :type "function" :function {:name "clojure" :arguments (json/generate-string {:code code})}})

(deftest metrics-outcomes-verdicts-and-the-report
  (let [dir (str (fs/create-temp-dir {:prefix "varv-grade-test"}))
        journal (str dir "/journal.edn")]
    (jsonl (str dir "/messages.jsonl")
           [{:role "user" :content "go"}
            {:role "assistant" :content "" :tool_calls [(call "c1" "($ \"grep -n x .\")") (call "c2" "(read-lines \"a\")")]}
            {:role "tool" :tool_call_id "c1" :content "x"}
            {:role "tool" :tool_call_id "c2" :content "err:\nboom"}
            {:role "assistant" :content "All done."}])
    (jsonl (str dir "/runs.jsonl")
           [{:kind "llm" :ms 30000 :usage {:input 5000 :output 300}}
            {:kind "tool" :tool-call-id "c1" :ms 6000 :status "ok"}
            {:kind "tool" :tool-call-id "c2" :ms 0 :status "error"}
            {:kind "llm" :ms 24000 :usage {:input 7000 :output 200}}])
    (is (= {:calls 2 :sh 1 :shell-share [1 2] :errors 1 :input 12000 :output 500 :minutes 1.0 :final "All done."} (grade/metrics dir)))
    (spit journal (str (pr-str {:workflow :change}) "\n" (pr-str {:type :attest :phase :verify}) "\n"))
    (is (= "verify (active)" (grade/wf-outcome journal)))
    (spit journal (str (pr-str {:type :done}) "\n") :append true)
    (is (= "done" (grade/wf-outcome journal)))
    (is (= {:verdict :worse :critique "It skipped the tests."} (grade/parse-verdict "It skipped the tests.\nVERDICT: worse")))
    (is (nil? (:verdict (grade/parse-verdict "no verdict line"))))
    (let [m (grade/metrics dir)
          md (grade/report {"W1/b" {:state :graded :data {:arm "b" :trace dir :original m :original-wf "done" :replay m :wf "done"
                                                          :blocked 0 :judge {:verdict :same}}}})]
      (is (str/includes? md (str "| " (fs/file-name dir) " | original |  | done | 2 | 1 | 50% (1/2) | 1 | 12k | 0k | 1.0 |  |  |")))
      (is (str/includes? md "| W1/b | b | graded | done | 2 | 1 | 50% (1/2) | 1 | 12k | 0k | 1.0 | 0 | same |"))
      (is (str/includes? md "| b | 1 | 50% (1/2) | 2 | 12k | {:same 1} |")))
    (let [out (str (fs/create-temp-dir {:prefix "varv-grade-replay"}))
          data {:out out :trace dir :prompt "go"}
          calls (atom 0)]
      (fs/copy-tree dir (str out "/conversation"))
      (let [seen (atom [])]
        (with-redefs [babashka.process/shell (fn [opts & _]
                                               (swap! calls inc)
                                               (swap! seen conj (:in opts))
                                               {:out (json/generate-string {:result "Candidate B was cleaner.\nVERDICT: B"})})]
          (is (nil? (:judge (grade/grade data {:judge false}))))
          (is (zero? @calls) "{:judge false} spends no judge call")
          (let [j1 (:judge (grade/grade data {:order :original-first}))
                j2 (:judge (grade/grade data {:order :replay-first}))]
            (is (= :better (:verdict j1)) "B wins when replay is B => :better")
            (is (= :worse (:verdict j2)) "B wins when original is B => :worse")
            (is (every? #(and (str/includes? % "## Candidate A")
                              (str/includes? % "## Candidate B")
                              (not (str/includes? % "ORIGINAL"))
                              (not (str/includes? % "REPLAY")))
                        @seen)
                "judge sees only blinded Candidate A / Candidate B labels")
            (is (re-matches #"replay-judge:opus:[0-9a-f]{8}" (:labeler j1)))
            (is (= 2 @calls))))))))

(def ^:private gen-turn
  "One turn: a model call that says something or runs a tool that worked or failed."
  (gen/hash-map :say (gen/elements ["" "Working." "All done."])
                :code (gen/elements [nil "($ \"grep -n x .\")" "($ \"make\")" "(read-lines \"a\")"])
                :ok? gen/boolean
                :ms (gen/choose 0 90000)
                :input (gen/choose 0 9000)
                :output (gen/choose 0 900)))

(defn- turn-rows
  [id {:keys [say code ok? ms input output]}]
  {:messages (cond-> [(cond-> {:role "assistant" :content say} code (assoc :tool_calls [(call id code)]))]
               code (conj {:role "tool" :tool_call_id id :content (if ok? "x" "err:\nboom")}))
   :runs (cond-> [{:kind "llm" :ms ms :usage {:input input :output output}}]
           code (conj {:kind "tool" :tool-call-id id :ms ms :status (if ok? "ok" "error")}))
   :words? (seq say)})

(deftest property-a-rollover-changes-no-metric
  (props/check "metrics across rollovers" 60
               (prop/for-all [turns (gen/vector gen-turn 1 8)
                              cuts (gen/vector (gen/choose 0 8) 0 3)]
                 (let [root (str (fs/create-temp-dir {:prefix "varv-grade-chain"}))
                       turns (map-indexed #(turn-rows (str "c" %1) %2) turns)
                       write! (fn [dir ts]
                                (jsonl (str dir "/messages.jsonl") (cons {:role "user" :content "go"} (mapcat :messages ts)))
                                (jsonl (str dir "/runs.jsonl") (mapcat :runs ts)))
                       whole (str (fs/create-dirs (fs/path root "whole")))
                       first-dir (str (fs/create-dirs (fs/path root "part-0")))
                       bounds (concat [0] (sort (map #(min % (count turns)) cuts)) [(count turns)])
                       parts (map (fn [[a b]] (take (- b a) (drop a turns))) (partition 2 1 bounds))]
                   (try
                     (write! whole turns)
                     (reduce (fn [[dir i] ts]
                               (write! dir ts)
                               [(when (< i (count parts)) (conversation/continue! dir (str "part-" i))) (inc i)])
                             [first-dir 1] parts)
                     (props/reached! :rolled-over (< 1 (count (filter seq parts))))
                     (props/reached! :rolled-over-twice (< 2 (count (filter seq parts))))
                     (props/reached! :last-words-before-a-rollover (and (some :words? turns) (not-any? :words? (last parts))))
                     (= (grade/metrics whole) (grade/metrics first-dir))
                     (finally (fs/delete-tree root)))))
               :fast 60
               :reach #{:rolled-over :rolled-over-twice :last-words-before-a-rollover}))

(deftest property-swapped-judge-cancels-position-bias-and-tracks-verbosity
  (props/check "order-swapped judging and verbosity accounting" 80
               (prop/for-all [raw-a-first (gen/elements [:A :B :tie])
                              raw-b-first (gen/elements [:A :B :tie])
                              orig-len (gen/choose 0 400)
                              replay-len (gen/choose 0 400)]
                 (let [orig {:final (apply str (repeat orig-len "a"))}
                       repl {:final (apply str (repeat replay-len "b"))}
                       seen (atom [])
                       ask (fn [_ _ input]
                             (let [n (count (swap! seen conj input))
                                   raw (if (= 1 n) raw-a-first raw-b-first)]
                               (str "Pass " n ".\nVERDICT: " (name raw))))
                       res (grade/judge "fix bug" orig repl {:ask ask})
                       v1 (case raw-a-first :A :worse :B :better :tie :same)
                       v2 (case raw-b-first :A :better :B :worse :tie :same)
                       agree? (= v1 v2)]
                   (props/reached! :agreed (and agree? (not= :same v1)))
                   (props/reached! :position-bias-flipped (and (not agree?) (not= :same v1) (not= :same v2)))
                   (props/reached! :winner-longer (true? (get-in res [:verbosity :winner-longer?])))
                   (props/reached! :winner-shorter (false? (get-in res [:verbosity :winner-longer?])))
                   (and (= 2 (count @seen))
                        (= :swapped (:order res))
                        (= (not agree?) (:order-flip? res))
                        (= (if agree? v1 :same) (:verdict res))
                        (= orig-len (get-in res [:verbosity :original-chars]))
                        (= replay-len (get-in res [:verbosity :replay-chars])))))
               :fast 80
               :reach #{:agreed :position-bias-flipped :winner-longer :winner-shorter}))

(deftest blinding-leaks-and-intention-to-treat-summary
  (is (empty? (grade/blinding-leaks {:prompt "Fix the status line." :arm "trimmed" :init "/tmp/a.clj" :cwd "/work/app"})))
  (is (= [{:field :arm :term "candidate"}
          {:field :init :term "eval"}
          {:field :prompt :term "rubric"}]
         (grade/blinding-leaks {:prompt "Score against rubric." :arm "candidate-1" :init "/var/tmp/varv-eval/init.clj"})))
  (let [m {:calls 1 :sh 0 :shell-share [0 1] :errors 0 :input 1000 :output 100 :minutes 0.1 :final "ok"}
        md (grade/report {"W1/a" {:state :graded
                                  :data {:arm "a" :trace "/tmp/W1" :original m :original-wf "done" :replay m :wf "done"
                                         :blocked 0 :negative-control? true :blinding-leaks [{:field :arm :term "eval"}]
                                         :judge {:verdict :same :order-flip? true :verbosity {:winner-longer? nil}}}}
                          "W2/a" {:state :failed :data {:arm "a" :reason :lost}}})]
    (is (str/includes? md "| arm | assigned | graded | non-graded | order flips | winner longer | neg-ctrl | leaks |"))
    (is (str/includes? md "| a | 2 | 1 | 1 | 1 | - | 1 | 1 |"))))
