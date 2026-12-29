(ns spejare.loop
  "The planner loops: `do`, which lets a model propose steps toward a goal, and
  `guide`, which only shows the person what to do next. A loop sends no input
  of its own. It turns each proposal into steps as data, has spejare.agent
  admit them and spejare.broker run them, and so stands under the same gate,
  approvals and app policy as every other front end. The port is the broker's,
  with these besides:

    :plan!          {:system :messages :png :private? :cancel?} -> {:ok :text}
    :capture-png!   optional: obs -> PNG bytes of the screen
    :read-at        optional: obs rect -> the words the screen reads there
    :verify-visual  optional: before-png after-png condition -> {:yes :p}
    :sleep!         ms -> waits
    :speak!         optional: text -> says it
    :on-event!      optional: event map -> nil
    :cancelled?     optional: -> whether the person called it off
    :paused?        optional: -> whether the person asked for a pause
    :wait-resume!   optional: why -> {:op :resume :note} or {:op :abort :reason}
    :wait-answer!   optional: question -> {:text} or {:cancelled true}
    :drain-steering! optional: -> what the person said meanwhile
    :has-steering?  optional: -> whether there is any"
  (:require [clojure.string :as str]
            [spejare.agent :as agent]
            [spejare.apps :as apps]
            [spejare.broker :as broker]
            [spejare.controls :as controls]
            [spejare.evidence :as evidence]
            [spejare.gate :as gate]
            [spejare.keys :as keys]
            [spejare.local :as local]
            [spejare.planner :as planner]
            [spejare.prefs :as prefs]
            [spejare.risk :as risk]))

(def ^:private max-evidence-rejections 2)
(def ^:private max-invalid-turns 3)
(def ^:private button-codes {:left 272 :right 273 :middle 274})

(def ^:private replannable
  "Refusals the planner may answer with another proposal: the screen moved on,
  or the step aimed at something it may not touch."
  #{:stale-version :target-unclear :off-limits-app :unknown-window :invalid-action})

(defn- emit! [port ev]
  (when-let [f (:on-event! port)] (f ev)))

(defn- audit! [port n facts]
  (when-let [f (:audit! port)] (f n facts)))

(defn- speak! [port text]
  (when-let [f (:speak! port)] (f text)))

(defn- hook? [port k] (boolean (when-let [f (get port k)] (f))))

(defn- preempted? [{:keys [seat]}]
  (not (and (true? (:active seat)) (false? (:preempted seat)))))

(defn- focused [{:keys [elements]}]
  (some #(when (:focused %) %) elements))

(defn- state-hash-of [obs]
  (or (:state-hash obs) (:hash (focused obs)) (:hash obs)))

(defn- watch
  "The screen as a planner may see it: private windows without their names,
  and the windows as numbered controls where the port brings none."
  [port]
  (let [obs (apps/mask-all ((:observe! port)))]
    (cond-> obs (not (:controls obs)) (assoc :controls (controls/from-windows obs)))))

(defn- draw-decision [kind ops output]
  (let [session (gate/enter-mode :read-only-annotate false false)
        action (gate/decide-draw kind)]
    (or (some #(when (not= :ok %) %)
              (list* session action (map-indexed (fn [i op] (gate/decide-mark op output i)) ops)))
        :ok)))

(defn preview-ops
  "The marks that show a step before it runs: the target, and an arrow to it
  from the cursor when that is some way off."
  [obs rect intent shape]
  (let [output (or (:output obs) [1600 1000])
        [out-w out-h] output
        main-mark (when rect (broker/mark (or shape :ring) (assoc rect :label intent) output))
        [cx cy] (:cursor obs)
        [tx ty] (when rect (broker/aim-point rect))
        aim-arrow (when (and cx cy tx ty
                             (<= 0 cx (dec out-w)) (<= 0 cy (dec out-h))
                             (<= 0 tx (dec out-w)) (<= 0 ty (dec out-h))
                             (> (+ (abs (- tx cx)) (abs (- ty cy))) 24))
                    {:kind :arrow :x1 cx :y1 cy :x2 tx :y2 ty :color "#0d7680"})]
    (vec (remove nil? [main-mark aim-arrow]))))

(defn callout-op
  "A label at the top left that says TEXT: an answer, a question or a refusal."
  [obs text]
  (let [[out-w out-h] (or (:output obs) [1600 1000])
        clean (some-> text str (str/replace #"\p{Cntrl}+" " ") str/trim not-empty)]
    (when (and clean (>= out-w 64) (>= out-h 64))
      [{:kind :label :x 24 :y 24 :label (subs clean 0 (min 80 (count clean))) :color "#0d7680"}])))

(defn show-overlay!
  "Draws OPS when spejare-gate allows each. :ok, or the gate's refusal."
  [port obs ops]
  (if (empty? ops)
    :ok
    (let [output (or (:output obs) [1600 1000])
          d (draw-decision :annotate ops output)]
      (if (= :ok d)
        (do (when-let [a! (:annotate! port)] (a! ops)) :ok)
        d))))

(defn clear-overlay!
  [port]
  (when (= :ok (draw-decision :clear-annotations [] [1 1]))
    (when-let [c! (:clear! port)] (c!))))

(defn- find-one
  [port obs target]
  (let [{:keys [rects]} ((:locate port) target obs)]
    (if (= 1 (count rects))
      {:ok true :rect (first rects)}
      {:ok false :error :target-unclear :matches (count rects) :target target})))

(defn- aimed
  "STEP bound to RECT as it was found on OBS."
  [obs rect step]
  (assoc step :rect rect :seen (broker/seen obs rect)))

(defn- click-step
  "A click on RECT. What it may commit is judged from every text at hand: the
  planner's words for the target and for its intent, the name the tiers found
  it by and what the screen reads there. The planner cannot talk a Pay button
  down, and the approval shows the screen's words before the planner's."
  [port obs rect {:keys [target button]} intent]
  (let [read (when-let [f (:read-at port)] (f obs rect))
        kind (risk/click-kind target intent (:label rect) read)
        shown (or (not-empty read) (not-empty (:label rect)) target)]
    (aimed obs rect
           (cond-> {:do :click :target target :kind kind
                    :button (get button-codes (or button :left) 272)
                    :label (str shown (when (and intent (not= intent shown)) (str " (agent: " intent ")")))}
             (= :payment-confirm kind)
             (assoc :amount (or (risk/amount (str/join " " (remove nil? [read (:label rect) target intent])))
                                "unknown"))))))

(defn- from-dsl
  "A step compiled from the controls DSL, its click bound to OBS and judged
  from the screen's words and the planner's intent like any other click."
  [port obs intent controls {:keys [do target kind label amount control-id] :as step}]
  (if-let [pt (and (= :click do) (local/literal-rect target))]
    (let [ctrl-rect (some #(when (= control-id (:id %)) (:rect %)) controls)
          read (when-let [f (:read-at port)] (f obs (or ctrl-rect pt)))
          kind (risk/raise kind (risk/click-kind label intent read))
          shown (or (not-empty read) label)]
      (aimed obs pt
             (cond-> (assoc step :kind kind
                            :label (str shown (when (and intent (not= intent shown) (not (str/includes? (str shown) intent)))
                                                (str " (agent: " intent ")"))))
               (= :payment-confirm kind)
               (assoc :amount (or amount
                                  (risk/amount (str/join " " (remove nil? [read label intent])))
                                  "unknown")))))
    step))

(defn- compile-turn
  "A planner :propose turn as broker steps, with the rect to preview."
  [port obs {:keys [action dsl intent]}]
  (cond
    (and dsl (seq (:controls obs)))
    (let [res (controls/compile-dsl dsl (:controls obs) {:secret-resolver (:secret-resolver port)})]
      (if (:ok res)
        (let [first-id (some :control-id (:steps res))]
          {:ok true :steps (mapv #(from-dsl port obs intent (:controls obs) %) (:steps res)) :intent intent
           :preview-rect (some #(when (= first-id (:id %)) (:rect %)) (:controls obs))})
        {:ok false :error :dsl-mismatch :detail (dissoc res :ok)}))

    action
    (let [{:keys [do target text chord dx dy from to button]} action]
      (case do
        :read {:ok true :steps [] :intent intent}

        :click
        (let [{:keys [ok rect] :as hit} (find-one port obs target)]
          (if ok
            {:ok true :preview-rect rect :intent intent :steps [(click-step port obs rect action intent)]}
            hit))

        :move
        (let [{:keys [ok rect] :as hit} (find-one port obs target)]
          (if ok
            {:ok true :preview-rect rect :intent intent
             :steps [(aimed obs rect {:do :move :target target :label (or intent target)})]}
            hit))

        :scroll
        (let [rect (when-not (str/blank? target) (:rect (find-one port obs target)))
              step {:do :scroll :dx (or dx 0.0) :dy (or dy -120.0) :label (or intent "scroll")}]
          {:ok true :preview-rect rect :intent intent
           :steps [(if rect (aimed obs rect step) step)]})

        :drag
        (if (and from to)
          {:ok true :intent intent
           :preview-rect {:x (first to) :y (second to) :w 24 :h 24}
           :steps [(-> {:do :drag :from from :to to :label (or intent "drag")
                        :button (get button-codes (or button :left) 272)}
                       (assoc :seen (broker/seen obs {:x (first from) :y (second from)})))]}
          {:ok false :error :invalid-action :reason "drag requires :from [x y] and :to [x y]"})

        :type
        (if-let [ks (keys/text (str text))]
          {:ok true :intent intent
           :steps [{:do :type :keys ks :text (str text) :kind :key-type :label (str "type " (pr-str (str text)))}]}
          {:ok false :error :untypeable-text})

        :press
        (if-let [k (keys/chord (str chord))]
          {:ok true :intent intent
           :steps [{:do :press :keys [k] :kind (risk/key-kind k)
                    :label (str "press " (str/lower-case (str chord)))}]}
          {:ok false :error :invalid-key-chord :chord chord})

        {:ok false :error :unsupported-action :do do}))

    :else
    {:ok false :error :empty-proposal}))

(defn- run-steps!
  "Has the agent policy admit each of STEPS on the screen as it then is, and
  the broker run it. {:ok true}, or the first {:ok false :refusal :reason}."
  [port session steps]
  (loop [[step & more] steps]
    (if-not step
      {:ok true}
      (let [{:keys [refusal] guarded :port :as admitted} (agent/admit port (watch port) step)
            r (if refusal
                (assoc (select-keys admitted [:refusal :reason]) :ok false)
                (reduce (fn [_ s] (let [r (broker/step! guarded session s)] (if (:ok r) r (reduced r))))
                        {:ok true}
                        (:steps admitted)))]
        (if (:ok r) (recur more) r)))))

(defn- broker-port
  [port]
  (cond-> port
    (not (:pause! port)) (assoc :pause! (fn [] (when-let [sleep! (:sleep! port)] (sleep! 30))))))

(defn drive!
  "Works toward GOAL: a planner proposes one step a turn, and the broker runs
  what the person's session, the gate and the app policy allow. The person
  can steer, pause and call it off; touching the keyboard or the pointer
  pauses it. Under the :dry-run and :guide approval presets nothing is sent
  and the steps are only shown. It ends as :done once the planner's evidence
  holds, or as :refused, :aborted, :stopped, :asking or :failed."
  [port {:keys [task goal prefs]}]
  (let [prefs (prefs/sanitize prefs)
        preset (:approval prefs)
        live? (not (#{:dry-run :guide} preset))
        port (broker-port port)
        preview-ms (prefs/effective-preview-ms prefs (if live? :assisted-control :read-only-annotate))
        max-steps (:max-steps prefs)
        max-reconciles (:max-reconciles prefs)
        open! #(broker/open! port task {:every-step (= :per-step preset) :resume %})
        init-obs (watch port)
        opened (if live? (open! nil) {:ok true})]
    (if-not (:ok opened)
      {:status :refused :refusal (:refusal opened) :reason (:reason opened) :actions 0}
      (let [session (atom (:session opened))
            armed (atom live?)
            acted #(if-let [s @session] @(:acted s) 0)
            disarm! #(when @armed (reset! armed false) (broker/close! port @session))
            reopen! (fn []
                      (disarm!)
                      (if-not live?
                        {:ok true}
                        (let [again (open! @session)]
                          (when (:ok again) (reset! session (:session again)) (reset! armed true))
                          again)))
            hold! (fn [turn why]
                    (disarm!)
                    (emit! port {:event :paused :step turn :reason why})
                    (if-let [wait! (:wait-resume! port)]
                      (let [res (wait! why)]
                        (if (= :resume (:op res))
                          (let [again (reopen!)]
                            (if (:ok again)
                              (do (emit! port {:event :resumed :step turn :note (:note res)})
                                  {:note (:note res)})
                              {:end {:status :refused :refusal (:refusal again) :reason (:reason again)}}))
                          {:end {:status :aborted :reason (or (:reason res) :aborted-while-paused)}}))
                      {:end {:status :refused :refusal why
                             :reason "the person took over, and nothing is here to resume it"}}))]
        (try
          (loop [turn 1
                 history []
                 ledger {:observations 1
                         :initial-hash (state-hash-of init-obs)
                         :initial-text (evidence/observation-text init-obs)
                         :started-ms ((:now-ms port))
                         :started-wall-ms (System/currentTimeMillis)
                         :download-dir (:download-dir port)}
                 last-outcome nil
                 reconciles 0
                 ev-rejects 0
                 invalid-turns 0]
            (let [end (fn [m] (merge {:actions (acted) :steps (dec turn)} m))
                  obs (watch port)
                  why-held (cond (hook? port :paused?) :pause-requested
                                 (and @armed (or (preempted? obs) (= :paused-by-human (:status last-outcome)))) :human-preempted)]
              (cond
                (hook? port :cancelled?)
                (do (emit! port {:event :aborted :step turn :reason :cancelled})
                    (end {:status :aborted :reason :cancelled}))

                (> turn max-steps)
                (do (emit! port {:event :stopped :step turn :reason :max-steps})
                    (end {:status :stopped :reason :max-steps :steps max-steps}))

                why-held
                (let [held (hold! turn why-held)]
                  (if (:end held)
                    (end (:end held))
                    (recur turn history ledger {:status :resumed-after-human :note (:note held)}
                           0 ev-rejects invalid-turns)))

                :else
                (let [steering (when-let [drain! (:drain-steering! port)] (drain!))
                      ledger (-> ledger (update :observations inc) (assoc :actions (acted)))
                      private? (apps/private-in? obs nil)
                      png (when (and (:capture-png! port) (not private?)) ((:capture-png! port) obs))
                      turn-obs {:step turn
                                :goal goal
                                :mode (if live? :drive :dry-run)
                                :steering steering
                                :state-hash (state-hash-of obs)
                                :elements (:elements obs)
                                :controls (:controls obs)
                                :cursor (:cursor obs)
                                :last-outcome last-outcome}
                      {:keys [system messages]} (planner/build-messages turn-obs prefs history)
                      plan-res ((:plan! port) {:system system :messages messages :png png
                                               :private? private? :cancel? (:cancelled? port)})]
                  (if-not (:ok plan-res)
                    (if (= :cancelled (:error plan-res))
                      (end {:status :aborted :reason :cancelled})
                      (end {:status :failed :error (:error plan-res) :reason (:reason plan-res)}))
                    (let [parsed (planner/parse-turn (:text plan-res))
                          history (conj history
                                        {:role "user" :content (planner/format-observation turn-obs)}
                                        {:role "assistant" :content (:text plan-res)})
                          replan (fn [outcome]
                                   (if (< reconciles max-reconciles)
                                     [:recur outcome]
                                     [:end {:status :refused :refusal (or (:error outcome) :target-unclear)
                                            :reason (or (:reason outcome) (pr-str (dissoc outcome :status)))}]))]
                      (case (:type parsed)
                        :ask
                        (do
                          (show-overlay! port obs (callout-op obs (:question parsed)))
                          (emit! port {:event :ask :step turn :question (:question parsed)})
                          (speak! port (:question parsed))
                          (if-let [wait-answer! (:wait-answer! port)]
                            (let [answer (wait-answer! (:question parsed))]
                              (if (:cancelled answer)
                                (end {:status :aborted :reason :cancelled})
                                (recur (inc turn) history ledger {:status :user-answered :answer (:text answer)}
                                       0 ev-rejects 0)))
                            (end {:status :asking :question (:question parsed)})))

                        :done
                        (let [verdict (evidence/judge-done port (cond-> ledger png (assoc :after-png png)) obs (:evidence parsed))]
                          (cond
                            (:ok verdict)
                            (do
                              (show-overlay! port obs (callout-op obs (:answer parsed)))
                              (emit! port {:event :done :step turn :answer (:answer parsed) :evidence (:evidence verdict)})
                              (speak! port (:answer parsed))
                              (end {:status :done :answer (:answer parsed) :evidence (:evidence verdict) :steps turn}))

                            (>= (inc ev-rejects) max-evidence-rejections)
                            (end {:status :refused :refusal :evidence-missing
                                  :reason (get-in verdict [:evidence :reason]) :steps turn})

                            :else
                            (do
                              (emit! port {:event :evidence-rejected :step turn :reason (get-in verdict [:evidence :reason])})
                              (recur (inc turn) history ledger
                                     {:status :evidence-missing :reason (get-in verdict [:evidence :reason])}
                                     0 (inc ev-rejects) 0))))

                        :propose
                        (let [{:keys [steps intent preview-rect] :as compiled} (compile-turn port obs parsed)]
                          (cond
                            (not (:ok compiled))
                            (let [[op outcome] (replan (assoc (dissoc compiled :ok) :status :reconcile))]
                              (if (= :recur op)
                                (recur turn history ledger outcome (inc reconciles) ev-rejects 0)
                                (end outcome)))

                            (empty? steps)
                            (recur (inc turn) history ledger {:status :looked-again} 0 ev-rejects 0)

                            (not live?)
                            (let [ops (preview-ops obs preview-rect intent :ring)]
                              (show-overlay! port obs ops)
                              (emit! port {:event :dry-run-preview :step turn :intent intent :ops ops})
                              (recur (inc turn) history ledger {:status :dry-run-ok :intent intent} 0 ev-rejects 0))

                            :else
                            (let [ops (preview-ops obs preview-rect intent :ring)
                                  _ (when (seq ops)
                                      (show-overlay! port obs ops)
                                      (emit! port {:event :preview :step turn :intent intent :ops ops})
                                      (when (and (pos? preview-ms) (:sleep! port))
                                        ((:sleep! port) preview-ms)))]
                              (cond
                                (hook? port :cancelled?)
                                (do (emit! port {:event :aborted :step turn :reason :cancelled})
                                    (end {:status :aborted :reason :cancelled}))

                                (hook? port :paused?)
                                (recur turn history ledger {:status :pause-requested} reconciles ev-rejects 0)

                                :else
                                (let [before (acted)
                                      {:keys [ok refusal reason expired]} (run-steps! port @session steps)
                                      ledger (cond-> (assoc ledger :actions (acted)) png (assoc :before-png png))]
                                  (cond
                                    ok
                                    (do
                                      (emit! port {:event :acted :step turn :intent intent
                                                   :actions (- (acted) before) :reconciles reconciles})
                                      (recur (inc turn) history ledger {:status :ok :intent intent} 0 ev-rejects 0))

                                    (= :human-preempted refusal)
                                    (recur turn history ledger {:status :paused-by-human} reconciles ev-rejects 0)

                                    (and (= :approval-required refusal) expired)
                                    (let [again (reopen!)]
                                      (if (:ok again)
                                        (recur turn history ledger {:status :session-renewed} reconciles ev-rejects 0)
                                        (end {:status :refused :refusal (:refusal again) :reason (:reason again) :steps turn})))

                                    (replannable refusal)
                                    (let [[op outcome] (replan {:status :reconcile :error refusal :reason reason})]
                                      (emit! port {:event :reconcile :step turn :attempt (inc reconciles) :reason refusal})
                                      (if (= :recur op)
                                        (recur turn history ledger outcome (inc reconciles) ev-rejects 0)
                                        (end (assoc outcome :steps turn))))

                                    :else
                                    (end {:status :refused :refusal refusal :reason reason :steps turn})))))))

                        (if (>= (inc invalid-turns) max-invalid-turns)
                          (end {:status :failed :error :invalid-planner-output
                                :reason (or (:reason parsed) "this is not a step of do")})
                          (recur turn history ledger
                                 {:status :invalid-turn :reason (or (:reason parsed) "reply with propose, ask or done")}
                                 reconciles ev-rejects (inc invalid-turns))))))))))
          (finally (disarm!)))))))

(defn- wait-for-human-change!
  "Waits until what BASE-OBS shows has changed, the person steers or calls it
  off, or TIMEOUT-MS pass. It compares the state hash alone, which the
  pointer and spejare's own marks leave as it is."
  [port base-obs poll-ms timeout-ms]
  (let [t0 ((:now-ms port))
        base-hash (state-hash-of base-obs)]
    (loop []
      (cond
        (hook? port :cancelled?) {:status :cancelled}
        (hook? port :paused?) {:status :paused}
        (hook? port :has-steering?) {:status :steered}
        (>= (- ((:now-ms port)) t0) timeout-ms) {:status :timeout}
        :else
        (do
          (when-let [sleep! (:sleep! port)] (sleep! poll-ms))
          (let [now-obs (watch port)]
            (if (and base-hash (not= base-hash (state-hash-of now-obs)))
              {:status :changed :obs now-obs}
              (recur))))))))

(defn guide!
  "Shows the person how to reach GOAL, one highlighted step at a time, and
  waits for them to take it. Read-only: it draws, and never asks for a
  session, a seat or an approval."
  [port {:keys [goal prefs]}]
  (let [prefs (prefs/sanitize prefs)
        max-steps (:max-steps prefs)
        d0 (gate/enter-mode :read-only-annotate false false)]
    (if (not= :ok d0)
      {:status :refused :refusal d0 :steps 0}
      (loop [turn 1
             history []
             last-outcome nil
             invalid-turns 0]
        (cond
          (hook? port :cancelled?)
          (do (clear-overlay! port)
              {:status :aborted :reason :cancelled :steps (dec turn)})

          (> turn max-steps)
          (do (clear-overlay! port)
              {:status :stopped :reason :max-steps :steps max-steps})

          (hook? port :paused?)
          (do
            (emit! port {:event :paused :step turn :reason :pause-requested})
            (if-let [wait! (:wait-resume! port)]
              (let [res (wait! :pause-requested)]
                (if (= :resume (:op res))
                  (do (emit! port {:event :resumed :step turn :note (:note res)})
                      (recur turn history {:status :resumed-after-human :note (:note res)} invalid-turns))
                  (do (clear-overlay! port)
                      {:status :aborted :reason (or (:reason res) :aborted-while-paused) :steps (dec turn)})))
              (do (clear-overlay! port)
                  {:status :paused :reason :pause-requested :steps (dec turn)})))

          :else
          (let [obs (watch port)
                steering (when-let [drain! (:drain-steering! port)] (drain!))
                private? (apps/private-in? obs nil)
                png (when (and (:capture-png! port) (not private?)) ((:capture-png! port) obs))
                turn-obs {:step turn
                          :goal goal
                          :mode :guide
                          :steering steering
                          :state-hash (state-hash-of obs)
                          :elements (:elements obs)
                          :controls (:controls obs)
                          :cursor (:cursor obs)
                          :last-outcome last-outcome}
                {:keys [system messages]} (planner/build-messages turn-obs prefs history)
                plan-res ((:plan! port) {:system system :messages messages :png png
                                         :private? private? :cancel? (:cancelled? port)})]
            (if-not (:ok plan-res)
              (do (clear-overlay! port)
                  {:status (if (= :cancelled (:error plan-res)) :aborted :failed)
                   :error (:error plan-res) :reason (:reason plan-res) :steps (dec turn)})
              (let [parsed (planner/parse-turn (:text plan-res))
                    history (conj history
                                  {:role "user" :content (planner/format-observation turn-obs)}
                                  {:role "assistant" :content (:text plan-res)})]
                (case (:type parsed)
                  :done
                  (do
                    (show-overlay! port obs (callout-op obs (:answer parsed)))
                    (emit! port {:event :done :step turn :answer (:answer parsed)})
                    (speak! port (:answer parsed))
                    {:status :done :answer (:answer parsed) :steps turn})

                  :ask
                  (do
                    (show-overlay! port obs (callout-op obs (:question parsed)))
                    (emit! port {:event :ask :step turn :question (:question parsed)})
                    (speak! port (:question parsed))
                    (if-let [wait-answer! (:wait-answer! port)]
                      (let [answer (wait-answer! (:question parsed))]
                        (if (:cancelled answer)
                          (do (clear-overlay! port)
                              {:status :aborted :reason :cancelled :steps (dec turn)})
                          (recur (inc turn) history {:status :user-answered :answer (:text answer)} 0)))
                      {:status :asking :question (:question parsed) :steps turn}))

                  :guide
                  (let [{:keys [rects]} ((:locate port) (:target parsed) obs)]
                    (if (empty? rects)
                      (recur (inc turn) history {:status :target-not-found :target (:target parsed)} 0)
                      (let [ops (preview-ops obs (first rects) (:label parsed) (:shape parsed))
                            shown (show-overlay! port obs ops)]
                        (audit! port turn {:spejare/mode :read-only-annotate
                                           :spejare/refusal (when (not= :ok shown) shown)})
                        (if (not= :ok shown)
                          {:status :refused :refusal shown :steps turn}
                          (do
                            (emit! port {:event :guide :step turn :intent (:intent parsed) :ops ops})
                            (case (:status (wait-for-human-change! port obs (:guide-poll-ms prefs) (:guide-timeout-ms prefs)))
                              :changed (recur (inc turn) history {:status :user-acted} 0)
                              :steered (recur (inc turn) history {:status :user-steered} 0)
                              :paused (recur turn history {:status :pause-requested} 0)
                              :cancelled (do (clear-overlay! port)
                                             {:status :aborted :reason :cancelled :steps turn})
                              :timeout (do (clear-overlay! port)
                                           {:status :timeout :reason :no-user-activity :steps turn})))))))

                  (let [reason (if (= :propose (:type parsed))
                                 "guide mode is read-only; emit guide, ask, or done"
                                 (:reason parsed))]
                    (if (>= (inc invalid-turns) max-invalid-turns)
                      (do (clear-overlay! port)
                          {:status :refused :refusal :read-only-violation :reason reason :steps turn})
                      (recur turn history {:status :rejected :reason reason} (inc invalid-turns)))))))))))))
