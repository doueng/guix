(ns utkik.core-test
  "utkik.core through the compiled Malm core: named transitions, then the
  safety invariants over every input of the small enum domains."
  (:require [babashka.process :as process]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.core :as c]
            [utkik.props :as props]))

(def flag-keys [:has-blocking-card :has-due-triage :has-trouble :has-pending-sent
                :unread :snoozed :snooze-due :archived])

(defn all-flags
  "Every ThreadFlags: each boolean both ways, each work state."
  []
  (for [bits (range (bit-shift-left 1 (count flag-keys)))
        ws c/work-states]
    (into {:work-state ws}
          (map-indexed (fn [i k] [k (bit-test bits i)]) flag-keys))))

;; ---------------------------------------------------------------- buckets

(deftest bucket-order
  (testing "each rule, from the first that applies"
    (is (= :needs-decision (c/classify-bucket {:has-blocking-card true})))
    (is (= :needs-decision (c/classify-bucket {:has-due-triage true})))
    (is (= :archived (c/classify-bucket {:archived true :has-trouble true :unread true})))
    (is (= :snoozed (c/classify-bucket {:snoozed true :has-trouble true})))
    (is (= :stuck (c/classify-bucket {:snoozed true :snooze-due true :has-trouble true})))
    (is (= :stuck (c/classify-bucket {:work-state :failed :has-pending-sent true})))
    (is (= :waiting-external (c/classify-bucket {:has-pending-sent true :unread true})))
    (is (= :unread (c/classify-bucket {:unread true :work-state :working})))
    (is (= :working (c/classify-bucket {:work-state :working})))
    (is (= :working (c/classify-bucket {:work-state :queued})))
    (is (= :quiet (c/classify-bucket {:work-state :waiting})))
    (is (= :quiet (c/classify-bucket {:work-state :done})))
    (is (= :quiet (c/classify-bucket {})))))

(deftest open-decision-never-hidden
  (testing "archive and snooze never hide a blocking card or due triage"
    (is (= :needs-decision (c/classify-bucket {:has-blocking-card true :archived true :snoozed true})))
    (is (= :needs-decision (c/classify-bucket {:has-due-triage true :archived true})))
    (doseq [f (all-flags)
            :let [b (c/classify-bucket f)
                  decision (or (:has-blocking-card f) (:has-due-triage f))]]
      (is (= decision (= :needs-decision b)) (pr-str f))
      (when (and (not decision) (:archived f))
        (is (= :archived b) (pr-str f)))
      (when (and (not decision) (not (:archived f)) (:snoozed f) (not (:snooze-due f)))
        (is (= :snoozed b) (pr-str f)))
      (when decision
        (is (= :on-you (c/classify-status b (:work-state f) (:has-trouble f))) (pr-str f))))))

;; ---------------------------------------------------------------- status

(deftest status-glyphs
  (is (= :on-you (c/classify-status :needs-decision :done false)))
  (is (= :stuck (c/classify-status :stuck :idle false)))
  (is (= :working (c/classify-status :working :working false)))
  (is (= :working (c/classify-status :waiting-external :waiting false)))
  (is (= :stuck (c/classify-status :waiting-external :waiting true)))
  (is (= :done (c/classify-status :quiet :done false)))
  (is (= :quiet (c/classify-status :quiet :idle false)))
  (is (= :quiet (c/classify-status :quiet :cancelled false)))
  (is (= :stuck (c/classify-status :unread :failed false)))
  (is (= :working (c/classify-status :unread :queued false)))
  (is (= :snoozed (c/classify-status :snoozed :working true)))
  (is (= :archived (c/classify-status :archived :failed true)))
  (testing "only :needs-decision is :on-you, over every input"
    (doseq [b c/buckets ws c/work-states t [false true]]
      (is (= (= b :needs-decision) (= :on-you (c/classify-status b ws t))) [b ws t]))))

;; ---------------------------------------------------------------- rank

(deftest attention-ranks
  (is (= 1002003 (c/attention-rank :needs-decision 2 3)))
  (is (= 1000000 (c/attention-rank :needs-decision 0 0)))
  (is (= 1999999 (c/attention-rank :needs-decision 5000 4294967295)) "counts cap at 999")
  (is (= [700 600 500 400 300 200 100]
         (map #(c/attention-rank % 9 9) [:stuck :unread :working :waiting-external :quiet :snoozed :archived]))
      "counts do not move other buckets")
  (testing ":needs-decision outranks every other bucket"
    (let [lowest (c/attention-rank :needs-decision 0 0)]
      (doseq [b (remove #{:needs-decision} c/buckets)
              n [0 1 999 1000 4294967295]]
        (is (< (c/attention-rank b n n) lowest) [b n])))))

;; ---------------------------------------------------------------- cards

(defn step
  "step-card with a confirmed owner and a current version unless overridden."
  [state kind action & {:as over}]
  (c/step-card (merge {:state state :kind kind :action action
                       :expected-ver 7 :current-ver 7 :owner-confirmed true}
                      over)))

(deftest choice-and-draft-cards
  (doseq [kind [:choice :draft]]
    (testing (name kind)
      (is (= {:ok :drafted} (step :open kind :pick)))
      (is (= {:ok :drafted} (step :open kind :edit-draft)))
      (is (= {:ok :drafted} (step :drafted kind :edit-draft)))
      (is (= {:ok :dispatched} (step :open kind :send)))
      (is (= {:ok :dispatched} (step :drafted kind :send)))
      (is (= {:ok :dismissed} (step :drafted kind :dismiss)))
      (is (= {:error :invalid-action} (step :open kind :approve)))
      (is (= {:error :invalid-action} (step :open kind :accept)))
      (is (= {:error :invalid-action} (step :open kind :defer)))
      (is (= {:error :not-open} (step :deferred kind :send))))))

(deftest approval-cards
  (is (= {:ok :dispatched} (step :open :approval :approve)))
  (is (= {:error :approval-required} (step :open :approval :send))
      "send never stands in for approve")
  (is (= {:error :approval-required} (step :open :approval :send :owner-confirmed false)))
  (is (= {:ok :dismissed} (step :open :approval :dismiss)))
  (is (= {:error :invalid-action} (step :open :approval :pick)))
  (is (= {:error :invalid-action} (step :open :approval :defer))))

(deftest triage-cards
  (is (= {:ok :dispatched} (step :open :triage :accept)))
  (is (= {:ok :deferred} (step :open :triage :defer)))
  (is (= {:ok :deferred} (step :deferred :triage :defer)))
  (is (= {:ok :dispatched} (step :deferred :triage :accept)))
  (is (= {:ok :dismissed} (step :deferred :triage :dismiss)))
  (is (= {:ok :deferred} (step :open :triage :defer :owner-confirmed false :expected-ver 1))
      "defer is not outbound: no owner or version gate")
  (is (= {:error :invalid-action} (step :open :triage :send)))
  (is (= {:error :not-open} (step :drafted :triage :accept))))

(deftest stale-and-approval-gates
  (doseq [[kind action] [[:choice :send] [:draft :send] [:approval :approve] [:triage :accept]]]
    (testing [kind action]
      (is (= {:error :approval-required} (step :open kind action :owner-confirmed false)))
      (is (= {:error :approval-required} (step :open kind action :owner-confirmed false :expected-ver 6))
          "the owner gate comes before the version gate")
      (is (= {:error :stale-version} (step :open kind action :expected-ver 6)))
      (is (= {:error :stale-version} (step :open kind action :expected-ver 8))))))

(deftest terminal-cards-refuse
  (doseq [kind c/card-kinds action c/actions]
    (is (= {:error :already-dispatched} (step :dispatched kind action)) [kind action])
    (is (= {:error :not-open} (step :resolved kind action)) [kind action])
    (is (= {:error :not-open} (step :dismissed kind action)) [kind action])))

(deftest card-invariants
  (testing "over every state, kind, action, owner and version agreement"
    (doseq [s c/card-states k c/card-kinds a c/actions
            confirmed [false true] [ev cv] [[3 3] [3 4] [4 3]]
            :let [r (step s k a :owner-confirmed confirmed :expected-ver ev :current-ver cv)
                  outbound (#{:send :approve :accept} a)
                  ctx [s k a confirmed ev cv r]]]
      (when (#{:dispatched :resolved :dismissed} s)
        (is (:error r) ctx))
      (when (= :dispatched (:ok r))
        (is (and confirmed (= ev cv) outbound) ctx)
        (when (= k :approval) (is (= a :approve) ctx)))
      (when (and outbound (or (not confirmed) (not= ev cv)))
        (is (:error r) ctx))
      (when (and (= k :approval) (= a :send))
        (is (:error r) ctx)))))

(deftest refuses-unknown-keywords
  (is (thrown? Exception (c/step-card {:state :open :kind :memo :action :send
                                       :expected-ver 1 :current-ver 1 :owner-confirmed true})))
  (is (thrown? Exception (c/classify-status :lost :idle false))))

;; ---------------------------------------------------------------- read, snooze

(deftest answers-survive-a-dead-core
  ;; kind 2: the pipe to a real child process that was killed between requests.
  (props/check "core restarts" 20 #{:killed}
               (prop/for-all [steps (gen/vector (gen/tuple gen/boolean (gen/choose 0 9) (gen/choose 0 9)) 1 8)]
                 (every? (fn [[kill milestone read]]
                           (when kill
                             (c/unread? 0 0)
                             @(process/destroy (:proc @@#'c/core))
                             (props/reached! :killed))
                           (= (> milestone read) (c/unread? milestone read)))
                         steps))))

(def ^:private g-thread
  "One thread's inputs, each number near a limit the core compares or caps at."
  (gen/let [read (gen/elements [0 1 7 4294967296])
            ahead (gen/elements [-1 0 1])
            until (gen/one-of [(gen/return nil) (gen/elements [-1 0 999 1000 1001 1766140000000])])
            ob (gen/frequency [[3 (gen/return 0)] [2 (gen/elements [1 2 998 999 1000 4294967295])]])
            dt (gen/frequency [[3 (gen/return 0)] [2 (gen/elements [1 2 998 999 1000 4294967295])]])
            ws (gen/elements (cons nil c/work-states))
            archived (gen/elements [nil 0 12])
            trouble (gen/elements [nil true false])
            sent (gen/elements [nil true])]
    {:milestone-seq (max 0 (+ read ahead)) :read-seq read :snoozed-until until :archived archived
     :open-blocking ob :due-triage dt :has-trouble trouble :work-state ws :has-pending-sent sent}))

(deftest classify-threads-is-the-single-questions-batched
  ;; kind 4: differential, one batch against the five questions it replaces.
  ;; The lengths straddle a batch, whose answers must not shift by a thread.
  (props/check "classify-threads" 60 #{:one-batch :batches :none}
               (prop/for-all [some-threads (gen/vector g-thread 1 12)
                              n (gen/frequency [[4 (gen/choose 1 40)] [1 (gen/return 0)] [2 (gen/elements [511 512 513 1024 1025])]])
                              now (gen/elements [0 1000 1766140000000])]
                 (let [threads (vec (take n (cycle some-threads)))
                       single (memoize
                               (fn [{:keys [open-blocking due-triage has-trouble work-state] :as t}]
                                 (let [ws (or work-state :idle)
                                       unread (c/unread? (:milestone-seq t) (:read-seq t))
                                       bucket (c/classify-bucket
                                               {:has-blocking-card (pos? open-blocking) :has-due-triage (pos? due-triage)
                                                :has-trouble (boolean has-trouble) :work-state ws
                                                :has-pending-sent (boolean (:has-pending-sent t)) :unread unread
                                                :snoozed (some? (:snoozed-until t))
                                                :snooze-due (c/snooze-due? (:snoozed-until t) now)
                                                :archived (some? (:archived t))})]
                                   {:bucket bucket :unread unread
                                    :status (c/classify-status bucket ws (boolean has-trouble))
                                    :rank (c/attention-rank bucket open-blocking due-triage)})))
                       before @c/round-trips
                       batched (c/classify-threads now threads)
                       trips (- @c/round-trips before)]
                   (props/reached! (cond (zero? n) :none (> n 512) :batches :else :one-batch))
                   (and (= (quot (+ n 511) 512) trips)
                        (= (mapv single threads) batched))))))

(deftest unread-and-snooze
  (is (true? (c/unread? 4 3)))
  (is (false? (c/unread? 3 3)))
  (is (false? (c/unread? 2 3)))
  (is (false? (c/snooze-due? nil 1000)) "no snooze is never due")
  (is (false? (c/snooze-due? 2000 1999)))
  (is (true? (c/snooze-due? 2000 2000)))
  (is (true? (c/snooze-due? -5 0)) "negative epochs compare as signed"))

;; ---------------------------------------------------------------- gate, tier, mandate, ticket

(deftest super-kernel-invariants
  (testing "admit-trigger over every combination"
    (doseq [listening [false true]
            actor [false true]
            explicit [false true]
            mode c/accept-modes
            rule [false true]
            :let [v (c/admit-trigger {:source-listening listening :actor-allowed actor
                                      :is-explicit explicit :accept-mode mode :has-matching-rule rule})]]
      (when-not listening (is (= :reject v)))
      (when (and listening explicit actor) (is (= :admit-explicit v)))
      (when (and explicit (not actor)) (is (= :reject v)))
      (when (and (not explicit) (= :off mode)) (is (= :reject v)))
      (when (and (not explicit) (= :observe mode)) (is (not= :admit-inferred v)))
      (when (= :admit-inferred v) (is (and listening (not explicit) rule (= :auto mode))))))

  (testing "classify-tier over every combination"
    (doseq [ed [false true] es [false true] rb [false true]
            ja [false true] js [false true] jc [false true]
            :let [t (c/classify-tier {:explicit-design ed :explicit-small es :repo-default-big rb
                                      :jev-available ja :jev-says-small js :jev-confident jc})]]
      (is (#{:big-design :small-project} t))
      (when ed (is (= :big-design t)))
      (when (and (not ed) es) (is (= :small-project t)))
      (when (and (not es) rb (not (and ja jc))) (is (= :big-design t)))))

  (testing "can-dispatch-assignment Neon Design Law over every combination"
    (doseq [ms c/mandate-statuses mt c/mandate-tiers da [false true]
            er c/executor-roles pv [false true] sm [false true]
            :let [r (c/can-dispatch-assignment {:mandate-status ms :mandate-tier mt :design-approved da
                                                :executor-role er :policy-valid pv :spec-match sm})]]
      (when (not= :active ms) (is (= {:error :mandate-inactive} r)))
      (when (and (= :active ms) (not pv)) (is (= {:error :policy-drift} r)))
      (when (and (= :opus-implementer er) (= :big-design mt) (:ok r))
        (is (and (= :active ms) pv da sm)))
      (when (and (= :opus-implementer er) (= :implementation mt) (:ok r))
        (is sm))))

  (testing "step-ticket invariants over every combination"
    (doseq [p c/ticket-phases ev c/ticket-events owner [false true]
            :let [r (c/step-ticket {:phase p :event ev :owner-confirmed owner})]]
      (when (= :stopped p) (is (:error r)))
      (when (and (= :owner-stop ev) (not owner)) (is (:error r)))
      (when (and (= :approve-design ev) (not owner)) (is (:error r)))
      (when (and (= :implementing p) (= :design-gap ev)) (is (= {:ok :designing} r)))
      (when (and (= :awaiting-design-approval p) (= :implementing (:ok r)))
        (is (and (= :approve-design ev) owner))))))
