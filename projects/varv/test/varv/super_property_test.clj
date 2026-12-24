(ns varv.super-property-test
  "Random command sequences on the controller's state machine, committed through
  the store as the controller does. After every step the rules of super.qnt and
  the per-command postconditions below must hold, and at the end the event log
  must replay to the stored state. It stands in for the socket tests that only
  checked these rules; super_test.clj keeps those that need files, processes,
  jj or Emacs."
  (:require [babashka.fs :as fs]
            [varv.super.model :as model]
            [varv.props :as props]
            [varv.super.store :as store]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private finished #{:done :failed :cancelled})

(defn- pick
  "An element of COLL chosen by the random number N, or nil when COLL is empty."
  [coll n]
  (when (seq coll) (nth (vec coll) (mod n (count coll)))))

(defn- ids [state kind] (sort-by model/id-order (keys (kind state))))

(defn- thread-of
  "The thread of Worker WORKER, or T9, a thread nothing has, for a Worker nothing has."
  [state worker]
  (or (get-in state [:workers worker :thread]) "T9"))

(defn- live-workers
  "Workers that still hold a token, so their session can call the controller."
  [state]
  (keep #(when-not (#{:done :failed :cancelled} (:state %)) (:id %)) (sort-by (comp model/id-order :id) (vals (:workers state)))))

(defn- open-asks [state thread]
  (filter #(and (= thread (:thread %)) (= :open (:state %))) (sort-by :seq (vals (:asks state)))))

(defn- router-rows [state]
  (keep #(when (:origin %) (:id %)) (vals (:outbox state))))

(def ^:private auto-cap
  "How often the controller may resume one Worker's ended session here, small
  so a case reaches the cap."
  1)

(def ^:private default-weights
  "Each command kind, as often as it should come up in a balanced session."
  {:thread! 3 :start-worker! 4 :router-start! 1 :promote-worker! 2 :worker-prepared! 2 :worker-running! 4
   :finish-worker! 3 :queue-landing! 2 :landing-ended! 2 :cancel! 1 :cancel-delivered! 1 :health! 6 :resume! 5 :steer! 1 :ask! 5 :foreign-ask! 1
   :reply! 5 :approve! 4 :draft! 2 :discard-draft! 1 :read! 1 :dismiss! 1 :archive! 1 :say! 4
   :register-router! 1 :note! 1 :answered! 2 :outbox! 3 :job-exited! 1 :effect! 3 :compact! 2 :repeat 2})

(def ^:private gen-weights
  "The command mix of one case. A third of the cases use the balanced
  default-weights; the rest keep a random subset of the kinds, each with its
  own weight, so some sessions only ask and never reply, or only start Workers
  and never finish them, and drift to states a balanced mix keeps away from."
  (gen/frequency
   [[1 (gen/return default-weights)]
    [2 (gen/let [active (gen/not-empty (gen/set (gen/elements (sort (keys default-weights)))))
                 weights (gen/vector (gen/choose 1 10) (count active))]
         (zipmap (sort active) weights))]]))

(defn- gen-kind
  "A command kind drawn with WEIGHTS."
  [weights]
  (gen/frequency (for [[k w] (sort weights)] [w (gen/return k)])))

(defn- prompted-at
  "When the person last typed to WORKER, chosen by N from a menu around one
  of its open asks: just before it, at it, just after, long before all asks and
  a day later. Drawn from STATE, not the clock, so a seed replays the same
  answer and the strict before/after boundary is hit on purpose."
  [state worker n]
  (let [opened (keep #(when (and (= worker (:worker %)) (= :open (:state %))) (:opened-at %)) (vals (:asks state)))
        t (if (seq opened) (pick (sort opened) (quot n 8)) 1000)]
    (pick [t (inc t) t (inc t) (dec t) (+ t 86400000) t (dec t)] n)))

(defn- pick-id
  "Mostly one of IDS, chosen by N; one time in ten, or when there are none,
  MISSING, an id nothing has."
  [ids n missing]
  (if (and (seq ids) (pos? (mod n 10))) (pick ids n) missing))

(defn- at-limit?
  "Whether N running Workers fill CAP, the policy's :workers, or nil for no limit."
  [cap n]
  (and (some? cap) (>= n cap)))

(defn- command
  "The [principal command] that random numbers [K A B C] make on STATE at step I.
  Ids come from what STATE holds, plus one that does not exist, so commands
  collide and some are refused."
  [state cap i [k a b c]]
  (let [id (str "c" i)
        thread (pick-id (ids state :threads) a "T9")
        live (pick (live-workers state) a)
        worker (pick-id (if (odd? (quot a 10)) (live-workers state) (ids state :workers)) a "W9")
        policy (cond-> {:worker-models ["claude/sonnet"] :auto-resumes auto-cap} cap (assoc :workers cap))
        start (fn [principal args]
                [principal {:id id :command :start-worker! :token-hash (str "h" i) :policy policy :requires (if (zero? (mod c 5)) [:check] [])
                            :args (merge {:thread thread :workflow :change :brief "b" :repo "/r"} args)}])]
    (case k
      :thread! [:owner {:id id :command :thread! :args {:title (if (zero? (mod b 10)) " " "a")}}]
      :start-worker! (let [cur-w (get-in state [:threads thread :worker])]
                       (start :owner (cond-> {}
                                       (odd? b) (assoc :check "make t")
                                       (zero? (mod c 7)) (assoc :model (if (even? b) "claude/sonnet" "unknown/model"))
                                       (and cur-w (zero? (mod c 11))) (assoc :replaces (if (even? a) cur-w "W99")))))
      :router-start! (start :router {:for (pick [nil "o99" (pick (router-rows state) b)] c) :check "make t"})
      :promote-worker! [:controller {:id id :command :promote-worker! :token-hash (str "h" i) :policy policy}]
      :worker-prepared! (let [starting (keep #(when (and (= :starting (:state %)) (nil? (:workspace %))) (:id %)) (vals (:workers state)))
                              unprep-done (keep #(when (and (finished (:state %)) (nil? (:workspace %)) (nil? (:wf-run %)) (nil? (:conversation %))) (:id %))
                                                (vals (:workers state)))
                              target (or (pick (concat starting unprep-done) b) worker)
                              w (get-in state [:workers target])]
                          [:controller {:id id :command :worker-prepared!
                                        :args (cond (nil? (:conversation w))
                                                    {:worker target :conversation (str "super-" target) :wf-run "run" :workspace "/w"}
                                                    (= :working (:state w))
                                                    {:worker target :buffer (str "b-" i)}
                                                    :else
                                                    {:worker target :started-at 0})}])
      :worker-running! (let [target (or (pick (keep #(when (= :starting (:state %)) (:id %)) (vals (:workers state))) b) worker)]
                         [:controller {:id id :command :worker-running!
                                       :args {:worker target
                                              :conversation (str "super-" target) :wf-run "run" :workspace "/w" :buffer "b" :started-at 0}}])
      :effect! (let [owing (keep #(when (seq (model/obligations state %)) (:id %)) (vals (:workers state)))
                     w (pick-id owing a worker)
                     kind (or (pick (if (odd? c) (model/obligations state (get-in state [:workers w])) (get-in state [:workers w :owes])) b)
                              (pick model/effect-order b))]
                 [:controller {:id id :command :effect-done! :args {:worker w :kind kind}}])
      :finish-worker! (let [args (cond-> {:state-after (pick [:done :failed :cancelled] b) :reason "r"} (zero? (mod a 3)) (assoc :landed "tip"))]
                        (if (and live (even? c))
                          ;; Most Worker self-finishes include :followups [] so Workers complete; some omit it to test refusal.
                          [[:worker live] {:id id :command :finish-worker!
                                           :args (cond-> args (pos? (mod b 5)) (assoc :followups []))}]
                          [:controller {:id id :command :finish-worker! :args (assoc args :worker worker)}]))
      :queue-landing! (when live
                        [[:worker live] {:id id :command :finish-worker!
                                         :args {:state-after :done :queue? true :followups (if (zero? (mod b 3)) [{:title (str "left " i) :why "w" :brief "b" :severity :high}] [])}}])
      :landing-ended! (let [w (get-in state [:workers (or (pick (keep #(when (:landing %) (:id %)) (vals (:workers state))) a) worker)])
                            queued (get-in w [:landing :seq] 0)]
                        [:controller {:id id :command :landing-ended!
                                      :args (merge {:worker (:id w worker) :seq (if (zero? (mod b 4)) (dec queued) queued)}
                                                   (pick [{:landed "tip"} {:failed "the check failed"} {:landed nil}] c))}])
      :cancel! (let [archived (keep #(when (and (get-in state [:threads (:thread %) :resolved-at]) (model/active-states (:state %))) (:id %)) (vals (:workers state)))]
                 [(pick [:owner :router] c) {:id id :command :cancel!
                                             :args {:thread (thread-of state (if (and (seq archived) (odd? b)) (pick archived a) worker)) :reason (pick ["stop" "" "stop"] b)}}])
      :cancel-delivered! [:controller {:id id :command :cancel-delivered!
                                       :args {:worker (pick-id (keep #(when (= :cancelling (:state %)) (:id %)) (vals (:workers state))) b worker)}}]
      :health! (let [dead? (zero? (mod b 3))
                     typed? (and (not dead?) (pos? (mod c 3)))
                     working (keep #(when (and (= :working (:state %)) (not (model/session-ended? %))) (:id %))
                                   (sort-by (comp model/id-order :id) (vals (:workers state))))
                     asking (keep #(when (and (= :working (:state %)) (some (fn [q] (and (= (:id %) (:worker q)) (= :open (:state q)))) (vals (:asks state))))
                                     (:id %))
                                  (sort-by (comp model/id-order :id) (vals (:workers state))))
                     aimed? (and typed? (seq asking) (pos? (mod b 4)))
                     worker (cond aimed? (pick asking a)
                                  (and dead? (seq working) (pos? (mod a 5))) (pick working a)
                                  :else worker)
                     w (get-in state [:workers worker])
                     alive? (and (not dead?) (not (and w (model/session-ended? w))))]
                 [:controller {:id id :command :health!
                               :args {:worker worker :at i
                                      :health {:classification (if alive? :running :session-ended)
                                               :process (if alive? {:pid 7 :start "s"} {})
                                               :busy (boolean (and alive? (zero? (mod b 4))))
                                               :prompted-at (when (and alive? typed?) (prompted-at state worker a))
                                               :jobs (if (zero? (mod c 3)) [{:id "j1" :state :rebooted}] [])}}}])
      :resume! (let [ended (keep #(when (model/session-ended? %) (:thread %)) (vals (:workers state)))]
                 [(pick [:owner :controller] a) {:id id :command :resume! :token-hash (str "h" i) :policy policy
                                                 :args {:thread (if (and (seq ended) (pos? (mod b 6))) (pick ended c) thread)}}])
      :steer! [(pick [:owner :router (when live [:worker live])] (if live c (mod c 2)))
               {:id id :command :steer! :token-hash (str "h" i) :policy policy :args {:thread (thread-of state worker) :text (pick ["go on" " "] b)}}]
      :ask! (when live
              (let [t (get-in state [:workers live :thread])
                    kind (pick [:question :action :review] b)]
                [[:worker live] {:id id :command :ask!
                                 :args (cond-> {:kind kind :text "q?" :stopped (odd? c)
                                                :options [{:id "y" :label "Yes"} {:id "n" :label "No"}]
                                                :supersedes (if (zero? (mod c 3)) (mapv :id (take 1 (open-asks state t))) [])}
                                         (= :review kind) (assoc :revision (pick ["r1" "r2" "r1" "r2" nil] c) :evidence-sha (pick ["e1" "e2"] b)))}]))
      :foreign-ask! (when live
                      [[:worker live] {:id id :command :ask! :args {:thread thread :kind :question :text "q?" :options []}}])
      :reply! (let [open (filter #(= :open (:state %)) (vals (:asks state)))
                    thread (if (and (seq open) (pos? (mod a 5))) (:thread (pick open a)) thread)
                    t (get-in state [:threads thread])
                    target (if (pos? (mod b 4)) (pick (open-asks state thread) b) (pick (vals (:asks state)) b))
                    mode (mod c 6)]
                [(if (and live (zero? (mod c 7))) [:worker live] :owner)
                 {:id id :command :reply! :token-hash (str "h" i) :policy policy
                  :args (cond-> {:thread thread :asks-version (if (zero? (mod c 4)) (dec (:asks-version t 0)) (:asks-version t 0))}
                          (and target (#{1 3} mode)) (assoc :picks {(:id target) (pick ["y" "n" "x"] a)})
                          (and target (= 2 mode)) (assoc :answers {(:id target) (if (zero? (mod a 7)) " " "free text")})
                          (and target (#{0 4} mode)) (assoc :dismiss [(:id target)])
                          ;; Intentionally overlap pick+dismiss to verify refusal.
                          (and target (= 5 mode)) (assoc :picks {(:id target) "y"} :dismiss [(:id target)])
                          (or (nil? target) (zero? (mod b 3))) (assoc :note "why"))}])
      :approve! (let [reviews (filter #(= :review (:kind %)) (vals (:asks state)))
                      a' (pick (if (pos? (mod a 5)) (filter #(= :open (:state %)) reviews) reviews) b)]
                  [:owner {:id id :command :approve! :token-hash (str "h" i) :policy policy
                           :args {:thread (or (:thread a') thread) :ask (:id a')
                                  :revision (if (zero? (mod c 8)) "r9" (:revision a'))
                                  :evidence-sha (if (= 1 (mod c 8)) "e9" (:evidence-sha a'))
                                  :current-sha (if (= 2 (mod c 8)) "e9" (:evidence-sha a'))}}])
      :draft! (let [a' (first (open-asks state thread))]
                [:owner {:id id :command :draft! :args (cond-> {:thread thread}
                                                         (and a' (= 1 (mod b 3))) (assoc :pick [(:id a') (pick ["y" "n"] c)])
                                                         (and a' (= 2 (mod b 3))) (assoc :answer [(:id a') (pick ["" "draft answer"] c)])
                                                         (zero? (mod b 3)) (assoc :note (pick ["" "later"] c)))}])
      :discard-draft! [:owner {:id id :command :discard-draft! :args {:thread thread}}]
      :read! [:owner {:id id :command :read! :args {:threads [thread] :read (odd? b)}}]
      :dismiss! [:owner {:id id :command :dismiss! :args {:thread thread}}]
      :archive! [:owner {:id id :command :archive! :args {:thread thread}}]
      :say! [:owner {:id id :command :say!
                     :args (cond-> {:origin (pick [:phone :emacs :tern :rex :voice :popup :obs :sim] c)
                                    :text (str (when (odd? b) (str thread " ")) (pick ["use plan B" "what runs"] c))}
                             (zero? (mod a 7)) (assoc :images (if (even? c) ["/tmp/a.png"] ["bad path.txt"])))}]
      :register-router! [:controller {:id id :command :register-router! :token-hash (str "h" i) :args {:conversation "router"}}]
      :note! (when live [[:worker live] {:id id :command (pick [:note! :milestone!] b)
                                         :args (cond-> {:text "looking"} (odd? c) (assoc :news true))}])
      :answered! (when live
                   [[:worker live] {:id id :command :answered!
                                    :args {:reply (pick-id (keep #(when (= live (:worker %)) (:id %)) (vals (:replies state))) b "r99")}}])
      :outbox! (let [done-for (set (keep #(when (finished (:state %)) (:conversation %)) (vals (:workers state))))
                     dead (filter #(and (done-for (:conversation %)) (not= :done (:state %))) (vals (:outbox state)))
                     row (when (and (seq dead) (odd? a)) (pick dead c))]
                 [:controller {:id id :command (cond (nil? row) (pick [:outbox-sent! :outbox-acked! :outbox-dropped!] b)
                                                     (= :dropped (:state row)) (pick [:outbox-sent! :outbox-acked!] b)
                                                     :else :outbox-dropped!)
                               :args {:outbox (or (:id row) (pick-id (ids state :outbox) c "o99")) :message "m"}}])
      :job-exited! [:controller {:id id :command :job-exited!
                                 :args {:worker worker :job (str "j" (mod b 2)) :exit (mod c 3) :log "l" :seen (odd? c)}}]
      :compact! [:controller {:id id :command :compact! :args {:newest (mod b 4)}}]
      :repeat nil)))

(defn- state-now
  "Deterministic clock derived from STATE (no wall-clock drift across reads)."
  [state]
  (+ (reduce max 1700000000000 (keep :state-at (vals (:workers state)))) 1000))

(defn- violations
  "What STATE breaks of super.qnt's invariants and the record rules. LAUNCHED
  holds the Workers that ever started; as in super.qnt, a queued Worker that is
  cancelled never launches, so it counts against no cap."
  [state cap launched]
  (let [workers (vals (:workers state))
        open (filter #(= :open (:state %)) (vals (:asks state)))
        now (state-now state)]
    (concat
     (when (and cap (> (count (filter #(and (launched (:id %)) (model/holds-slot? state %)) workers)) cap)) [[:cap-exceeded cap]])
     (when (and (nil? cap) (some #(= :queued (:state %)) workers)) [[:queued-without-a-limit]])
     (for [[t ws] (group-by :thread workers)
           :when (> (count (filter #(or (= :queued (:state %)) (model/active-states (:state %))) ws)) 1)]
       [:two-workers-on-a-thread t])
     (for [w workers :when (and (:landing w) (not (#{:queued :starting :working} (:state w))))]
       [:landing-outlived-its-worker (:id w) (:state w)])
     (for [a open :when (not (model/active-states (get-in state [:workers (:worker a) :state])))]
       [:open-ask-without-a-live-worker (:id a)])
     (for [t (vals (:threads state))
           :let [w (->> workers (filter #(= (:id t) (:thread %))) (sort-by (comp model/id-order :id)) last)]
           :when (and (get-in w [:health :busy]) (= :waiting (model/execution state (:id t))))]
       [:mid-turn-shown-waiting (:id t)])
     (for [w workers :when (= :waiting (:state w))] [:waiting-is-stored (:id w)])
     (for [w workers :when (and (:owes w) (not (finished (:state w))))] [:live-worker-owes (:id w)])
     (for [w workers :when (not= (:owes w) (seq (filter (set (:owes w)) model/effect-order)))] [:owes-out-of-order (:id w) (:owes w)])
     (for [w workers kind (model/obligations state w)
           :let [e (get-in w [:effects kind])]
           :when (or (not (some #{kind} (:owes w))) (:done e))]
       [:owes-what-it-should-not (:id w) kind])
     (for [w workers kind (keys (:effects w)) :when (not (some #{kind} (:owes w)))] [:effect-nobody-owed (:id w) kind])
     (for [w workers
           :let [stopped (boolean (some #(and (:stopped %) (= (:id w) (:worker %))) open))
                 shown (:state (model/linked state :workers (:id w)))]
           :when (not= (= :waiting shown) (and stopped (= :working (:state w)) (not (get-in w [:health :busy]))))]
       [:waiting-shown-disagrees-with-the-asks (:id w) shown])
     (for [w workers :when (not= (:state w) (:state (model/linked state :workers (:id w))))
           :when (not= :waiting (:state (model/linked state :workers (:id w))))]
       [:read-shows-another-state (:id w)])
     (for [w workers :when (and (= :queued (:state w)) (get-in state [:threads (:thread w) :resolved-at]))]
       [:queued-on-an-archived-thread (:id w)])
     (for [r (vals (:replies state)) :when (and (= :sent (:state r)) (finished (get-in state [:workers (:worker r) :state])))]
       [:reply-waits-on-a-finished-worker (:id r)])
     (let [cancels (frequencies (keep #(when (= :cancel (:delivery %)) (:conversation %)) (vals (:outbox state))))]
       (concat
        (for [w workers :when (and (= :cancelling (:state w)) (:buffer w) (:conversation w) (not= 1 (get cancels (:conversation w))))]
          [:cancelling-without-one-cancel-row (:id w)])
        (for [[conversation n] cancels
              :when (or (> n 1) (not-any? #(and (= conversation (:conversation %)) (:cancel-reason %)) workers))]
          [:cancel-row-nobody-asked-for conversation])))
     (for [t (vals (:threads state)) :when (:worker t) :when (not= (:id t) (get-in state [:workers (:worker t) :thread]))]
       [:thread-names-a-foreign-worker (:id t)])
     (for [kind [:threads :workers :asks :outbox] id (keys (kind state))
           :when (> (model/id-order id) (get-in state [:counters kind] 0))]
       [:id-past-its-counter id])
     (let [sections (model/sections state now)
           rows (for [{:keys [section threads]} sections t threads] [section t])]
       (concat
        (when (not= (sort (keys (:threads state))) (sort (map (comp :id second) rows))) [[:sections-lose-a-thread]])
        (for [{:keys [section threads]} sections
              :when (not= (map :id threads) (sort-by (comp - model/id-order) (map :id threads)))]
          [:section-out-of-order section])
        (for [[section t] rows
              :let [stopped? (some #(and (:stopped %) (= (:id t) (:thread %))) open)
                    any-open? (some #(= (:id t) (:thread %)) open)]
              :when (or (and stopped? (not= :stopped section))
                        (and (not any-open?) (:resolved-at t) (not= (if (seq (:followups t)) :followups :archived) section))
                        (not= (:came-back t) (boolean (and (:resolved-at t) (> (:milestone-seq t) (:resolved-at t))))))]
          [:wrong-section (:id t) section])))
     (for [r (vals (:replies state))
           a (concat (keys (:picks r)) (keys (:answers r)) (keys (:approved r)) (:dismiss r))
           :when (or (not= (:id r) (:reply (model/linked state :asks a)))
                     (not (some #{a} (:asks (model/linked state :replies (:id r))))))]
       [:unlinked-reply (:id r) a])
     (for [a (vals (:asks state))
           :when (not (some #{(:id a)} (:asks (model/linked state :workers (:worker a)))))]
       [:worker-does-not-list-its-ask (:id a)]))))

(def ^:private ask-rank {:open 0 :sent 1 :dismissed 1 :superseded 1 :answered 2})
(def ^:private outbox-rank {:pending 0 :sent 1 :done 2 :dropped 2})

(defn- regressions
  "Records that moved backwards from BEFORE to AFTER: a finished Worker that
  changed, an ask or outbox row that went back, or a Worker that started on an
  archived thread."
  [before after]
  (concat
   (for [[id w] (:workers before) :when (finished (:state w))
         :when (not= (:state w) (get-in after [:workers id :state]))]
     [:finished-worker-moved id])
   (for [[id w] (:workers after)
         :when (and (= :starting (:state w)) (not= :starting (get-in before [:workers id :state]))
                    (get-in after [:threads (:thread w) :resolved-at]))]
     [:started-on-an-archived-thread id])
   (for [[id w] (:workers before) [kind e] (:effects w) :when (and (:done e) (not (:done (get-in after [:workers id :effects kind]))))]
     [:effect-undone id kind])
   (for [[id a] (:asks before) :let [s (get-in after [:asks id :state])]
         :when (or (< (ask-rank s) (ask-rank (:state a))) (and (not= :open (:state a)) (not= s (:state a)) (not= [:sent :answered] [(:state a) s])))]
     [:ask-moved-back id (:state a) s])
   (for [[id r] (:replies before) :when (and (= :answered (:state r)) (not= :answered (get-in after [:replies id :state])))]
     [:reply-moved-back id])
   (for [[id o] (:outbox before) :when (not (contains? (:outbox after) id)) :when (not (#{:done :dropped} (:state o)))]
     [:open-outbox-row-lost id (:state o)])
   (for [[id o] (:outbox before) :let [s (get-in after [:outbox id :state])] :when s
         :when (or (< (outbox-rank s) (outbox-rank (:state o))) (and (= :dropped (:state o)) (not= :dropped s)))]
     [:outbox-moved-back id (:state o) s])))

(defn- auto-resumable?
  "The oracle for the controller's resume: W's session ended, two passes saw
  it (health not :tentative) as nothing worse, and W has tries left."
  [w]
  (and w (= :working (:state w)) (model/session-ended? w)
       (= :session-ended (get-in w [:health :classification])) (not (get-in w [:health :tentative]))
       (< (:auto-resumes w 0) auto-cap)))

(defn- refusal [e] (assoc (ex-data e) :message (ex-message e)))

(defn- new-rows [before after] (map #(get-in after [:outbox %]) (remove (set (keys (:outbox before))) (keys (:outbox after)))))

(defn- postconditions
  "What one step broke of the command's own rules. OUT is {:result} or
  {:refused ex-data}; BEFORE and AFTER are the states around it."
  [[principal {:keys [command args]}] before after {:keys [result refused]} cap]
  (let [t (get-in before [:threads (:thread args)])
        open (open-asks before (:thread args))
        bad (fn [why & more] [(into [why command] more)])]
    (concat
     (when (and refused (not= before after)) (bad :refusal-changed-state))
     ;; A refusal is shown to the person as its message, so it names the
     ;; thread it could not find (T265: say! said only "no-such-thread").
     (when (and (= :no-such-thread (:error refused)) (:thread refused)
                (not (str/includes? (str (:message refused)) (str (:thread refused)))))
       (bad :refusal-names-no-thread (:message refused)))
     (when (and (not refused) (#{:reply! :approve! :ask!} command)
                (let [t' (get-in after [:threads (:thread (or (get-in after [:replies result]) (get-in after [:asks result])))])]
                  (not (> (:asks-version t' 0) (get-in before [:threads (:id t') :asks-version] 0)))))
       (bad :asks-version-not-moved))
     (when (and (vector? principal) (= :worker (first principal)))
       (let [own (get-in before [:workers (second principal) :thread])]
         (cond (not (#{:ask! :note! :milestone! :answered! :finish-worker!} command))
               (when (not= :forbidden (:error refused)) (bad :worker-not-forbidden))
               (and (:thread args) (not= own (:thread args)))
               (when (not= :forbidden (:error refused)) (bad :foreign-thread-not-forbidden))
               :else (when (= :forbidden (:error refused)) (bad :own-command-forbidden)))))
     (case (when-not (and (vector? principal) (= :forbidden (:error refused))) command)
       :compact!
       (let [now (state-now before)
             view (fn [st] [(model/sections st now)
                            (model/outbox-plan st (set (keep #(when (= :sent (:state %)) (:id %)) (vals (:outbox st)))))
                            (for [w (vals (:workers st))] (dissoc (model/linked st :workers (:id w)) :health :jobs))])]
         (when (not= (view before) (view after)) (bad :compaction-changed-a-view)))

       :health!
       (when-let [p (and (not refused) (get-in args [:health :prompted-at]))]
         (let [w (get-in after [:workers (:worker args)])
               mine-open (fn [st] (filter #(and (= (:id w) (:worker %)) (= :open (:state %))) (vals (:asks st))))
               closed-any? (< (count (mine-open after)) (count (mine-open before)))]
           (when (= :working (get-in before [:workers (:worker args) :state]))
             (concat (when (some #(< (:opened-at %) p) (mine-open after)) (bad :typed-answer-left-asks-open))
                     (when (some #(and (not (< (:opened-at %) p)) (not= :open (get-in after [:asks (:id %) :state]))) (mine-open before))
                       (bad :typed-answer-closed-a-later-ask))
                     (when (and closed-any?
                                (not (> (get-in after [:threads (:thread w) :asks-version] 0)
                                        (get-in before [:threads (:thread w) :asks-version] 0))))
                       (bad :answered-in-chat-did-not-bump-asks-version))))))

       :start-worker!
       (cond (and t (= :router principal) (not (get-in before [:outbox (:for args) :origin])))
             (when (not= :invalid (:error refused)) (bad :router-start-without-a-message refused))
             (and (:resolved-at t) (not refused) (get-in after [:threads (:thread args) :resolved-at])) (bad :archived-not-reopened)
             refused nil
             :else (let [w (get-in after [:workers (:id result)])
                         full? (at-limit? cap (count (filter #(model/holds-slot? before %) (vals (:workers before)))))]
                     (concat
                      (when (not= (:state w) (if full? :queued :starting)) (bad :cap-decision (:state w)))
                      (when (and full? (not= (str cap " Workers already running") (:reason result))) (bad :queued-reason (:reason result)))
                      (when (not= (:generation w) (inc (count (get-in after [:threads (:thread args) :history])))) (bad :generation))
                      (when (not= (:origin w) (if (= :owner principal) :owner (get-in before [:outbox (:for args) :origin])))
                        (bad :origin (:origin w))))))
       :resume!
       (let [others (filter #(model/holds-slot? before %) (vals (:workers before)))
             w0 (get-in before [:workers (get-in before [:threads (:thread args) :worker])])]
         (if refused
           (when (and (= :not-auto (:error refused)) (auto-resumable? w0))
             (bad :auto-resume-refused (:id w0)))
           (let [w (get-in after [:workers result])]
             (concat (when (at-limit? cap (count others)) (bad :resumed-past-the-cap))
                     (when (nil? w) (bad :resumed-missing-worker result))
                     (when (empty? (new-rows before after)) (bad :resume-sent-no-mail result))
                     (when (model/session-ended? w) (bad :resume-left-session-ended result))
                     (when (and (= :controller principal) (not (auto-resumable? w0)))
                       (bad :auto-resumed-past-its-rule result))
                     (when (and (model/session-ended? w0) (not= (:auto-resumes w) (when (= :controller principal) (inc (:auto-resumes w0 0)))))
                       (bad :auto-resumes-miscounted (:auto-resumes w)))))))
       :finish-worker!
       (when (and (:queue? args) (not refused))
         (let [id (second principal)
               [w w'] (map #(get-in % [:workers id]) [before after])]
           (concat (when-not (and (= :queued (:landing result)) (:landing w')) (bad :landing-not-queued result))
                   (when (and (:landing w) (not= before after)) (bad :repeated-finish-queued-again))
                   (when (not= (:state w) (:state w')) (bad :queued-landing-moved-the-worker))
                   (when (not= (:followups before) (:followups after)) (bad :followups-filed-before-landing)))))
       :landing-ended!
       (let [[w w'] (map #(get-in % [:workers (:worker args)]) [before after])
             new-followups (- (count (:followups after)) (count (:followups before)))]
         (cond (or (nil? (:landing w)) (not= (:seq args) (get-in w [:landing :seq])))
               (when (not= before after) (bad :stale-landing-changed-state))
               (:failed args)
               (concat (when (or (:landing w') (not= (:state w) (:state w'))) (bad :failed-landing-ended-the-worker (:state w')))
                       (when (pos? new-followups) (bad :failed-landing-filed-followups))
                       (when (and (:conversation w) (not-any? #(str/includes? (:text %) (:failed args)) (new-rows before after))) (bad :failed-landing-sent-no-mail)))
               :else
               (concat (when (not= [:done (:landed args)] [(:state w') (:landed w')]) (bad :landed-worker-not-done (:state w')))
                       (when (not= new-followups (count (get-in w [:landing :followups]))) (bad :landing-lost-followups new-followups)))))
       :promote-worker!
       (let [queued (filter #(= :queued (:state %)) (vals (:workers before)))
             room? (not (at-limit? cap (count (filter #(model/holds-slot? before %) (vals (:workers before))))))]
         (when (and (seq queued) room? (nil? result)) (bad :queued-left-with-a-free-slot)))
       :reply!
       (cond (and t (not= (:asks-version args) (:asks-version t)))
             (when-not (and (= :stale (:error refused)) (= (:asks-version t) (:current refused)) (= (map :id open) (map :id (:asks refused))))
               (bad :stale-not-refused refused))
             (and t (some #(not (some #{%} (map :id open))) (concat (keys (:picks args)) (keys (:answers args)) (:dismiss args))))
             (when (not= :no-such-ask (:error refused)) (bad :closed-ask-answered refused))
             (and t (seq (filter (set (:dismiss args)) (concat (keys (:picks args)) (keys (:answers args))))))
             (when-not (#{:invalid :no-such-option} (:error refused)) (bad :overlap-dismiss-not-refused refused))
             (not refused)
             (let [r (get-in after [:replies result])]
               (concat (when-not (= :sent (:state r)) (bad :reply-not-sent r))
                       (when (empty? (new-rows before after)) (bad :reply-no-outbox r))
                       (when (get-in after [:threads (:thread args) :draft]) (bad :reply-left-draft))
                       (when-not (every? #(= :sent (get-in after [:asks % :state])) (concat (keys (:picks args)) (keys (:answers args))))
                         (bad :reply-asks-not-sent))
                       (when-not (every? #(= :dismissed (get-in after [:asks % :state])) (:dismiss args))
                         (bad :reply-asks-not-dismissed)))))
       :approve!
       (let [a (some #(when (= (:ask args) (:id %)) %) open)]
         (if (and t (not (and a (= :review (:kind a)) (= (:revision args) (:revision a))
                              (= (:evidence-sha args) (:evidence-sha a) (:current-sha args)))))
           (when (not= :stale (:error refused)) (bad :approval-not-bound refused))
           (when-not refused
             (let [r (get-in after [:replies result])]
               (concat (when-not (= {(:ask args) (:revision args)} (:approved r)) (bad :approval-not-recorded r))
                       (when-not (= :sent (get-in after [:asks (:ask args) :state])) (bad :approved-ask-not-sent))
                       (when (empty? (new-rows before after)) (bad :approve-no-outbox r)))))))
       :discard-draft!
       (when (and (not refused) (get-in after [:threads (:thread args) :draft]))
         (bad :draft-not-discarded))
       :ask!
       (if refused
         (when (and (= :review (:kind args)) (str/blank? (:revision args)) (not= :invalid (:error refused)))
           (bad :review-without-revision refused))
         (let [a (get-in after [:asks result])
               w (get-in after [:workers (:worker a)])]
           (concat (when (not= [(boolean (:stopped args)) :open] [(:stopped a) (:state a)]) (bad :ask-not-recorded a))
                   (when (and (:stopped args) (not (model/waiting? after w))) (bad :stopped-ask-does-not-wait (:state w)))
                   (when-not (every? #(= :superseded (get-in after [:asks % :state])) (:supersedes args)) (bad :not-superseded)))))
       :dismiss!
       (when-not refused
         (concat (when (seq (open-asks after (:thread args))) (bad :dismiss-left-open))
                 (when (and (empty? open) (seq (new-rows before after))) (bad :dismiss-of-nothing-sent))
                 (when (and (seq open) (:worker t)
                            (not-any? #(str/includes? (:text %) (str "Not answered, do not wait: ")) (new-rows before after)))
                   (bad :dismiss-not-told))))
       :archive!
       (when-not refused
         (when-not (get-in after [:threads (:thread args) :resolved-at]) (bad :not-archived)))
       :read!
       (when-not refused
         (let [[id] (:threads args)
               t (get-in before [:threads id])
               t' (get-in after [:threads id])]
           (concat (when (= (:read args) (model/unread? t')) (bad :read-not-recorded t'))
                   (when (not= (dissoc t :read-seq) (dissoc t' :read-seq)) (bad :read-moved-the-thread)))))
       :draft!
       (when (not= (get-in before [:threads (:thread args) :updated-at]) (get-in after [:threads (:thread args) :updated-at]))
         (bad :draft-moved-the-thread))
       :steer!
       (let [w (get-in before [:workers (get-in before [:threads (:thread args) :worker])])
             deliverable? (and (= :working (:state w)) (:conversation w) (not (model/session-ended? w)))]
         (cond refused (when (and deliverable? (not (vector? principal)))
                         (when (not= (if (str/blank? (:text args)) :invalid ::accepted) (:error refused))
                           (bad :steer-refused refused)))
               (not (some #(str/starts-with? (:text %) (str "[Steering] " (:text args))) (new-rows before after)))
               (bad :steer-not-delivered)))
       :cancel!
       (let [w (get-in before [:workers (get-in before [:threads (:thread args) :worker])])]
         (when (and refused (#{:queued :starting :working} (:state w)) (not (str/blank? (:reason args))))
           (bad :cancel-refused refused)))
       :say!
       (let [auto? (model/automatic-origins (:origin args))
             [handle message] (if auto? [nil (:text args)] (model/parse-handle (:text args)))
             w (get-in before [:workers (get-in before [:threads handle :worker])])
             router (get-in before [:router :router :conversation])
             bad-images? (and (seq (:images args)) (not (every? #(re-matches #"/[^\s\]]+\.(?i:png|jpe?g)" %) (:images args))))]
         (cond bad-images? (when (not= :invalid (:error refused)) (bad :bad-images-not-refused refused))
               (and handle (not (get-in before [:threads handle]))) (when (not= :no-such-thread (:error refused)) (bad :unknown-handle))
               (and w (= :working (:state w)) (:conversation w))
               (when-not (and (= {:thread handle :to (:id w)} result)
                              (some #(and (= (:conversation w) (:conversation %))
                                          (str/starts-with? (:text %) (format "[%s from %s%s] %s" handle (name (:origin args)) (if (= :voice (:origin args)) ", dictated" "") message)))
                                    (new-rows before after)))
                 (bad :handle-not-routed result))
               refused (when-not (contains? (cond-> #{} (nil? router) (conj :no-router) (get-in before [:threads handle :worker]) (conj :not-running))
                                            (:error refused))
                         (bad :say-refused refused))
               :else (when-not (and (= :router (:to result)) (some #(= router (:conversation %)) (new-rows before after)))
                       (bad :not-for-the-router result))))
       nil))))

(def ^:private preamble
  "Random numbers that open with three threads, a Router and two running
  Workers, one with an open question ask and one with an open review ask, so
  short sequences reach replies, approvals and answers typed into a chat. Each is [kind a b c]."
  [[:thread! 0 1 0] [:thread! 0 1 0] [:thread! 0 1 0] [:register-router! 0 0 0]
   [:start-worker! 1 1 1] [:worker-running! 1 0 0] [:start-worker! 2 1 1] [:worker-running! 1 0 0]
   [:ask! 0 0 0] [:ask! 1 2 0]])

(defn- history-problems
  "What breaks 'the state is a function of the event log' for the store at
  PATH, whose controller held STATE: the log folded from its newest snapshot,
  folded twice from its first event, and folded by a store opened anew, as
  after a restart, must each give STATE."
  [db path state]
  (let [whole #(reduce model/fold model/empty-state (store/events db))
        reopened (let [db2 (store/open path)] (try (store/replay db2) (finally (store/close! db2))))]
    (seq (concat (when (not= state (store/replay db)) [[:replay-differs]])
                 (when (not= state (whole)) [[:whole-log-differs-from-snapshot-and-tail]])
                 (when (not= (whole) (whole)) [[:fold-is-not-deterministic]])
                 (when (not= state reopened) [[:restart-differs]])))))

(defn- fire-timers
  "Commit every timer due long after the last event. Returns [problems state]:
  each fires once, a second pass finds none due, firing moves no Worker to
  another state, and a Worker is overdue at FAR exactly when it has a deadline."
  [db state]
  (let [far (+ (state-now state) (* 24 3600000))
        due (model/due state far)
        after (reduce (fn [s cmd] (:state (store/commit! db s :controller cmd))) state due)
        again (reduce (fn [s cmd] (:state (store/commit! db s :controller cmd))) after due)]
    [(concat (when (seq (model/due after far)) [[:timer-due-after-firing]])
             (when (not= after again) [[:timer-fired-twice]])
             (when (not= (update-vals (:workers state) :state) (update-vals (:workers after) :state)) [[:timer-moved-a-worker]])
             (for [w (vals (:workers after))
                   :when (not= (boolean (model/overdue w far)) (boolean (model/deadlines (:state w))))]
               [:overdue-disagrees-with-its-deadline (:id w) (:state w)]))
     after]))

(defn- call-shape-problems
  "What breaks T120's rule for the Router's steer! and cancel! on STATE: a
  thread's id, its Worker's id and the pre-T104 {:worker} shape name the same
  thread, so each decides the same; a Worker that is no longer its thread's
  Worker names nothing and is refused as :not-running."
  [state]
  (let [decide (fn [command args]
                 (try (model/decide state :router {:id "shape" :command command :token-hash "h" :policy {:workers 2} :args args})
                      (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))]
    (concat
     (for [t (vals (:threads state)) :let [w (:worker t)] :when w
           [command extra] [[:steer! {:text "go on"}] [:cancel! {:reason "stop"}]]
           :let [by-thread (decide command (assoc extra :thread (:id t)))
                 shapes [(decide command (assoc extra :thread w)) (decide command (assoc extra :worker w))]]
           :when (not-every? #(= by-thread %) shapes)]
       [:call-shapes-disagree command (:id t) w by-thread shapes])
     (for [w (vals (:workers state))
           :when (not= (:id w) (get-in state [:threads (:thread w) :worker]))
           [command extra] [[:steer! {:text "go on"}] [:cancel! {:reason "stop"}]]
           :let [r (decide command (assoc extra :thread (:id w)))]
           :when (not= :not-running r)]
       [:stale-worker-id-not-refused command (:id w) r]))))

(defn- reach!
  "Record the risky states this STEP reached, from the state BEFORE to AFTER
  and the commit's OUT, for the property's reach claims."
  [[principal cmd] before after out]
  (let [open (fn [st w] (count (filter #(and (= w (:worker %)) (= :open (:state %))) (vals (:asks st)))))
        w (get-in cmd [:args :worker])
        p (get-in cmd [:args :health :prompted-at])
        working? (= :working (get-in before [:workers w :state]))
        ok? (and (not (:refused out)) (not (:repeat? out)))]
    (props/reached! :repeat-replayed (:repeat? out))
    (props/reached! :refused (:refused out))
    (props/reached! :worker-queued (some #(= :queued (:state %)) (vals (:workers after))))
    (props/reached! :worker-finished-by-worker (and ok? (= :finish-worker! (:command cmd)) (vector? principal) (= :worker (first principal))))
    (when (and ok? (= :landing-ended! (:command cmd)))
      (let [landing (get-in before [:workers w :landing])
            current? (and landing (= (:seq landing) (get-in cmd [:args :seq])))]
        (props/reached! :landing-landed (and current? (not (get-in cmd [:args :failed]))))
        (props/reached! :landing-filed-followups (and current? (seq (:followups landing)) (not (get-in cmd [:args :failed]))))
        (props/reached! :landing-failed (and current? (get-in cmd [:args :failed])))
        (props/reached! :stale-landing-ended (and landing (not current?)))))
    (props/reached! :reply-succeeded (and ok? (= :reply! (:command cmd))))
    (props/reached! :approve-succeeded (and ok? (= :approve! (:command cmd))))
    (props/reached! :resumed (and ok? (= :resume! (:command cmd))))
    (props/reached! :auto-resumed (and ok? (= :resume! (:command cmd)) (= :controller principal)))
    (props/reached! :auto-resume-capped (let [w (get-in before [:workers (get-in before [:threads (get-in cmd [:args :thread]) :worker])])]
                                          (and (= :not-auto (get-in out [:refused :error])) w (model/session-ended? w)
                                               (>= (:auto-resumes w 0) auto-cap))))
    (props/reached! :worker-prepared (and ok? (= :worker-prepared! (:command cmd))))
    (props/reached! :draft-discarded (and ok? (= :discard-draft! (:command cmd))))
    (props/reached! :say-to-worker (and ok? (= :say! (:command cmd)) (not= :router (:to (:result out)))))
    (props/reached! :say-to-router (and ok? (= :say! (:command cmd)) (= :router (:to (:result out)))))
    (props/reached! :no-router-refused (and (= :say! (:command cmd)) (= :no-router (get-in out [:refused :error]))))
    (when (and (= :health! (:command cmd)) p working? (not (:refused out)))
      (props/reached! :typed-answer-closed-an-ask (< (open after w) (open before w)))
      (props/reached! :typed-at-an-asks-own-ms (some #(and (= w (:worker %)) (= :open (:state %)) (= p (:opened-at %))) (vals (:asks before)))))))

(defn- run-steps
  "Commit the commands random CHOICES make, one at a time, on a store with a
  Worker cap of CAP (nil: none), taking a snapshot before step SNAP-AT. When PREAMBLE? is
  false, starts from empty-state so cold-start and :no-router paths run. A
  choice can repeat an earlier accepted command with its id, which must return
  the first result and change nothing. Returns the first problem found, or nil."
  [cap snap-at preamble? choices]
  (let [dir (fs/create-temp-dir {:prefix "varv-super-property"})
        path (str (fs/path dir "super.db"))
        db (store/open path)]
    (try
      (loop [state (store/replay db) [ch & more] (if preamble? (concat preamble choices) choices) i 0 accepted [] launched #{}]
        (when (= i snap-at) (store/snapshot! db state))
        (if (nil? ch)
          (let [[late state] (fire-timers db state)]
            (when-let [problems (seq (concat late (history-problems db path state) (call-shape-problems state)))] {:problems (vec problems)}))
          (let [[step first-result] (if (= :repeat (first ch))
                                      (pick accepted (second ch))
                                      [(command state cap i ch)])]
            (if (nil? step)
              (recur state more (inc i) accepted launched)
              (let [[principal cmd] step
                    events (count (store/events db))
                    out (try (store/commit! db state principal cmd)
                             (catch clojure.lang.ExceptionInfo e {:refused (refusal e) :state state}))
                    after (:state out)
                    launched (into launched (keep #(when (#{:starting :working} (:state %)) (:id %))) (vals (:workers after)))
                    _ (reach! step state after out)
                    problems (concat (if (:repeat? out)
                                       (concat (when (not= first-result (:result out)) [[:repeat-gave-another-result]])
                                               (when (not= state after) [[:repeat-changed-state]])
                                               (when (not= events (count (store/events db))) [[:repeat-added-events]]))
                                       (postconditions step state after out cap))
                                     (violations after cap launched)
                                     (when (= i snap-at) (call-shape-problems after))
                                     (regressions state after))]
                (if (seq problems)
                  {:step i :command step :out (dissoc out :state) :problems (vec problems)}
                  (recur after more (inc i)
                         (cond-> accepted (not (or (:refused out) (:repeat? out))) (conj [step (:result out)]))
                         launched)))))))
      (finally (store/close! db) (fs/delete-tree dir)))))

(def ^:private gen-choices
  "One case's commands: its own command mix (gen-weights), and a length that
  is short in some cases and long in others, occasionally inserting a
  session-ended -> resume pair at a random position so resume paths are
  exercised from arbitrary states, by the person or by the controller, whose
  second try in a crash loop meets its cap. Half the cases queue a landing
  the same way and then end it, or a repeat or a cancel comes first."
  (gen/let [weights gen-weights
            n (gen/frequency [[2 (gen/choose 1 12)] [3 (gen/choose 13 60)]])
            xs (gen/vector (gen/tuple (gen-kind weights) (gen/choose 0 1000) (gen/choose 0 1000) (gen/choose 0 1000)) 1 n)
            insert-resume? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
            by (gen/elements [0 1])
            loop? gen/boolean
            at (gen/choose 0 60)
            landing (gen/frequency [[1 (gen/return [])]
                                    [1 (gen/let [a (gen/choose 0 1000)
                                                 between (gen/elements [[] [[:queue-landing! a 1 0]] [[:cancel! a 0 0]]])
                                                 ended (gen/vector (gen/tuple (gen/return :landing-ended!) (gen/choose 0 1000) (gen/choose 0 1000) (gen/choose 0 1000)) 1 3)]
                                         (vec (concat [[:queue-landing! a (* 3 (mod a 2)) 0]] between ended)))]])
            landing-at (gen/choose 0 60)
            ;; States a random mix reaches too seldom for the gate's trials.
            n (gen/choose 0 1000)
            rare (gen/frequency [[1 (gen/return [])]
                                 [4 (gen/elements [[[:ask! n 0 0] [:health! n 1 1]]
                                                   [[:say! (inc (* 10 n)) 1 0]]
                                                   [[:health! 1 0 0] [:resume! 1 1 0] [:health! 1 0 0] [:resume! 1 1 0]]])]])
            rare-at (gen/choose 0 12)
            say-first? gen/boolean]
    (let [insert (fn [xs at more] (let [[pre post] (split-at (min at (count xs)) xs)] (vec (concat pre more post))))]
      (cond-> (insert (insert xs landing-at landing) rare-at rare)
        say-first? (insert 0 [[:thread! 0 1 0] [:say! 1 0 0]])
        insert-resume? (insert at (concat [[:health! 1 0 0] [:resume! by 1 0]]
                                          (when loop? [[:health! 1 0 0] [:resume! 1 1 0]])))))))

(deftest random-command-regressions-the-property-found
  ;; Seed 1797683302369 (f68): a reply! to a thread whose session ended resumes
  ;; its Worker, which must honour the cap that :policy names, as super.clj's
  ;; commands carry it; the generator's reply! once sent none.
  (is (= nil (run-steps 1 0 true [[:health! 1 0 0] [:promote-worker! 0 0 0] [:reply! 1 0 15]]))))

(deftest property-random-command-sequences-keep-the-controllers-rules
  (props/check "random command sequences" 200
               (prop/for-all [cap (gen/frequency [[1 (gen/return 0)] [4 (gen/choose 1 3)] [2 (gen/return nil)]])
                              snap-at (gen/choose 0 70)
                              preamble? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                              choices gen-choices]
                 (nil? (run-steps cap snap-at preamble? choices)))
               :explain run-steps
               :fast 100
               :reach #{:repeat-replayed :refused :worker-queued :typed-answer-closed-an-ask :typed-at-an-asks-own-ms
                        :worker-finished-by-worker :reply-succeeded :approve-succeeded :resumed
                        :landing-landed :landing-filed-followups :landing-failed :stale-landing-ended
                        :worker-prepared :draft-discarded :say-to-worker :say-to-router :no-router-refused :auto-resumed :auto-resume-capped}))

(defn- commit
  "[state result] once CMD's :principal, or else the owner, runs CMD on STATE."
  [state cmd]
  (let [{:keys [events result]} (model/decide state (:principal cmd :owner) (assoc cmd :token-hash (:id cmd)))]
    [(reduce (fn [s e] (model/fold s (assoc e :seq 1 :at "2026-12-23T12:00:00Z"))) state events) result]))

(defn- start-many
  "What broke when N Workers started on N threads under policy :workers LIMIT
  (nil: left out), and then the limit was lifted: the oldest LIMIT run at once
  and the rest queue, and without a limit nothing queues or stays queued."
  [limit n]
  (let [policy (if limit {:workers limit} {})
        started (reduce (fn [state i]
                          (let [[state thread] (commit state {:id (str "t" i) :command :thread! :args {:title "a"}})]
                            (first (commit state {:id (str "s" i) :command :start-worker! :policy policy
                                                  :args {:thread thread :workflow :change :brief "b" :repo "/r"}}))))
                        model/empty-state (range n))
        lifted (reduce (fn [state i] (first (commit state {:id (str "p" i) :command :promote-worker! :policy {}})))
                       started (range n))
        states (fn [state] (map :state (sort-by (comp model/id-order :id) (vals (:workers state)))))
        now (if limit (min n limit) n)
        want (concat (repeat now :starting) (repeat (- n now) :queued))]
    (props/reached! :more-than-ten-at-once (and (nil? limit) (> n 10)))
    (props/reached! :queued-then-lifted (< now n))
    (concat (when (not= want (states started)) [[:started (frequencies (states started)) :want (frequencies want)]])
            (when (not= (repeat n :starting) (states lifted)) [[:left-after-lifting (frequencies (states lifted))]]))))

(deftest property-every-started-worker-runs-unless-policy-limits-them
  ;; Both menus sit around 10 because a limit of 10 was once the default, so
  ;; its return shows only past the tenth Worker.
  (props/check "start many Workers" 100
               (prop/for-all [limit (gen/frequency [[3 (gen/return nil)] [1 (gen/elements [0 1 9 10 11])] [1 (gen/choose 0 40)]])
                              n (gen/frequency [[3 (gen/elements [0 1 9 10 11 12])] [1 (gen/choose 0 40)]])]
                 (empty? (start-many limit n)))
               :explain start-many
               :reach #{:more-than-ten-at-once :queued-then-lifted}))

(def ^:private option-menu
  "Labels a Worker may offer, each with whether picking it lets the Worker land
  past its wf gate: the wording the refusal names, and near misses."
  [["Land with override" true] ["land with override: the check is flaky" true]
   ["Do not land with override" false] ["Landing with overrides is fine later" false] ["Keep working" false] ["Land" false]])

(defn- override-run
  "What broke when two Workers with an unfinished wf run asked and the person
  answered as OPS say. An op is [:ask worker labels], labels indexing
  option-menu, or [:reply worker choices], a choice per open ask of that
  Worker: an option's index to pick it, or :skip, :answer or :dismiss. The
  oracle: a Worker may land exactly when the newest reply that touched an ask
  of its offering an override picked the override on each such ask."
  [ops]
  (let [prepared (reduce (fn [state cmd] (first (commit state cmd))) model/empty-state
                         (mapcat (fn [[t w]] [{:id (str "t" t) :command :thread! :args {:title "a"}}
                                              {:id (str "s" t) :command :start-worker! :policy {}
                                               :args {:thread t :workflow :change :brief "b" :repo "/r"}}
                                              {:principal :controller :id (str "r" t) :command :worker-running!
                                               :args {:worker w :conversation w :wf-run "run" :workspace "/w" :buffer "b" :started-at 0}}])
                                 {"T1" "W1" "T2" "W2"}))
        decide (fn [state principal cmd]
                 (try (model/decide state principal cmd)
                      (catch clojure.lang.ExceptionInfo e {:refused (:error (ex-data e))})))
        finish (fn [state w more]
                 (:refused (decide state [:worker w] {:id "f" :command :finish-worker!
                                                      :args (merge {:state-after :done :followups [] :wf-status :active} more)})))
        step (fn [{:keys [state allowed] :as world} [i [kind w x]]]
               (let [open (open-asks state (thread-of state w))
                     labels (mapv option-menu (when (= :ask kind) x))
                     touched (when (= :reply kind) (remove (comp #{:skip} second) (map vector open x)))
                     chosen (fn [[a c]] (if (int? c) (nth (:options a) (mod c (count (:options a)))) c))
                     by (group-by (fn [t] (let [c (chosen t)] (if (map? c) :pick c))) touched)
                     [principal cmd] (if (= :ask kind)
                                       [[:worker w] {:id (str "c" i) :command :ask!
                                                     :args {:kind :question :text "q?" :options (vec (map-indexed (fn [n [l _]] {:id (str n) :label l}) labels))}}]
                                       [:owner {:id (str "c" i) :command :reply! :policy {} :token-hash (str i)
                                                :args {:thread (thread-of state w) :asks-version (get-in state [:threads (thread-of state w) :asks-version])
                                                       :picks (into {} (map (fn [[a :as t]] [(:id a) (:id (chosen t))])) (:pick by))
                                                       :answers (into {} (map (fn [[a]] [(:id a) "yes, land with override"])) (:answer by))
                                                       :dismiss (mapv (comp :id first) (:dismiss by))
                                                       :note "n"}}])
                     yes (into {} option-menu)
                     about (filter (fn [[a]] (some (comp yes :label) (:options a))) touched)
                     allowed' (if (seq about)
                                (assoc allowed w (every? (fn [t] (let [c (chosen t)] (and (map? c) (yes (:label c))))) about))
                                allowed)
                     {:keys [events refused]} (decide state principal cmd)
                     seqs (:seqs world)
                     state (reduce (fn [s [n e]] (model/fold s (assoc e :seq (+ seqs n) :at "2026-12-23T12:00:00Z"))) state (map-indexed vector events))
                     problems (concat
                               (when refused [[:step-refused refused cmd]])
                               (for [w ["W1" "W2"] :let [r (finish state w {})] :when (not= r (if (allowed' w) nil :wf-unfinished))]
                                 [:gate w r :allowed (allowed' w)])
                               (for [w ["W1" "W2"] :let [r (finish state w {:override "mine"})] :when (not= :forbidden r)]
                                 [:worker-overrode-its-own-gate w r]))]
                 (props/reached! :override-approved (and (allowed' w) (not (allowed w))))
                 (props/reached! :override-taken-back (and (allowed w) (not (allowed' w))))
                 (props/reached! :one-approved-other-not (not= (boolean (allowed' "W1")) (boolean (allowed' "W2"))))
                 (cond-> (assoc world :state state :allowed allowed' :seqs (+ seqs (count events)))
                   (seq problems) (-> (assoc :problems (vec problems)) reduced))))]
    (:problems (reduce step {:state prepared :allowed {} :seqs 100} (map-indexed vector ops)))))

(deftest property-only-the-persons-newest-pick-lands-a-worker-past-its-wf-gate
  (props/check "override approval" 200
               (prop/for-all [ops (gen/let [asks (gen/choose 1 5) replies (gen/choose 1 5)
                                            n (gen/frequency [[3 (gen/choose 1 8)] [1 (gen/choose 9 40)]])]
                                    (gen/vector
                                     (gen/frequency
                                      [[asks (gen/tuple (gen/return :ask) (gen/elements ["W1" "W2"])
                                                        (gen/vector (gen/choose 0 (dec (count option-menu))) 1 4))]
                                       [replies (gen/tuple (gen/return :reply) (gen/elements ["W1" "W2"])
                                                           (gen/vector (gen/frequency [[4 (gen/choose 0 3)] [1 (gen/elements [:skip :answer :dismiss])]]) 1 4))]])
                                     n))]
                 (nil? (override-run ops)))
               :explain override-run
               :fast 100
               :reach #{:override-approved :override-taken-back :one-approved-other-not}))
