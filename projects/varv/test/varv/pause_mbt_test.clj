(ns varv.pause-mbt-test
  "The usage-limit pause of varv.super.model, driven through super.qnt's
  limits actions (desktop/build/varv/verify/quint). A driver commits each
  action as the command the controller, the person or a session would send,
  runs model/outbox-plan as dispatch! does and model/due on a clock, and
  keeps each conversation's mailbox files and transcript. Two uses:
  replay-trace follows a `quint run --mbt` trace of the pause module and
  compares the states (bb mbt varv-pause-mbt), and check runs generated
  action sequences (varv.gens.pause) against the spec's rules, then settles
  with the clock running and the sessions taking their mail."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [quint.core :as quint]
            [varv.gens.pause :as gens]
            [varv.props :as props]
            [varv.super.model :as model]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.properties :as prop]))

(defn- commit
  "STATE after PRINCIPAL's command CMD, its events numbered as varv.super.store
  does and timed at NOW, or [:refused error]."
  [state now principal cmd]
  (try (let [seq0 (:pbt/seq state 0)
             events (map-indexed (fn [i e] (assoc e :seq (+ seq0 i 1) :at now :v (model/version-of (:kind e))))
                                 (:events (model/decide state principal cmd)))]
         (assoc (reduce model/fold state events) :pbt/seq (+ seq0 (count events))))
       (catch clojure.lang.ExceptionInfo e [:refused (:error (ex-data e)) (ex-message e)])))

(defn- subject [s] (if (zero? s) "router" (str "W" s)))
(defn- conversation [s] (if (zero? s) "router" (str "c" s)))
(defn- row-no [id] (parse-long (subs id 1)))

(def t0 "The driver's clock at the start, epoch ms." 1795600000000)

(defn world
  "The Router registered and NW Workers working, each with its brief in the outbox."
  ([nw] (world nw t0))
  ([nw start-now]
   (let [run (fn [st principal cmd] (let [r (commit st start-now principal cmd)] (assert (map? r) (pr-str r)) r))
         st (run model/empty-state :controller {:id "reg" :command :register-router! :token-hash "rh" :args {:conversation "router"}})
         st (reduce (fn [st w]
                      (-> st
                          (run :owner {:id (str "t" w) :command :thread! :args {:title "t"}})
                          (run :owner {:id (str "s" w) :command :start-worker! :token-hash (str "h" w) :policy {:workers 10} :requires []
                                       :args {:thread (str "T" w) :workflow :change :brief "b" :repo "/r"}})
                          (run :controller {:id (str "r" w) :command :worker-running!
                                            :args {:worker (str "W" w) :conversation (conversation w) :wf-run "run" :workspace "/w"
                                                   :buffer "b" :started-at start-now}})))
                    st (range 1 (inc nw)))]
     {:nw nw :state st :now start-now :i 0 :files #{} :cancelled #{}
      :transcript (into {} (for [s (range (inc nw))] [s []]))
      :interrupted #{} :resumes []})))

(defn- wstate [w s] (if (zero? s) :working (get-in w [:state :workers (subject s) :state])))
(defn- paused? [w s] (some? (if (zero? s) (get-in w [:state :router :router :paused]) (get-in w [:state :workers (subject s) :paused]))))
(defn- live? [w s] (#{:working :cancelling} (wstate w s)))
(defn- rows [w] (sort-by (comp row-no :id) (vals (get-in w [:state :outbox]))))
(defn- kind-of [o]
  (cond (= :cancel (:delivery o)) :Cancel
        (str/starts-with? (:text o) "[Resumed]") :Continue
        (str/includes? (:text o) " brief for ") :Brief
        :else :Msg))

(defn- run-cmd
  "W after PRINCIPAL commits CMD, or [:refused ...]."
  [w principal cmd]
  (let [st (commit (:state w) (:now w) principal (assoc cmd :id (or (:id cmd) (str "c" (:i w)))))]
    (if (vector? st) st (assoc w :state st))))

(defn- dispatch
  "W after one dispatch! pass: model/outbox-plan on the files still waiting."
  [w]
  (let [waiting (set (keep #(when (and (= :sent (:state %)) ((:files w) [(:conversation %) (:message %)])) (:id %)) (rows w)))]
    (reduce (fn [w [kind x y]]
              (case kind
                :mailbox/send (update w :files conj [x (:message-id y)])
                :mailbox/delete (update w :files disj [x y])
                :command (let [w2 (run-cmd w :controller x)] (if (vector? w2) (throw (ex-info "plan refused" {:cmd x :why w2})) w2))))
            w (model/outbox-plan (:state w) waiting))))

(defn- box
  "The rows whose files wait in subject S's mailbox, oldest first."
  [w s]
  (filter #(and (= :sent (:state %)) ((:files w) [(conversation s) (:message %)])) (rows w)))

(defn- take-plan
  "The rows subject S's session takes now: a cancel first, then, unless it
  took one, all its mail."
  [w s]
  (let [b (box w s) cancels (filter #(= :Cancel (kind-of %)) b)]
    (cond (seq cancels) cancels
          ((:cancelled w) s) []
          :else b)))

(defn- take-mail
  "W after S's session takes its files (session/take-mail!, record!, a
  cancel by receive-control!) and the plan acks their rows."
  [w s]
  (let [taken (take-plan w s)
        mail (remove #(= :Cancel (kind-of %)) taken)
        w (reduce (fn [w o] (-> (run-cmd w :controller {:id (str "acked-" (:id o)) :command :outbox-acked! :args {:outbox (:id o)}})
                                (update :files disj [(conversation s) (:message o)])))
                  w taken)]
    (cond-> (update-in w [:transcript s] into (map (comp row-no :id) mail))
      (some #(= :Cancel (kind-of %)) taken) (update :cancelled conj s)
      (some #(= :Continue (kind-of %)) mail) (update :interrupted disj s))))

(defn enabled?
  "Whether action A, as super.qnt guards it, may run in W."
  [w [name x]]
  (case name
    :msg (live? w x)
    :limitHit true
    (:timerFires :resumeNow :cancelPause) (paused? w x)
    :take (and (live? w x) (seq (take-plan w x)))
    :cancel (= :working (wstate w x))
    :cancelDelivered (and (= :cancelling (wstate w x))
                          (some #(= :cancel-delivered! (get-in % [1 :command]))
                                (model/cancel-plan (:state w) (get-in w [:state :workers (subject x)]) {:agent {:pid 1} :jobs []})))
    :finish (= :working (wstate w x))
    (:dispatch :tick :clock :clock-ms :timers) true))

(defn step
  "W after action A, or [:refused ...] when the real code refuses it."
  [w [name x]]
  (let [i (:i w)
        w (update w :i inc)
        hit-at (+ (:now w) i 1)
        until (cond (zero? (mod i 5)) (max 0 (- hit-at 10000))
                    (odd? i) (+ (:now w) (* 60000 (mod i 7)))
                    :else nil)]
    (case name
      :msg (if (zero? x)
             (run-cmd w :owner {:command :say! :args {:text (str "m" i) :origin :emacs}})
             (run-cmd w :controller {:command :job-exited! :args {:worker (subject x) :job (str "j" i) :exit 0 :log "/l"}}))
      :limitHit (let [w2 (run-cmd w :controller {:command :limit-hit!
                                                 :args {:subject (subject x) :at hit-at :until until
                                                        :window "5-hour" :text "You've hit your 5-hour limit"}})]
                  (cond-> w2 (and (map? w2) (= :working (wstate w x))) (update :interrupted conj x)))
      :timerFires (let [p (if (zero? x) (get-in w [:state :router :router :paused]) (get-in w [:state :workers (subject x) :paused]))]
                    (run-cmd w :controller {:id (str "resume-" (subject x) "-" (:at p)) :command :pause-ended!
                                            :args {:subject (subject x) :how :timer :at (:at p)}}))
      :resumeNow (run-cmd w :owner {:command :pause-ended! :args {:subject (subject x) :how :now}})
      :cancelPause (some-> (run-cmd w :owner {:command :pause-ended! :args {:subject (subject x) :how :cancel}})
                           (#(if (vector? %) % (update % :interrupted disj x))))
      :dispatch (dispatch w)
      :take (take-mail w x)
      :cancel (run-cmd w :owner {:command :cancel! :args {:thread (str "T" x) :reason "stop"}})
      :cancelDelivered (run-cmd w :controller {:id (str "cancelled-" (subject x)) :command :cancel-delivered! :args {:worker (subject x)}})
      :finish (run-cmd w :controller {:command :finish-worker! :args {:worker (subject x) :state-after :done :reason "r"}})
      :compact (let [id (str "o" x)
                     compactable (set (:outbox (model/compactable (:state w) 0)))]
                 (if (compactable id)
                   (update w :state model/fold {:seq (inc (:pbt/seq (:state w) 0)) :at (:now w) :kind :compacted :data {:outbox [id] :workers []}})
                   [:refused :not-compactable id]))
      :tick w
      :clock (update w :now + (* 15000 x))
      :clock-ms (update w :now + x)
      :timers (reduce (fn [w cmd]
                        (let [w2 (run-cmd w :controller cmd)]
                          (cond-> w2 (= :pause-ended! (:command cmd)) (update :resumes conj [(:now w) (get-in cmd [:args :subject])]))))
                      w (model/due (:state w) (:now w))))))

(def ^:private wstates {:working :Working :cancelling :Cancelling :done :Done :cancelled :Cancelled})

(defn abstract
  "The real world W as super.qnt's l: wstate, paused, rows, nrows, the newest
  row each session took (last) and whether one came out of order. Rows past
  MAX-ROWS are out of the spec's bound, which ends a pause without its
  [Resumed] row once every row id is used."
  [w max-rows]
  (let [ss (range (inc (:nw w)))
        by-no (into {} (map (juxt (comp row-no :id) identity)) (rows w))]
    {:wstate (into {} (for [s ss] [s (wstates (wstate w s))]))
     :paused (into {} (for [s ss] [s (paused? w s)]))
     :rows (into {} (for [r (range 1 (inc max-rows)) :let [o (by-no r)]]
                      [r (if o
                           {:st ({:pending :Pending :sent :InMailbox :done :Taken :dropped :Dropped} (:state o))
                            :to (if (= "router" (:conversation o)) 0 (parse-long (subs (:conversation o) 1)))
                            :kind (kind-of o)}
                           {:st :NoRow :to 0 :kind :Msg})]))
     :nrows (min max-rows (get-in w [:state :counters :outbox] 0))
     :last (into {} (for [[s t] (:transcript w)] [s (reduce max 0 (filter #(<= % max-rows) t))]))
     :disorder (boolean (some (fn [[_ t]] (not (apply < -1 t))) (:transcript w)))}))

;; Rules

(def ^:private pause-actions #{:limitHit :timerFires :resumeNow :cancelPause :timers})

(defn- step-problems
  "What the step from W0 to W1 on action A breaks: mail sent to a paused session,
  a [Resumed] row for a Worker not working, a pause action that moves a Worker's
  state, or two timer resumes closer than the stagger."
  [w0 w1 a]
  (let [before (into {} (map (juxt :id identity)) (rows w0))
        fresh (remove #(before (:id %)) (rows w1))
        paused-conv (fn [w c] (paused? w (if (= "router" c) 0 (parse-long (subs c 1)))))]
    (cond-> []
      (some #(and (= :pending (:state (before (:id %)))) (= :sent (:state %)) (not= :Cancel (kind-of %))
                  (paused-conv w0 (:conversation %)) (paused-conv w1 (:conversation %)))
            (rows w1))
      (conj [:sent-while-paused])
      (some #(and (= :Continue (kind-of %)) (not= "router" (:conversation %))
                  (not= :working (wstate w0 (parse-long (subs (:conversation %) 1)))))
            fresh)
      (conj [:continue-to-finished fresh])
      (and (vector? a) (pause-actions (first a))
           (not= (update-vals (:workers (:state w0)) :state)
                 (update-vals (:workers (:state w1)) :state)))
      (conj [:pause-moved-a-worker a])
      (some (fn [[[a _] [b _]]] (< (- b a) (:stagger-ms model/pause-timing))) (partition 2 1 (:resumes w1)))
      (conj [:resumes-not-staggered (:resumes w1)]))))

(defn- next-due-problems
  "Whether model/next-due, which the dispatcher sleeps until, disagrees with
  model/due on W's state: due has commands at a time just when next-due is
  at or before it, now and at next-due itself."
  [w]
  (let [st (:state w)
        nd (model/next-due st)]
    (for [t (cond-> [(:now w)] nd (conj nd (dec nd)))
          :when (not= (boolean (seq (model/due st t))) (boolean (and nd (<= nd t))))]
      [:next-due-disagrees t nd (model/due st t)])))

(defn- world-problems [w]
  (cond-> (vec (next-due-problems w))
    (some (fn [[_ t]] (not (apply < -1 t))) (:transcript w)) (conj [:out-of-order (:transcript w)])))

(defn run-actions
  "[world action] after each generated action, skipping disabled actions except
  unpaused :resumeNow/:cancelPause which verify real :not-paused refusals."
  [{:keys [actions start-now]}]
  (reductions (fn [[w] a]
                (cond (enabled? w a)
                      (let [w2 (step w a)] (if (vector? w2) [w [:refused a w2]] [w2 a]))
                      (#{:resumeNow :cancelPause} (first a))
                      (let [r (step w a)]
                        (if (and (vector? r) (= :not-paused (second r)))
                          [w [:expected-refusal a]]
                          [w [:unexpected-accept a r]]))
                      :else [w nil]))
              [(world 2 (or start-now t0)) :init] actions))

(defn- settle
  "W after the account recovers: the clock runs, timers fire, the
  controller dispatches and ends the cancels its sessions took, and every
  live session takes its mail, until nothing moves."
  [w]
  (loop [w w n 0]
    (let [ss (range (inc (:nw w)))
          w2 (reduce (fn [w a] (if (enabled? w a) (step w a) w))
                     (-> w (step [:clock 4]) (step [:timers nil]) dispatch)
                     (concat (map #(vector :take %) ss) (map #(vector :cancelDelivered %) (rest ss))))]
      (if (or (> n 300)
              (and (empty? (model/pauses (:state w2))) (= (dissoc (:state w) :pbt/seq) (dissoc (:state w2) :pbt/seq)) (= (:files w) (:files w2))))
        w2
        (recur w2 (inc n))))))

(defn check
  "What a generated action sequence breaks: a refused action, the rules
  after every step, then once settled: a pause left, a row neither taken nor
  dropped, or a session whose turn a limit stopped and nothing continued."
  [input]
  (let [steps (run-actions input)
        refused (some (fn [[_ a]] (when (and (vector? a) (#{:refused :unexpected-accept} (first a))) [a])) steps)
        ws (map first steps)
        end (settle (last ws))]
    (vec (concat refused
                 (some (fn [[[w0] [w1 a]]] (not-empty (step-problems w0 w1 a))) (partition 2 1 steps))
                 (some #(not-empty (world-problems %)) ws)
                 (world-problems end)
                 (when-let [p (seq (model/pauses (:state end)))] [[:still-paused p]])
                 (when-let [r (seq (remove #(#{:done :dropped} (:state %)) (rows end)))] [[:undelivered (map :id r)]])
                 (when-let [s (seq (filter #(live? end %) (:interrupted end)))] [[:not-continued s]])))))

(defn observe
  "The pauses, held rows and Worker states after each action taken, and
  labels for the paths the brief names."
  [input]
  (let [steps (remove (comp nil? second) (run-actions input))
        shape (fn [w] [(count (model/pauses (:state w))) (count (filter #(= :pending (:state %)) (rows w)))
                       (sort (map :state (vals (get-in w [:state :workers]))))])]
    {:steps (map (fn [[w a]] {:state (shape w) :action (if (keyword? a) a (first a))}) steps)
     :labels (set (keep (fn [[[w0] [w1 a]]]
                          (when (vector? a)
                            (case (first a)
                              :expected-refusal :not-paused-refused
                              :msg (when (paused? w0 (second a)) :mail-while-paused)
                              :limitHit (cond (= :cancelling (wstate w0 (second a))) :limit-during-cancel
                                              (some #(= [(:now w0) (subject (second a))] %) (:resumes w0)) :limit-right-after-resume
                                              (paused? w0 (second a)) :limit-while-paused
                                              (zero? (mod (:i w0) 5)) :until-before-at)
                              :cancel (when (paused? w0 (second a)) :cancel-while-paused)
                              :clock-ms (when (#{44999 45000 45001} (second a)) :boundary-stagger)
                              :timers (when (> (count (:resumes w1)) (count (:resumes w0)))
                                        (if (and (empty? (:resumes w0)) (< (:now w0) (:stagger-ms model/pause-timing)))
                                          :small-clock-first-resume
                                          :timer-resumed))
                              nil)))
                        (partition 2 1 steps)))}))

(deftest property-generated-pauses-keep-the-spec
  (props/check "pause actions" 200
               (prop/for-all [input gens/gen-input]
                 (let [obs (observe input)]
                   (run! props/reached! (:labels obs))
                   (props/reached! :small-clock-start (< (or (:start-now input) t0) (:stagger-ms model/pause-timing)))
                   (empty? (check input))))
               :explain check
               :reach #{:mail-while-paused :limit-during-cancel :limit-right-after-resume :limit-while-paused
                        :cancel-while-paused :timer-resumed :not-paused-refused :until-before-at
                        :boundary-stagger :small-clock-start}))

;; Replaying Quint traces

(def pause-module "super.qnt's pause instance." {:nw 1 :max-rows 4})
(def super-spec (str (fs/path (fs/parent (fs/parent (fs/parent *file*))) "verify" "quint" "super.qnt")))

(defn- itf-states [text]
  (vec (for [st (get (json/parse-string text) "states")]
         (into {:action (get st "mbt::actionTaken")
                :picks (into {} (for [[k v] (get st "mbt::nondetPicks") :when (= "Some" (get v "tag"))] [(keyword k) (quint/itf-value (get v "value"))]))}
               (for [[k v] (dissoc st "#meta" "mbt::actionTaken" "mbt::nondetPicks")]
                 [(keyword (last (str/split k #"::"))) (quint/itf-value v)])))))

(defn quint-traces [n seed max-steps]
  (let [dir (fs/create-temp-dir {:prefix "pause-mbt"})]
    (try (let [{:keys [exit out err]} (p/sh {:dir (str dir)} "quint" "run" "--main" "pause" "--mbt" "--max-samples" (str n)
                                           "--n-traces" (str n) "--max-steps" (str max-steps) "--seed" (str seed)
                                           "--out-itf" "t{seq}.itf.json" super-spec)]
           (when-not (zero? exit) (throw (ex-info (str "quint run failed: " out err) {})))
           (vec (for [f (sort-by #(parse-long (re-find #"\d+" (fs/file-name %))) (fs/glob dir "t*.itf.json"))]
                  (itf-states (slurp (str f))))))
         (finally (fs/delete-tree dir)))))

(defn replay-trace
  "Follow STATES, a quint run --mbt trace of the pause module as
  [{:action :picks :l}], on the real model. Returns nil when every state
  agrees, else where they first differ."
  [states]
  (let [{:keys [nw max-rows]} pause-module
        want #(select-keys (:l %) [:wstate :paused :rows :nrows :last :disorder])]
    (loop [world-w (world nw) [st & more] (rest states) i 1]
      (if-not st
        nil
        (let [{:keys [s w r]} (:picks st)
              a [(keyword (:action st)) (or s w r)]
              w2 (step world-w a)]
          (cond (vector? w2) {:step i :action a :problem :refused :why w2 :quint (want st) :real (abstract world-w max-rows)}
                (not= (want st) (abstract w2 max-rows)) {:step i :action a :problem :states-differ :quint (want st) :real (abstract w2 max-rows)}
                :else (recur w2 more (inc i))))))))

(deftest quint-pause-traces-agree-with-the-model
  (if-not (fs/which "quint")
    (println "pause-mbt: quint is not on PATH; trace replay skipped")
    (let [n (if (= "full" (System/getenv "VARV_PROPS")) 200 25)
          seed (or (some-> (System/getenv "VARV_PROP_SEED") parse-long) 7)
          traces (quint-traces n seed 25)
          divergences (keep replay-trace traces)]
      (is (= n (count traces)))
      (is (< 50 (reduce + (map count traces))) "the traces take steps")
      (is (empty? divergences) (pr-str (first divergences))))))

(deftest the-named-cases-agree-with-the-spec
  ;; super.qnt's pause runs on the real model: a limit during a tool call,
  ;; during a cancel, and a second limit right after resuming.
  (let [m (:max-rows pause-module)
        run (fn [actions] (reduce (fn [w a] (let [w2 (step w a)] (is (map? w2) (pr-str a w2)) w2)) (world 1) actions))
        tool (run [[:dispatch] [:take 1] [:limitHit 1] [:msg 1] [:msg 0] [:dispatch] [:timerFires 1] [:dispatch] [:take 1]])
        cancel (run [[:limitHit 1] [:cancel 1] [:limitHit 1] [:dispatch] [:take 1] [:cancelDelivered 1] [:dispatch]])
        second (run [[:limitHit 0] [:msg 0] [:timerFires 0] [:limitHit 0] [:dispatch]])]
    (is (= [1 2 4] (get-in tool [:transcript 1])))
    (is (= :Cancelled (get-in (abstract cancel m) [:wstate 1])))
    (is (= :Dropped (get-in (abstract cancel m) [:rows 1 :st])))
    (is (= [:Pending :Pending] (map #(get-in (abstract second m) [:rows % :st]) [2 3])))
    (is (= [2 3 4] (get-in (-> second (step [:timerFires 0]) dispatch (step [:take 0])) [:transcript 0])))))
