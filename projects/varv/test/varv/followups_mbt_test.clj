(ns varv.followups-mbt-test
  "The follow-up lifecycle of varv.super.model (T495) against
  verify/quint/followups.qnt's lifecycle module. A driver commits each Quint
  action as the commands the Router, the person, a Worker or the controller
  would send, and ABSTRACT reads the real state back as Quint's variables.
  Two uses: replay-trace follows `quint run --mbt` traces of the module and
  compares the states after every step (the test below runs 40 when quint is
  on PATH; bb test:props runs more), and a generated property drives random
  action sequences, checking after every step that the real code takes the
  action exactly when the spec's guard allows it, agrees with a twin of the
  spec's transitions, and keeps the spec's rules: nothing filed is lost, what
  waits on the person shows in Needs you, a deferral has a way back and only
  the person moves a follow-up out of proposed."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [quint.core :as quint]
            [varv.props :as props]
            [varv.super.model :as model]))

(def module "followups.qnt's lifecycle instance." {:items [1 2] :threads [1 2] :max-day 1})

(def spec (str (fs/path (fs/parent (fs/parent (fs/parent *file*))) "verify" "quint" "followups.qnt")))

;; Time: day K is noon of D0 + K, in the zone model/followup-due? reads.

(def d0 (java.time.LocalDate/of 2026 12 1))
(defn- day-ms [k] (.toEpochMilli (.toInstant (.atStartOfDay (.plusDays d0 k) (java.time.ZoneId/systemDefault)))))
(defn- noon [k] (+ (day-ms k) (* 12 3600 1000)))
(defn- date-of [k] (str (.plusDays d0 k)))
(defn- day-of [date] (.between java.time.temporal.ChronoUnit/DAYS d0 (java.time.LocalDate/parse date)))

(defn- commit
  "STATE after PRINCIPAL's command CMD, its events numbered as varv.super.store
  does, or [:refused error field]."
  [state principal cmd]
  (try (let [seq0 (:pbt/seq state 0)
             {:keys [events result]} (model/decide state principal cmd)
             events (map-indexed (fn [i e] (assoc e :seq (+ seq0 i 1) :at (str (java.time.Instant/ofEpochMilli (+ (day-ms 0) seq0 i))) :v (model/version-of (:kind e)))) events)]
         [(assoc (reduce model/fold state events) :pbt/seq (+ seq0 (count events))) result])
       (catch clojure.lang.ExceptionInfo e [:refused (:error (ex-data e)) (:field (ex-data e))])))

(defn- tid [t] (str "T" t))
(defn- tnum [id] (if id (parse-long (subs id 1)) 0))

(defn world
  "The controller with the module's threads, no Worker and nothing filed."
  [{:keys [threads] :as m}]
  {:state (reduce (fn [s _] (first (commit s :owner {:id "t" :command :thread! :args {:title "t"}}))) model/empty-state threads)
   :ids {} :today 0 :i 0 :actor :Nobody :max-day (:max-day m)})

(defn- fu [i] {:title (str "follow-up " i) :why "why" :brief "do it" :severity ([:low :medium :high] (mod i 3))})

(defn- worker-of [w t] (get-in w [:state :threads (tid t) :worker]))

(defn- latest-worker [st t]
  (->> (vals (:workers st)) (filter #(= (tid t) (:thread %))) (sort-by (comp model/id-order :id)) last))

(defn abstract
  "The real state of world W as the spec's variables."
  [{:keys [items threads]} w]
  (let [st (:state w)
        f (fn [i] (get-in st [:followups (get-in w [:ids i])]))
        ws (fn [t] (let [lw (latest-worker st t)]
                     (cond (nil? lw) :Idle
                           (#{:queued :starting :working :cancelling} (:state lw)) :Running
                           :else :Finished)))]
    {:fs (into {} (for [i items] [i (if-let [x (f i)] ({:proposed :Proposed :deferred :Deferred :accepted :Accepted :dismissed :Dismissed} (:state x)) :Unfiled)]))
     :fthread (into {} (for [i items] [i (tnum (:thread (f i)))]))
     :after (into {} (for [i items] [i (tnum (:after (f i)))]))
     :untilDay (into {} (for [i items] [i (if-let [u (:until (f i))] (day-of u) 0)]))
     :due (into {} (for [i items] [i (boolean (:due (f i)))]))
     :into (into {} (for [i items] [i (tnum (get-in (f i) [:into :thread]))]))
     :wst (into {} (for [t threads] [t (ws t)]))
     :archived (into {} (for [t threads] [t (some? (get-in st [:threads (tid t) :resolved-at]))]))
     :today (:today w)
     :actor (:actor w)}))

;; The spec's definitions, read off its variables.

(defn- untriaged? [s i]
  (or (= :Proposed (get-in s [:fs i]))
      (and (= :Deferred (get-in s [:fs i]))
           (or (get-in s [:due i]) (< 0 (get-in s [:untilDay i]) (inc (:today s)))))))

(defn- spec-section [s t items]
  (cond (some #(and (= t (get-in s [:fthread %])) (untriaged? s %)) items) :NeedsYou
        (get-in s [:archived t]) :Archived
        :else :Other))

(defn- real-section [{:keys [threads]} w]
  (let [by (into {} (for [{:keys [section threads]} (model/sections (:state w) (noon (:today w))) t threads] [(:id t) section]))]
    (into {} (for [t threads] [t (let [s (by (tid t))] (cond (model/needs-you-sections s) :NeedsYou (= :archived s) :Archived :else :Other))]))))

(def ^:private open-states #{:Proposed :Deferred})

(defn enabled?
  "Whether the spec's guard allows action A in spec state S."
  [{:keys [max-day]} s [name x y]]
  (let [fs (:fs s) running? #(= :Running (get-in s [:wst %]))]
    (case name
      :startWorker (not (running? x))
      :fileItem (and (running? x) (= :Unfiled (fs y)))
      :finish (and (running? x) (every? #(= :Unfiled (fs %)) y))
      (:finishUnlisted :cancel) (running? x)
      :archive (not (get-in s [:archived x]))
      :compact true
      :dismiss (and (seq x) (every? #(open-states (fs %)) x))
      :deferAfter (open-states (fs x))
      :deferDate (and (open-states (fs x)) (< (:today s) max-day))
      :accept (and (seq x) (every? #(open-states (fs %)) x) (not (running? y)))
      :dayPasses (< (:today s) max-day))))

(defn twin
  "Spec state S after action A, as followups.qnt's transitions say."
  [s [name x y]]
  (let [set-items (fn [s k ids v] (reduce #(assoc-in %1 [k %2] v) s ids))
        due-after (fn [s t] (reduce (fn [s i] (cond-> s (and (= :Deferred (get-in s [:fs i])) (= t (get-in s [:after i]))) (assoc-in [:due i] true))) s (keys (:fs s))))
        clear (fn [s ids] (-> s (set-items :after ids 0) (set-items :untilDay ids 0) (set-items :due ids false)))]
    (case name
      :startWorker (-> s (assoc-in [:wst x] :Running) (assoc-in [:archived x] false) (assoc :actor :Person))
      :fileItem (-> s (assoc-in [:fs y] :Proposed) (assoc-in [:fthread y] x) (assoc :actor :Worker))
      :finish (-> s (set-items :fs y :Proposed) (set-items :fthread y x) (due-after x) (assoc-in [:wst x] :Finished) (assoc :actor :Worker))
      :finishUnlisted (assoc s :actor :Refused)
      :cancel (-> s (due-after x) (assoc-in [:wst x] :Finished) (assoc :actor :Controller))
      :archive (-> s (assoc-in [:archived x] true) (assoc :actor :Person))
      :compact (assoc s :actor :Controller)
      :dismiss (-> s (set-items :fs x :Dismissed) (clear x) (assoc :actor :Person))
      :deferAfter (-> s (assoc-in [:fs x] :Deferred) (clear [x]) (assoc-in [:after x] y) (assoc :actor :Person))
      :deferDate (-> s (assoc-in [:fs x] :Deferred) (clear [x]) (assoc-in [:untilDay x] (inc (:today s))) (assoc :actor :Person))
      :accept (-> s (set-items :fs x :Accepted) (clear x) (set-items :into x y) (assoc-in [:wst y] :Running) (assoc-in [:archived y] false) (assoc :actor :Person))
      :dayPasses (-> s (update :today inc) (assoc :actor :Clock)))))

(defn- run-cmd
  "W after PRINCIPAL commits CMD, with RESULT kept, or [:refused ...]."
  [w principal cmd]
  (let [r (commit (:state w) principal (assoc cmd :id (str "c" (:i w))))]
    (if (= :refused (first r)) r (assoc w :state (first r) :result (second r) :i (inc (:i w))))))

(defn- run-all
  "W after each of STEPS, [principal cmd] or a function of W returning one, or the first refusal."
  [w steps]
  (reduce (fn [w step]
            (let [[principal cmd] (if (fn? step) (step w) step)
                  w2 (run-cmd w principal cmd)]
              (if (vector? w2) (reduced w2) w2)))
          w steps))

(defn- running! [_t]
  (fn [w] [:controller {:command :worker-running! :args {:worker (:id (:result w)) :conversation (str "conv-" (:i w)) :wf-run "run"
                                                         :workspace "/w" :buffer "b" :started-at (noon (:today w))}}]))

(defn- start [t & [accepts]]
  [(fn [w] [:owner {:command :start-worker! :token-hash (str "h" (:i w)) :policy {:workers 10} :requires []
                    :args (cond-> {:thread (tid t) :workflow :change :brief "b" :repo "/r"}
                            accepts (assoc :accepts (mapv (:ids w) accepts)))}])
   (running! t)])

(defn step
  "World W after the spec's action A, or [:refused ...] when the real code
  refuses it. A finish's new follow-ups take the next ids in order, as
  model/filings numbers them."
  [w [name x y :as a]]
  (let [n (get-in w [:state :counters :followups] 0)
        ids-of (fn [is] (mapv (:ids w) is))
        w2 (case name
             :startWorker (run-all w (start x))
             ;; A spec item stands for one real follow-up, so one already
             ;; filed is not filed again.
             :fileItem (cond ((:ids w) y) [:refused :already-filed]
                             (worker-of w x)
                             (let [w2 (run-cmd w [:worker (worker-of w x)] {:command :file-followup! :args (assoc (fu y) :thread (tid x))})]
                               (if (vector? w2) w2 (assoc-in w2 [:ids y] (:result w2)))))
             :finish (if (some (:ids w) y)
                       [:refused :already-filed]
                       (when-let [wk (worker-of w x)]
                        (let [is (sort y)
                              w2 (run-cmd w [:worker wk] {:command :finish-worker! :args {:worker wk :state-after :done :followups (mapv fu is)}})]
                          (if (vector? w2) w2 (update w2 :ids merge (zipmap is (map #(str "f" (+ n % 1)) (range))))))))
             :finishUnlisted (when-let [wk (worker-of w x)]
                               (let [r (run-cmd w [:worker wk] {:command :finish-worker! :args {:worker wk :state-after :done}})]
                                 ;; Refused for the missing list, so nothing changed.
                                 (if (and (vector? r) (= :followups (nth r 2))) w (or (when (vector? r) r) [:accepted-unlisted]))))
             :cancel (run-all w [[:owner {:command :cancel! :args {:thread (tid x) :reason "stop"}}]
                                 (fn [w] [:controller {:command :cancel-delivered! :args {:worker (worker-of w x)}}])])
             ;; The spec does not archive twice; archive! again changes nothing it reads.
             :archive (if (get-in w [:state :threads (tid x) :resolved-at])
                        [:refused :already-archived]
                        (run-cmd w :owner {:command :archive! :args {:thread (tid x)}}))
             :compact (run-cmd w :controller {:command :compact! :args {:newest 0}})
             :dismiss (if (every? (:ids w) x)
                        (run-cmd w :owner {:command :triage-followups! :args {:ids (ids-of x) :to :dismissed :reason "no"}})
                        [:refused :not-filed])
             :deferAfter (if ((:ids w) x)
                           (run-cmd w :owner {:command :triage-followups! :args {:ids (ids-of [x]) :to :deferred :after (tid y)}})
                           [:refused :not-filed])
             ;; The spec's clock stops at MaxDay, so no date past it.
             :deferDate (if (and ((:ids w) x) (< (:today w) (:max-day w)))
                          (run-cmd w :owner {:command :triage-followups! :args {:ids (ids-of [x]) :to :deferred :until (date-of (inc (:today w)))}})
                          [:refused :not-filed])
             :accept (if (every? (:ids w) x) (run-all w (start y x)) [:refused :not-filed])
             :dayPasses (update w :today inc))]
    (cond (nil? w2) [:refused :no-worker]
          (vector? w2) w2
          :else (assoc w2 :actor ({:startWorker :Person :fileItem :Worker :finish :Worker :finishUnlisted :Refused :cancel :Controller
                                   :archive :Person :compact :Controller :dismiss :Person :deferAfter :Person :deferDate :Person
                                   :accept :Person :dayPasses :Clock} name)))))

;; The spec's rules on the real state.

(defn rules
  "What the abstract state S of world W breaks of the spec's invariants, and
  the real sections against the spec's."
  [m w s]
  (let [{:keys [items threads]} m]
    (cond-> []
      (some #(and (not= :Unfiled (get-in s [:fs %])) (zero? (get-in s [:fthread %]))) items) (conj [:lost s])
      (some #(and (untriaged? s %) (not= :NeedsYou (spec-section s (get-in s [:fthread %]) items))) items) (conj [:not-shown s])
      (some #(and (= :Deferred (get-in s [:fs %])) (zero? (get-in s [:after %])) (zero? (get-in s [:untilDay %]))) items) (conj [:no-way-back s])
      (some #(and (= :Accepted (get-in s [:fs %])) (or (zero? (get-in s [:into %])) (= :Idle (get-in s [:wst (get-in s [:into %])])))) items) (conj [:accept-untraced s])
      (not= (real-section m w) (into {} (for [t threads] [t (spec-section s t items)]))) (conj [:sections-differ (real-section m w) s])
      (not= (set (keep (fn [i] (when (untriaged? s i) (get-in w [:ids i]))) items))
            (set (map :id (filter #(= :followup (:kind %)) (model/needs-you (model/sections (:state w) (noon (:today w))))))))
      (conj [:needs-you-differs]))))

(defn step-rules
  "What one step from S0 to S1 breaks: only the person moves a follow-up out
  of proposed; nothing un-files one or moves its thread; accepted and
  dismissed stay."
  [{:keys [items]} s0 s1]
  (cond-> []
    (some #(and (= :Proposed (get-in s0 [:fs %])) (not= :Proposed (get-in s1 [:fs %])) (not= :Person (:actor s1))) items) (conj [:triaged-not-by-person])
    (some #(and (not= :Unfiled (get-in s0 [:fs %])) (or (= :Unfiled (get-in s1 [:fs %])) (not= (get-in s0 [:fthread %]) (get-in s1 [:fthread %])))) items) (conj [:unfiled])
    (some #(and (#{:Accepted :Dismissed} (get-in s0 [:fs %])) (not= (get-in s0 [:fs %]) (get-in s1 [:fs %]))) items) (conj [:settled-moved])))

;; Replaying Quint traces

(defn- itf-states
  "The states of ITF trace TEXT written with --mbt: {:action :picks <var> value}."
  [text]
  (vec (for [st (get (json/parse-string text) "states")]
         (into {:action (get st "mbt::actionTaken")
                :picks (into {} (for [[k v] (get st "mbt::nondetPicks") :when (= "Some" (get v "tag"))] [(keyword k) (quint/itf-value (get v "value"))]))}
               (for [[k v] (dissoc st "#meta" "mbt::actionTaken" "mbt::nondetPicks")]
                 [(keyword (last (str/split k #"::"))) (quint/itf-value v)])))))

(defn quint-traces
  "N random --mbt traces of the lifecycle module, MAX-STEPS long, from SEED."
  [n seed max-steps]
  (let [dir (fs/create-temp-dir {:prefix "followups-mbt"})]
    (try (let [{:keys [exit out err]} (p/sh {:dir (str dir)} "quint" "run" "--main" "lifecycle" "--mbt" "--max-samples" (str n)
                                           "--n-traces" (str n) "--max-steps" (str max-steps) "--seed" (str seed)
                                           "--out-itf" "t{seq}.itf.json" spec)]
           (when-not (zero? exit) (throw (ex-info (str "quint run failed: " out err) {})))
           (vec (for [f (sort-by #(parse-long (re-find #"\d+" (fs/file-name %))) (fs/glob dir "t*.itf.json"))]
                  (itf-states (slurp (str f))))))
         (finally (fs/delete-tree dir)))))

(defn- action-of [st]
  (let [{:keys [t i S]} (:picks st)
        name (keyword (:action st))]
    (case name
      (:startWorker :finishUnlisted :cancel :archive) [name t]
      :fileItem [name t i]
      :finish [name t (set S)]
      :dismiss [name (set S)]
      :deferAfter [name i t]
      :deferDate [name i]
      :accept [name (set S) t]
      [name])))

(defn replay-trace
  "Follow STATES, a quint run --mbt trace, on the real model. Nil when every
  state agrees, else where they first differ."
  [states]
  (let [m module
        want #(select-keys % [:fs :fthread :after :untilDay :due :into :wst :archived :today :actor])]
    (loop [w (world m) [st & more] (rest states) i 1]
      (if-not st
        nil
        (let [a (action-of st)
              w2 (step w a)]
          (cond (vector? w2) {:step i :action a :problem :refused :why w2 :quint (want st) :real (abstract m w)}
                (not= (want st) (abstract m w2)) {:step i :action a :problem :states-differ :quint (want st) :real (abstract m w2)}
                (seq (rules m w2 (abstract m w2))) {:step i :action a :problem :rules :broken (rules m w2 (abstract m w2))}
                :else (recur w2 more (inc i))))))))

(deftest quint-traces-agree-with-the-model
  ;; 40 traces of up to 25 steps from a fixed seed; VARV_PROPS=full runs 400.
  (if-not (fs/which "quint")
    (println "followups-mbt: quint is not on PATH; trace replay skipped")
    (let [n (if (= "full" (System/getenv "VARV_PROPS")) 400 40)
          traces (quint-traces n 7 25)
          divergences (keep replay-trace traces)]
      (is (= n (count traces)))
      (is (< 100 (reduce + (map count traces))) "the traces take steps")
      (is (empty? divergences) (pr-str (first divergences))))))

;; The named cases, as followups.qnt's run tests say them.

(deftest the-specs-runs-hold-on-the-real-model
  (let [m module
        run (fn [actions] (reduce (fn [w a] (let [w2 (step w a)] (is (map? w2) (pr-str a w2)) (if (map? w2) w2 (reduced w)))) (world m) actions))
        s #(abstract m %)]
    (testing "a follow-up named at the finish still shows once its thread is archived"
      (let [w (run [[:startWorker 1] [:finish 1 #{1}] [:archive 1]])]
        (is (untriaged? (s w) 1))
        (is (= :NeedsYou (get (real-section m w) 1)))
        (is (= :followups (:section (first (model/sections (:state w) (noon 0))))))))
    (testing "deferred until T2's Worker finishes, it comes back then"
      (let [w (run [[:startWorker 1] [:fileItem 1 1] [:deferAfter 1 2]])]
        (is (not (untriaged? (s w) 1)))
        (is (untriaged? (s (run [[:startWorker 1] [:fileItem 1 1] [:deferAfter 1 2] [:startWorker 2] [:cancel 2]])) 1))))
    (testing "deferred until tomorrow, it comes back when the day passes"
      (let [w (run [[:startWorker 1] [:finish 1 #{1}] [:deferDate 1]])]
        (is (not (untriaged? (s w) 1)))
        (is (untriaged? (s (step w [:dayPasses])) 1))))
    (testing "accepting two starts one Worker on T2 that names them"
      (let [w (run [[:startWorker 1] [:finish 1 #{1 2}] [:accept #{1 2} 2]])
            wk (worker-of w 2)]
        (is (= {1 :Accepted 2 :Accepted} (:fs (s w))))
        (is (= {:thread "T2" :worker wk} (get-in w [:state :followups "f1" :into])))
        (is (empty? (model/needs-you (model/sections (:state w) (noon 0)))))))
    (testing "a Worker's finish without its list is refused and lands nothing"
      (let [w (run [[:startWorker 1]])
            r (commit (:state w) [:worker "W1"] {:id "x" :command :finish-worker! :args {:worker "W1" :state-after :done}})]
        (is (= [:refused :invalid :followups] r))
        (is (= :Running (get-in (s (step w [:finishUnlisted 1])) [:wst 1])))))
    (testing "the controller's finish (a launch that failed) needs no list"
      (is (map? (run-cmd (run [[:startWorker 1]]) :controller {:command :finish-worker! :args {:worker "W1" :state-after :failed :reason "launch"}}))))
    (testing "the Router triages only for a message of the person's"
      (let [w (run [[:startWorker 1] [:finish 1 #{1}]])]
        (is (= [:refused :invalid :for] (commit (:state w) :router {:id "x" :command :triage-followups! :args {:ids ["f1"] :to :dismissed :reason "no"}})))
        (is (= [:refused :forbidden nil] (commit (:state w) [:worker "W1"] {:id "x" :command :triage-followups! :args {:ids ["f1"] :to :dismissed :reason "no"}}))
            "a Worker never triages")))))

;; Generated action sequences

(def ^:private action-names
  [:startWorker :fileItem :finish :finishUnlisted :cancel :archive :compact :dismiss :deferAfter :deferDate :accept :dayPasses])

(defn- gen-action [{:keys [items threads]} name]
  (let [t (gen/elements threads) i (gen/elements items)
        ;; Sets of items, the empty one included: a triage of nothing is refused.
        ;; All the items is a boundary: one Worker accepts several.
        s (gen/frequency [[2 (gen/return (set items))] [3 (gen/fmap set (gen/vector i 0 (count items)))]])]
    (case name
      (:startWorker :finishUnlisted :cancel :archive) (gen/fmap #(vector name %) t)
      :fileItem (gen/fmap #(into [name] %) (gen/tuple t i))
      :finish (gen/fmap #(into [name] %) (gen/tuple t s))
      :dismiss (gen/fmap #(vector name %) s)
      :deferAfter (gen/fmap #(into [name] %) (gen/tuple i t))
      :deferDate (gen/fmap #(vector name %) i)
      :accept (gen/fmap #(into [name] %) (gen/tuple s t))
      (gen/return [name]))))

(def prop-module
  "The property's instance: the spec's, with the clock running three days,
  so a date deferral can come due after another day passes."
  (assoc module :max-day 3))

(def gen-actions
  "Swarm testing: each case draws which actions are active, their weights and
  a length from 0 to 120, so some cases only file, some only triage."
  (gen/let [active (gen/not-empty (gen/set (gen/elements action-names)))
            weights (gen/vector (gen/choose 1 10) (count active))
            n (gen/frequency [[3 (gen/choose 0 8)] [3 (gen/choose 9 40)] [1 (gen/choose 41 120)]])]
    (gen/vector (gen/frequency (mapv (fn [wt a] [wt (gen-action prop-module a)]) weights (vec active))) n)))

(defn check-actions
  "What ACTIONS break, run from the start: the real code takes an action the
  spec forbids or refuses one it allows, disagrees with the twin, or breaks a
  rule. Nil when nothing does. Marks the reach claims."
  [actions]
  (let [m prop-module]
    (loop [w (world m) s (abstract m (world m)) [a & more] actions k 0]
      (if-not a
        nil
        (let [ok? (enabled? m s a)
              w2 (if (and (= :dayPasses (first a)) (not ok?)) [:refused :clock-stops] (step w a))
              refused? (vector? w2)]
          (cond (and ok? refused?) {:step k :action a :problem :refused :why w2}
                (and (not ok?) (not refused?)) {:step k :action a :problem :spec-forbids :real (abstract m w2)}
                refused? (recur w s more (inc k))
                :else
                (let [s2 (abstract m w2)
                      want (twin s a)]
                  (props/reached! :accepted-two (and (= :accept (first a)) (= 2 (count (second a)))))
                  (props/reached! :shown-on-archived (some #(and (untriaged? s2 %) (get-in s2 [:archived (get-in s2 [:fthread %])])) (:items m)))
                  (props/reached! :due-after-thread (some #(and (= :Deferred (get-in s2 [:fs %])) (get-in s2 [:due %])) (:items m)))
                  (props/reached! :due-by-date (some #(and (= :Deferred (get-in s2 [:fs %])) (not (get-in s2 [:due %])) (untriaged? s2 %)) (:items m)))
                  (props/reached! :finish-files-two (and (= :finish (first a)) (= 2 (count (nth a 2)))))
                  (props/reached! :deferred-then-dismissed (and (= :dismiss (first a)) (some #(= :Deferred (get-in s [:fs %])) (second a))))
                  (props/reached! :unlisted-refused (= :finishUnlisted (first a)))
                  (cond (not= want s2) {:step k :action a :problem :twin-differs :want want :real s2}
                        (seq (rules m w2 s2)) {:step k :action a :problem :rules :broken (rules m w2 s2)}
                        (seq (step-rules m s s2)) {:step k :action a :problem :step-rules :broken (step-rules m s s2)}
                        :else (recur w2 s2 more (inc k))))))))))

(deftest property-generated-follow-up-actions-keep-the-spec
  ;; Soak: VARV_PROPS=full bb test:props runs 20 times the trials.
  (props/check "follow-up actions" 200 (prop/for-all [actions gen-actions] (nil? (check-actions actions)))
               :explain check-actions
               :reach #{:accepted-two :shown-on-archived :due-after-thread :due-by-date :finish-files-two
                        :deferred-then-dismissed :unlisted-refused}))
