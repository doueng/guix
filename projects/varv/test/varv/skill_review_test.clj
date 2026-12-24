(ns varv.skill-review-test
  "Closing vents, the skill reviewer's budget and monthly cap, its cap of four
  proposals per run, and the skills' retirement metadata (T497)."
  (:require [varv.hermetic :as hermetic :refer [wait-for]]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]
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
  (is (= 16500.0 (double (review/token-equivalents {:input 202000 :cached 200000 :written 2000 :output 500})))))

(defn- vent [id at] {:id id :at at :status "open"})

(def ^:private gen-spend-case
  "Records for one or two conversations' runs.jsonl, with the llm time and input
  tokens they hold, and a budget near them."
  (gen/let [llm (gen/vector (gen/tuple (gen/elements [0 1 999 60000 600000]) (gen/elements [0 1 1000])) 0 6)
            tool (gen/vector (gen/elements [0 1 60000 600257 86400000]) 0 4)
            junk (gen/vector (gen/elements ["not json" "{}" "[]" "{\"kind\":\"llm\"}" "{\"kind\":\"agent\",\"ms\":999999999}"]) 0 3)
            order (gen/vector gen/nat 13)
            split (gen/choose 0 13)
            missing? gen/boolean
            token-slack (gen/elements [-1 0 1 500])
            time-slack (gen/elements [-1 0 1 60000])
            landing? gen/boolean]
    (let [lines (concat (for [[ms input] llm] (json/generate-string {:kind "llm" :ms ms :usage {:input input}}))
                        (for [ms tool] (json/generate-string {:kind "tool" :ms ms}))
                        junk)]
      {:files (split-at split (map second (sort-by first (map vector (concat order (range)) lines))))
       :missing? missing? :tool-ms (reduce + tool) :llm-ms (reduce + (map first llm)) :input (reduce + (map second llm))
       :token-slack token-slack :time-slack time-slack :landing? landing?})))

(deftest property-a-run-pays-for-model-time-and-tokens-and-never-for-waiting-on-a-tool
  (props/check "review spend" 200
               (prop/for-all [{:keys [files missing? tool-ms llm-ms input token-slack time-slack landing?]} gen-spend-case]
                 (let [root (tmp "review-spend")
                       dirs (vec (map-indexed (fn [i lines]
                                                (let [d (str (fs/create-dirs (fs/path root (str i))))]
                                                  (spit (str (fs/path d "runs.jsonl")) (str/join "\n" lines))
                                                  d))
                                              files))
                       {:keys [tokens active-ms] :as spent} (review/spend (cond-> dirs missing? (conj (str (fs/path root "none")))))
                       ;; Slack is how far the budget sits above what was spent, so -1 is just over.
                       why (review/over-budget {:run-tokens (+ input token-slack) :run-minutes (/ (+ llm-ms time-slack) 60000)} spent landing?)]
                   (fs/delete-tree root)
                   (props/reached! :waited-longer-than-it-worked (> tool-ms (max 1 llm-ms)))
                   (props/reached! :over-time-while-landing (and landing? (neg? time-slack) (not (neg? token-slack))))
                   (props/reached! :over-time-before-an-answer (and (not landing?) (neg? time-slack) (not (neg? token-slack))))
                   (props/reached! :over-tokens-while-landing (and landing? (neg? token-slack)))
                   (props/reached! :exactly-at-both-budgets (= 0 token-slack time-slack))
                   (and (== llm-ms active-ms) (== input tokens)
                        (cond (neg? token-slack) (boolean (some-> why (str/includes? "token-equivalents")))
                              (and (neg? time-slack) (not landing?)) (boolean (some-> why (str/includes? "minutes")))
                              :else (nil? why)))))
               :fast 200
               :reach #{:waited-longer-than-it-worked :over-time-while-landing :over-time-before-an-answer
                        :over-tokens-while-landing :exactly-at-both-budgets}))

(def ^:private cadence {:enabled true :every-hours 24 :min-hours 12 :after-vents 3 :run-tokens 1000 :month-tokens 2500})

(def ^:private gen-timeline
  "Minutes pass, vents arrive and close, and a review runs whenever one is due.
  Each case weighs the steps differently; times sit around the cadence's hours."
  (let [minutes (gen/frequency [[4 (gen/elements [1 2 60 719 720 721 1439 1440 1441])] [1 (gen/choose 1 20000)]])
        steps {:vent (gen/fmap #(vector :vent %) (gen/choose 1 4))
               :close (gen/fmap #(vector :close %) gen/nat)
               :pass (gen/fmap #(vector :pass %) minutes)
               :end (gen/let [m minutes tokens (gen/elements [0 1 499 500 501 1000 1500])] [:end m tokens])}]
    (gen/let [legacy? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
              enabled? (gen/frequency [[9 (gen/return true)] [1 (gen/return false)]])
              weights (gen/vector (gen/choose 1 6) (count steps))
              n (gen/frequency [[1 (gen/choose 0 8)] [3 (gen/choose 9 60)]])
              tape (gen/vector (gen/frequency (mapv (fn [w g] [w g]) weights (vals steps))) n)
              ;; Runs that already happened: one, or two that used up the month.
              ran (gen/elements [[] [[:vent 1] [:pass 1] [:end 1 0]]
                                 [[:vent 1] [:pass 1] [:end 1 1000] [:vent 1] [:pass 1440] [:end 1 1500]]])
              late (gen/elements [[] [[:vent 1] [:pass 719]] [[:vent 2] [:pass 1436]] [[:vent 3] [:pass 1440]]])]
      {:legacy? legacy? :enabled? enabled? :tape (vec (concat ran (when (seq ran) late) tape))})))

(defn- cadence-problem
  "Play INPUT against review/due with a ledger on disk, and return the first step
  where it differs from the model, or nil. The model keeps, for each vent, whether
  a review has listed it, where the ledger only keeps the newest id."
  [{:keys [legacy? enabled? tape]}]
  (let [dir (tmp "review-cadence")
        start (java.time.Instant/parse "2026-12-20T12:00:00Z")
        at #(.plus ^java.time.Instant start (java.time.Duration/ofMinutes %))
        month #(let [z (.atZone ^java.time.Instant (at %) java.time.ZoneOffset/UTC)] [(.getYear z) (.getMonthValue z)])]
    (try
      (loop [[[op a b :as step] & more] tape
             {:keys [now vents live ended spent] :as m} {:now 0 :vents [] :live nil :ended nil :spent {}}]
        (if-not step
          nil
          (case op
            :vent (recur more (reduce (fn [m _] (-> m (update :now inc) (update :vents conj {:at (inc (:now m)) :open? true :listed? false}))) m (range a)))
            :close (recur more (cond-> m (seq vents) (assoc-in [:vents (mod a (count vents)) :open?] false)))
            :end (if-not live
                   (recur more m)
                   (let [now (+ now a)]
                     (review/record! dir {:event "ended" :at (str (at now)) :worker (:worker live) :tokens b :why "done"})
                     (recur more (assoc m :now now :live nil :ended now :spent (update spent (month (:start live)) (fnil + 0) b)))))
            :pass (let [now (+ now a)
                        shown (vec (map-indexed (fn [i v] {:id (str "v" (inc i)) :at (str (at (:at v))) :status (if (:open? v) "open" "addressed")}) vents))
                        got (review/due (assoc cadence :enabled enabled?) (review/runs dir) shown (at now))
                        unlisted (count (filter #(and (:open? %) (not (:listed? %))) vents))
                        gap (when ended (- now ended))
                        due? (and enabled? (not live) (pos? unlisted)
                                  (or (nil? gap) (>= gap 1440) (and (>= gap 720) (>= unlisted 3))))
                        room? (<= (+ (get spent (month now) 0) 1000) 2500)
                        want (cond (not due?) nil room? {:start true :new unlisted} :else :blocked)
                        worker (str "W" now)]
                    (props/reached! :first-run (and due? (nil? gap)))
                    (props/reached! :storm-inside-the-cooldown (and gap enabled? (not live) (< gap 720) (>= unlisted 3)))
                    (props/reached! :many-after-the-cooldown (and due? gap (< gap 1440)))
                    (props/reached! :few-wait-for-the-day (and gap enabled? (not live) (<= 720 gap 1439) (< 0 unlisted 3)))
                    (props/reached! :only-listed-vents-open (and gap (not live) (>= gap 1440) (zero? unlisted) (some :open? vents)))
                    (props/reached! :arrived-during-the-last-run (and due? gap (not legacy?) (some #(and (:open? %) (not (:listed? %)) (< (:at %) ended)) vents)))
                    (props/reached! :ledger-without-ids (and due? gap legacy?))
                    (props/reached! :month-spent (= :blocked want))
                    (cond (not= want (if (:blocked got) :blocked got)) {:step step :now now :want want :got got}
                          (:start got) (do (review/record! dir (cond-> {:event "started" :at (str (at now)) :worker worker :thread "T1"}
                                                                 (not legacy?) (assoc :last-vent (review/last-vent shown))))
                                           (recur more (assoc m :now now :live {:worker worker :start now}
                                                              :vents (mapv #(assoc % :listed? true) vents))))
                          :else (recur more (assoc m :now now)))))))
      (finally (fs/delete-tree dir)))))

(deftest property-a-review-follows-new-vents-after-a-cooldown-within-the-months-cap
  (props/check "review cadence" 200
               (prop/for-all [input gen-timeline] (nil? (cadence-problem input)))
               :explain cadence-problem
               :reach #{:first-run :storm-inside-the-cooldown :many-after-the-cooldown :few-wait-for-the-day
                        :only-listed-vents-open :arrived-during-the-last-run :ledger-without-ids :month-spent}))

(def ^:private gen-clauses
  "Prompt source as [line condition]: a code line and the retire-when comment
  above it, or nil."
  (gen/vector (gen/tuple (gen/elements ["\"- a rule\"" "(str x" "\"says ; retire-when: inside a string\"" "\"é — ü\""])
                         (gen/elements [nil nil "no vent about X for 30 days" "x" "wf does it: itself"])
                         (gen/elements [[] [""] ["; another comment"] ["" ";; two"]])
                         (gen/elements ["; " "  ;; " ";"]))
              0 12))

(deftest property-each-temporary-clause-is-paired-with-its-own-condition
  (props/check "prompt clauses" 200
               (prop/for-all [rules gen-clauses trailing? gen/boolean]
                 (let [[lines want] (reduce (fn [[lines want] [code condition between mark]]
                                              (let [lines (into (cond-> lines condition (conj (str mark "retire-when: " condition))) between)]
                                                [(conj lines (str "    " code))
                                                 (cond-> want condition (conj {:line (inc (count lines)) :clause code :retire-when condition}))]))
                                            [[] []] rules)
                       lines (cond-> lines trailing? (conj "; retire-when: nothing follows"))]
                   (props/reached! :several-conditions (> (count want) 1))
                   (props/reached! :a-comment-between (some (fn [[_ condition between]] (and condition (seq between))) rules))
                   (props/reached! :a-clause-without-one (some (fn [[_ condition]] (nil? condition)) rules))
                   (= want (review/prompt-clauses (str/join "\n" lines)))))
               :reach #{:several-conditions :a-comment-between :a-clause-without-one}))

(deftest property-the-reviewer-knows-every-skill-and-owns-only-varvs
  (props/check "skill discovery" 40
               (prop/for-all [own (gen/frequency [[1 (gen/return #{})] [2 (gen/set (gen/elements ["a" "b" "kaj"]))]])
                              agents (gen/set (gen/elements ["guix" "kaj"]))
                              pi (gen/set (gen/elements ["obs" "kaj" "explain"]))]
                 (let [root (tmp "review-skills")
                       write! (fn [dir names]
                                (doseq [n names]
                                  (let [d (fs/create-dirs (fs/path root dir n))]
                                    (spit (str (fs/path d "SKILL.md")) (str "---\nname: " n "\ndescription: d\n---\n")))))
                       _ (write! "projects/varv/skills" own)
                       _ (write! ".agents/skills" agents)
                       _ (write! "desktop/pi/agent/skills" pi)
                       found (review/all-skills (str (fs/path root "projects/varv/skills")))
                       there? (every? #(fs/exists? (:path %)) found)]
                   (fs/delete-tree root)
                   (props/reached! :same-name-in-two-places (some own (concat agents pi)))
                   (props/reached! :no-own-skills (and (empty? own) (seq pi)))
                   (and there?
                        (= (frequencies (concat (map vector own (repeat false)) (map vector (concat agents pi) (repeat true))))
                           (frequencies (map (juxt :name (comp boolean :read-only)) found))))))
               :fast 40
               :reach #{:same-name-in-two-places :no-own-skills}))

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
                                  :skill-review {:run-tokens 50000 :month-tokens 120000 :after-vents 1 :min-hours 0}}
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

(def ^:private gen-review-case
  "What a review Worker spent, whether the person answered its ask, and whether the
  three reports that follow it are of one problem."
  (gen/let [storm? gen/boolean
            answer (gen/elements [nil :none :none "accept" "defer"])
            llm-minutes (gen/elements [0 19 21 21 45])
            tool-minutes (gen/elements [0 21 600])
            over-tokens? (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])]
    {:storm? storm? :answer answer :llm-minutes llm-minutes :tool-minutes tool-minutes :over-tokens? over-tokens?}))

(defn- review-run-problem
  "Run one review on a real controller under a virtual clock, spend what the case
  says, and return what broke, or nil: the Worker is cancelled only over a
  budget that still applies, and the next review waits out the cooldown, and longer
  when all that is new is one outage."
  [{:keys [storm? answer llm-minutes tool-minutes over-tokens?]}]
  (let [root (tmp "review-run")
        clock (atom (.toEpochMilli (java.time.Instant/parse "2026-12-03T12:00:00Z")))
        conversations (str (fs/path root "conv"))
        opened (atom [])
        c (super/init-controller!
           {:dir (str (fs/path root "super")) :conversations conversations :single-threaded? true :skip-lock? true
            :skill-review true :now #(deref clock)
            :policy {:projects {"varv" {:repo root :check "true"}}
                     :skill-review {:run-tokens 50000 :run-minutes 20 :min-hours 12 :after-vents 2}}
            :sessions {:machine (constantly {:mem-total-mb 16384 :mem-available-mb 8192 :swap-used-mb 0})}
            :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path root "ws" (str (:thread w) "-" (:generation w))))))
                     :open! (fn [spec] (swap! opened conj spec) "buf") :land! (constantly {:landed nil})
                     :retire! (constantly nil) :release! (constantly nil) :host-up? (constantly true) :wake-host! (constantly nil)}})
        owner (str/trim (slurp (str (fs/path (:dir c) "token"))))
        call! (fn [req]
                (let [r (super/handle-request! c (merge {:token owner} req))]
                  (if (contains? r :ok) (:ok r) (throw (ex-info "refused" r)))))
        pass-after! (fn [minutes] (swap! clock + (* 60000 minutes)) (super/step-pass! c))
        runs #(review/runs (:dir c))]
    (try
      (call! {:command :vent! :args {:text "the heavy slot held my screenshot"}})
      (pass-after! 1)
      (let [{:keys [worker thread last-vent]} (first (runs))
            {:keys [conversation]} (get-in @(:state c) [:workers worker])
            _ (when answer
                (let [ask (call! {:token (:token (last @opened)) :command :ask! :args proposal})]
                  (when (not= :none answer)
                    (call! {:command :reply! :args {:thread thread :picks {ask answer}
                                                    :asks-version (:asks-version (call! {:command :thread :args {:id thread}}))}}))))
            _ (spit (str (fs/path (fs/create-dirs (fs/path conversations conversation)) "runs.jsonl"))
                    (str (json/generate-string {:kind "tool" :ms (* 60000 tool-minutes)}) "\n"
                         (json/generate-string {:kind "llm" :ms (* 60000 llm-minutes) :usage {:input (if over-tokens? 60000 1000)}}) "\n"))
            _ (pass-after! 2)
            answered? (contains? #{"accept" "defer"} answer)
            cancel? (or over-tokens? (and (> llm-minutes 20) (not answered?)))
            cancelled? (boolean (:ended (first (runs))))]
        (props/reached! :over-time-after-an-answer (and answered? (> llm-minutes 20) (not over-tokens?)))
        (props/reached! :over-time-with-an-open-ask (and (= :none answer) (> llm-minutes 20) (not over-tokens?)))
        (props/reached! :over-tokens-after-an-answer (and answered? over-tokens?))
        (props/reached! :only-waited-too-long (and (> tool-minutes 20) (not cancel?)))
        (cond
          (not= "v1" last-vent) {:last-vent last-vent}
          (not= cancel? cancelled?) {:want-cancelled cancel? :run (first (runs))}
          :else
          (do (when-not cancelled?
                (call! {:command :cancel! :args {:thread thread :reason "over"}})
                (loop [n 0] (when (and (< n 20) (not (:ended (first (runs))))) (pass-after! 2) (recur (inc n)))))
              (dotimes [i 3] (call! {:command :vent! :args (cond-> {:text (str "new " i)} storm? (assoc :kind :infra :area "heavy-slot"))}))
              (let [ended (.toEpochMilli (java.time.Instant/parse (:ended (first (runs)))))
                    minutes-to #(quot (+ ended (* 60000 %) (- @clock)) 60000)
                    want (if storm? [1 1 2] [1 2 2])]
                (pass-after! (minutes-to 719))
                (let [early (count (runs))
                      _ (pass-after! 2)
                      rested (count (runs))
                      _ (when storm? (pass-after! (minutes-to 1441)))
                      got [early rested (count (runs))]]
                  (when (not= want got) {:want-runs want :got got :vents (count (vents/all (:dir c)))}))))))
      (finally (super/stop! c) (fs/delete-tree root)))))

(deftest property-the-controller-spares-a-run-the-person-answered-and-then-rests
  (props/check "review runs" 60
               (prop/for-all [input gen-review-case] (nil? (review-run-problem input)))
               :explain review-run-problem
               :fast 60
               :reach #{:over-time-after-an-answer :over-time-with-an-open-ask :over-tokens-after-an-answer :only-waited-too-long}))
