(ns varv.skill-review-test
  "Closing vents, the skill reviewer's budget and monthly cap, its cap of four
  proposals per run, and the skills' retirement metadata (T497)."
  (:require [varv.hermetic :as hermetic :refer [wait-for]]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.super.skill-review :as review]
            [varv.super.vents :as vents]
            [varv.workflow :as workflow]))

(use-fixtures :once hermetic/fixture)

(defn- tmp [prefix] (str (fs/create-temp-dir {:prefix prefix})))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest vents-close-with-a-status-and-a-link-and-reopen
  (let [dir (tmp "vents")]
    ;; A log written before vents had ids: they get v1 and v2 from their lines,
    ;; and a line that does not parse keeps its number.
    (spit (vents/log-file dir) (str "{\"at\":\"2026-12-10T10:00:00Z\",\"from\":\"W1\",\"text\":\"slot held\"}\n"
                                    "not json\n"
                                    "{\"at\":\"2026-12-11T10:00:00Z\",\"from\":\"W2\",\"text\":\"slot held again\"}\n"))
    (is (= ["v1" "v3"] (mapv :id (vents/all dir))))
    (is (= "v4" (:id (vents/append! dir {:at "2026-12-12T10:00:00Z" :from "router" :text "popup slow"}))))
    (is (every? #(= "open" (:status %)) (vents/all dir)) "a new vent is open")
    (testing "each status names what it needs"
      (is (= :status (:field (refusal #(vents/close! dir "owner" {:id "v1" :status "fixed"})))))
      (is (= :id (:field (refusal #(vents/close! dir "owner" {:id "v9" :status "wontfix"})))))
      (is (= :by (:field (refusal #(vents/close! dir "owner" {:id "v1" :status "addressed"}))))
          "addressed names what resolved it")
      (is (= :of (:field (refusal #(vents/close! dir "owner" {:id "v3" :status "duplicate" :of "v3"}))))
          "a duplicate names another vent")
      (is (= :of (:field (refusal #(vents/close! dir "owner" {:id "v3" :status "duplicate" :of "v77"}))))))
    (is (= {:id "v1" :status "addressed" :by "skill heavy-slot" :link "/c/abc" :closed-by "W9"}
           (select-keys (vents/close! dir "W9" {:id "v1" :status :addressed :by "skill heavy-slot" :link "/c/abc"})
                        [:id :status :by :link :closed-by])))
    (is (= {:status "duplicate" :of "v1"} (select-keys (vents/close! dir "owner" {:id "v3" :status "duplicate" :of "v1"}) [:status :of])))
    (is (= ["v4"] (mapv :id (vents/listing dir {:status "open"}))) "the open ones")
    (is (= ["v1" "v3" "v4"] (mapv :id (vents/listing dir {}))) "without a status, all")
    (vents/close! dir "owner" {:id "v1" :status "open"})
    (is (= ["v1" "v4"] (mapv :id (vents/listing dir {:status :open}))) "the latest record wins, so a vent reopens")))

(deftest token-equivalents-price-the-window-as-t416-measured-it
  (is (= 1000.0 (double (review/token-equivalents {:input 1000}))))
  ;; 200k context, 2k written, 500 output: 200k*0.05 + 2k*2 + 500*5 = 16.5k.
  (is (= 16500.0 (double (review/token-equivalents {:input 202000 :cached 200000 :written 2000 :output 500}))))
  (let [dir (tmp "conv")]
    (spit (str (fs/path dir "runs.jsonl"))
          (str/join "\n" (map json/generate-string
                                [{:kind "llm" :ms 2000 :usage {:input 202000 :cached 200000 :written 2000 :output 500}}
                                 {:kind "tool" :ms 60000}
                                 {:kind "llm" :ms 1000 :usage {:input 1000}}
                                 {:kind "other" :ms 999999}])))
    (is (= {:tokens 17500.0 :active-ms 63000} (update (review/spend [dir]) :tokens double))
        "tokens from model requests, time from requests and tool calls only")))

(def ^:private limits (assoc review/defaults :run-tokens 1000 :run-minutes 2 :month-tokens 2500 :every-hours 24 :after-vents 3))

(deftest a-run-over-its-token-or-time-budget-is-over
  (is (nil? (review/over-budget limits {:tokens 1000 :active-ms 120000})) "at the budget is within it")
  (is (re-find #"1001 token-equivalents, over the run budget of 1000" (review/over-budget limits {:tokens 1001 :active-ms 0})))
  (is (re-find #"over the run budget of 2" (review/over-budget limits {:tokens 0 :active-ms 120001}))))

(defn- vent [id at] {:id id :at at :status "open"})
(def ^:private now (java.time.Instant/parse "2026-12-20T12:00:00Z"))

(deftest a-review-is-due-daily-or-after-enough-vents-within-the-monthly-cap
  (is (= {:start true :new 1} (review/due limits [] [(vent "v1" "2026-12-01T00:00:00Z")] now)) "the first run waits for nothing but a vent")
  (is (nil? (review/due limits [] [] now)) "no vents, no run")
  (is (nil? (review/due (assoc limits :enabled false) [] [(vent "v1" "2026-12-01T00:00:00Z")] now)))
  (let [ran [{:worker "W1" :started "2026-12-20T06:00:00Z" :ended "2026-12-20T07:00:00Z" :tokens 900}]]
    (is (nil? (review/due limits ran [(vent "v1" "2026-12-20T08:00:00Z")] now)) "one new vent within the day waits")
    (is (nil? (review/due limits ran [(vent "v1" "2026-12-19T08:00:00Z")] (java.time.Instant/parse "2026-12-21T12:00:00Z")))
        "a vent the last run already saw is not new")
    (is (:start (review/due limits ran [(vent "v1" "2026-12-20T08:00:00Z")] (java.time.Instant/parse "2026-12-21T06:00:00Z")))
        "a day later it runs")
    (is (= {:start true :new 3} (review/due limits ran (for [i (range 3)] (vent (str "v" i) "2026-12-20T08:00:00Z")) now))
        "enough new vents run it at once")
    (is (nil? (review/due limits (conj ran {:worker "W2" :started "2026-12-20T09:00:00Z"}) [(vent "v1" "2026-12-20T10:00:00Z")]
                          (java.time.Instant/parse "2026-12-22T06:00:00Z")))
        "never two runs at once"))
  (testing "the month's cap"
    (let [spent [{:worker "W1" :started "2026-12-02T06:00:00Z" :ended "x" :tokens 1000}
                 {:worker "W2" :started "2026-11-30T06:00:00Z" :ended "x" :tokens 5000}]
          v [(vent "v1" "2026-12-19T08:00:00Z")]]
      (is (= 1000 (review/month-spent spent now nil)) "last month's run does not count")
      (is (:start (review/due limits spent v now)) "1000 spent + a 1000 run fits 2500")
      (is (re-find #"spent 1600 of 2500"
                   (:blocked (review/due limits (conj spent {:worker "W3" :started "2026-12-10T06:00:00Z" :ended "x" :tokens 600}) v now)))
          "1600 + 1000 would pass the cap, so it does not start")
      (is (:start (review/due limits (conj spent {:worker "W3" :started "2026-12-10T06:00:00Z" :ended "x" :tokens 600}) v
                              (java.time.Instant/parse "2027-01-02T06:00:00Z")))
          "a new month starts afresh"))))

(def ^:private proposal
  {:kind :question :text "Skill heavy-slot: wait for the slot instead of retrying"
   :options review/answer-options :recommended "accept"
   :details "Evidence: vents v1, v3; sessions super-W685\nEffect: no more held-slot vents\nRetire when: no heavy-slot vent for 30 days"})

(deftest a-run-proposes-at-most-four-edits-each-with-evidence-effect-and-retirement
  (is (every? nil? (for [n (range 4)] (review/ask-refusal review/defaults n proposal))))
  (is (re-find #"at most 4" (review/ask-refusal review/defaults 4 proposal)))
  (is (re-find #"Retire when" (review/ask-refusal review/defaults 0 (update proposal :details str/replace "Retire when" "Drop when"))))
  (is (re-find #"Evidence" (review/ask-refusal review/defaults 0 (dissoc proposal :details))))
  (is (re-find #"accept, defer and dismiss" (review/ask-refusal review/defaults 0 (assoc proposal :options [{:id "yes" :label "Yes"}])))))

(deftest every-varv-skill-records-why-it-exists-and-when-to-retire-it
  (let [skills (review/skills workflow/skills-dir)]
    (is (seq skills))
    (doseq [{:keys [name created-because retire-when]} skills]
      (is (not (str/blank? created-because)) (str name " has no created-because"))
      (is (not (str/blank? retire-when)) (str name " has no retire-when")))))

(deftest the-brief-carries-the-open-vents-their-transcripts-the-skills-and-past-answers
  (let [b (review/brief review/defaults
                        {:vents [(assoc (vent "v1" "2026-12-10T00:00:00Z") :from "W685" :thread "T445" :text "colab hangs")
                                 (assoc (vent "v2" "2026-12-11T00:00:00Z") :status "wontfix" :from "W1" :text "closed one")]
                         :conversation-of {"W685" "/conv/super-W685/messages.jsonl"}
                         :skills [{:name "property-tests" :path "/s/property-tests/SKILL.md" :uses 3 :retire-when "lint does it"}]
                         :past [{:text "Skill x: y" :answer "dismiss"}]})]
    (is (str/includes? b "- v1 2026-12-10 W685 (T445): colab hangs\n  transcript: /conv/super-W685/messages.jsonl"))
    (is (not (str/includes? b "closed one")) "only open vents")
    (is (str/includes? b "property-tests /s/property-tests/SKILL.md uses: 3"))
    (is (str/includes? b "retire when: lint does it"))
    (is (str/includes? b "Skill x: y -> dismiss"))
    (is (str/includes? b "at most 4 edits"))
    (is (str/includes? b "600000 token-equivalents and 20 minutes"))))

(deftest the-controller-starts-a-review-holds-it-to-four-asks-and-cancels-it-over-budget
  (let [dir (tmp "varv-super")
        conversations (tmp "varv-super-conv")
        repo (tmp "varv-repo")
        opened (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :skill-review true
                         :policy {:projects {"varv" {:repo repo :check "true"}}
                                  :skill-review {:run-tokens 50000 :month-tokens 120000 :after-vents 1}}
                         :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path repo (str (:thread w) "-" (:generation w))))))
                                  :open! (fn [spec] (swap! opened conj spec) (str "buf-" (:conversation spec)))
                                  :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        call (fn [req] (client/call! dir req))]
    (try
      (is (empty? (review/runs dir)) "no vents, no review")
      (let [v (:ok (call {:command :vent! :args {:text "the heavy slot held my screenshot"}}))]
        (reset! (:review-at c) 0) (call {:command :poke})
        (is (wait-for #(seq (review/runs dir))))
        (let [{:keys [worker thread]} (first (review/runs dir))
              w (get-in @(:state c) [:workers worker])
              token (do (wait-for #(:token (last @opened))) (:token (last @opened)))]
          (is (= "Skill review" (get-in @(:state c) [:threads thread :title])))
          (is (= "skill-review" (name (:workflow w))))
          (is (str/includes? (:brief w) (str (:id v) " ")) "the brief lists the vent")
          (testing "four proposals and no more"
            (doseq [n (range 4)]
              (is (:ok (call {:token token :command :ask! :args (assoc proposal :text (str "Skill s" n ": p"))}))))
            (let [r (call {:token token :command :ask! :args proposal})]
              (is (= :invalid (:error r)))
              (is (re-find #"at most 4" (:message r)))))
          (testing "over its token budget it is cancelled and its spend recorded"
            (spit (str (fs/path conversations (:conversation w) "runs.jsonl"))
                  (str (json/generate-string {:kind "llm" :ms 1000 :usage {:input 60000}}) "\n") :append true)
            (reset! (:review-at c) 0) (call {:command :poke})
            (is (wait-for #(:ended (first (review/runs dir)))))
            (let [run (first (review/runs dir))]
              (is (re-find #"budget: spent 60000" (:why run)))
              (is (= 60000.0 (double (:tokens run)))))
            (is (wait-for #(#{:cancelling :cancelled} (get-in @(:state c) [:workers worker :state])))))
          (testing "the next vent starts the next run: 60000 spent + a 50000 run fits the month's 120000"
            (call {:command :vent! :args {:text "another"}})
            (reset! (:review-at c) 0) (call {:command :poke})
            (is (wait-for #(= 2 (count (review/runs dir)))))
            (let [w2 (:worker (second (review/runs dir)))]
              (is (not= worker w2)))
            (is (= 1 (count (filter #(= "Skill review" (:title %)) (vals (:threads @(:state c))))))
                "runs share one thread"))))
      (finally (super/stop! c)))))
