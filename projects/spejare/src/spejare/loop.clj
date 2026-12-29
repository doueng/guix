(ns spejare.loop
  "Autonomous Mode B2 Skydive Co-Pilot loop and Mode B0+ Tutor/Guide loop.
  Runs strictly against a pure port map so the exact same state machine runs
  against live segel/biogate/router or deterministic simulation tests."
  (:require [clojure.string :as str]
            [spejare.broker :as broker]
            [spejare.controls :as controls]
            [spejare.ctrl.protocol :as proto]
            [spejare.evidence :as evidence]
            [spejare.gate :as gate]
            [spejare.keys :as keys]
            [spejare.local :as local]
            [spejare.planner :as planner]
            [spejare.prefs :as prefs]))

(def session-ttl-s 120)
(def ^:private max-evidence-rejections 2)
(def ^:private max-invalid-turns 3)
(def ^:private button-codes {:left 272 :right 273 :middle 274})
(def ^:private submits-re #"(?i)\b(submit|send|publish|post|confirm|delete|remove|sign|apply|accept|revoke|transfer)\b")
(def ^:private pays-re #"(?i)\b(pay|payment|buy|purchase|checkout|order|subscribe|donate)\b")

(def ^:private rule-of
  {:form-submit :cua.submit
   :payment-confirm :cua.payment
   :credential-inject :cua.credential})

(defn- emit! [port ev]
  (when-let [f (:on-event! port)] (f ev)))

(defn- audit! [port n facts]
  (when-let [f (:audit! port)] (f n facts)))

(defn- speak! [port text]
  (when-let [f (:speak! port)] (f text)))

(defn- preempted? [{:keys [seat]}]
  (not (and (true? (:active seat)) (false? (:preempted seat)))))

(defn- focused [{:keys [elements]}]
  (some #(when (:focused %) %) elements))

(defn- state-hash-of [obs]
  (or (:state-hash obs) (:hash (focused obs)) (:hash obs)))

(defn- scope-of [obs e]
  (if (:hash e)
    {:window (:window e) :hash (:hash e)}
    {:window nil :hash (or (:hash obs) (:state-hash obs))}))

(defn- hash-now [obs {:keys [window]}]
  (or (when window (some #(when (= window (:window %)) (:hash %)) (:elements obs)))
      (:hash obs)
      (:state-hash obs)))

(defn- draw-decision [kind ops output]
  (let [session (gate/enter-mode :read-only-annotate false false)
        action (gate/decide-draw kind)]
    (or (some #(when (not= :ok %) %)
              (list* session action (map-indexed (fn [i op] (gate/decide-mark op output i)) ops)))
        :ok)))

(defn preview-ops
  "Builds aiming preview overlay ops: target ring/box + aiming arrow from
  cursor + optional callout label at top-left."
  [obs rect intent shape]
  (let [output (or (:output obs) [1600 1000])
        [out-w out-h] output
        main-mark (when rect (broker/mark (or shape :ring) (assoc rect :label intent) output))
        [cx cy] (:cursor obs)
        [tx ty] (when rect
                  [(+ (:x rect) (quot (or (:w rect) 0) 2))
                   (+ (:y rect) (quot (or (:h rect) 0) 2))])
        aim-arrow (when (and cx cy tx ty
                             (<= 0 cx (dec out-w)) (<= 0 cy (dec out-h))
                             (<= 0 tx (dec out-w)) (<= 0 ty (dec out-h))
                             (> (+ (abs (- tx cx)) (abs (- ty cy))) 24))
                    {:kind :arrow :x1 cx :y1 cy :x2 tx :y2 ty :color "#0d7680"})
        ops (vec (remove nil? [main-mark aim-arrow]))]
    ops))

(defn callout-op
  "Builds a non-blocking on-screen callout label for answers or status."
  [obs text]
  (let [[out-w out-h] (or (:output obs) [1600 1000])
        clean (some-> text str (str/replace #"\p{Cntrl}+" " ") str/trim not-empty)]
    (when (and clean (>= out-w 64) (>= out-h 64))
      [{:kind :label :x 24 :y 24 :label (subs clean 0 (min 80 (count clean))) :color "#0d7680"}])))

(defn show-overlay!
  "Gate-checks and draws OPS on segel. Returns :ok or refusal keyword."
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

(defn- classify-click-kind [target]
  (let [s (str target)]
    (cond
      (re-find pays-re s) :payment-confirm
      (re-find submits-re s) :form-submit
      :else :pointer-click)))

(defn- resolve-proposed-steps
  "Compiles a planner :propose turn into concrete broker/controller steps
  plus optional preview rect."
  [port obs {:keys [action dsl intent]}]
  (cond
    (and dsl (seq (:controls obs)))
    (let [res (controls/compile-dsl dsl (:controls obs)
                                    {:secret-resolver (:secret-resolver port)})]
      (if (:ok res)
        (let [first-id (some :control-id (:steps res))
              rect (some #(when (= first-id (:id %)) (:rect %)) (:controls obs))]
          {:ok true :steps (:steps res) :meta (:meta res) :preview-rect rect :intent intent})
        {:ok false :error :dsl-mismatch :detail (dissoc res :ok)}))

    action
    (let [{:keys [do target text chord dx dy from to button]} action]
      (case do
        :read
        {:ok true :steps [] :meta [{:op :read}] :intent intent}

        :window
        {:ok true :steps [] :meta [{:op :window :arg target}] :intent intent}

        :click
        (let [{:keys [rects]} ((:locate port) target obs)]
          (if (= 1 (count rects))
            (let [r (first rects)
                  btn (get button-codes (or button :left) 272)]
              {:ok true
               :preview-rect r
               :intent intent
               :steps [{:do :click :rect r :button btn :target target
                        :kind (classify-click-kind target)
                        :label (or intent target)}]})
            {:ok false :error :target-unclear :matches (count rects) :target target}))

        :move
        (let [{:keys [rects]} ((:locate port) target obs)]
          (if (= 1 (count rects))
            {:ok true :preview-rect (first rects) :intent intent
             :steps [{:do :move :rect (first rects) :kind :pointer-move :label (or intent target)}]}
            {:ok false :error :target-unclear :matches (count rects) :target target}))

        :scroll
        (let [r (when (not (str/blank? target))
                  (let [{:keys [rects]} ((:locate port) target obs)]
                    (when (= 1 (count rects)) (first rects))))]
          {:ok true :preview-rect r :intent intent
           :steps [{:do :scroll :rect r :dx (double (or dx 0.0)) :dy (double (or dy -120.0))
                    :kind :pointer-scroll :label (or intent "scroll")}]})

        :drag
        (if (and (= 2 (count from)) (= 2 (count to)))
          {:ok true
           :preview-rect {:x (first to) :y (second to) :w 24 :h 24}
           :intent intent
           :steps [{:do :drag :from from :to to
                    :button (get button-codes (or button :left) 272)
                    :kind :pointer-drag :label (or intent "drag")}]}
          {:ok false :error :invalid-action :reason "drag requires :from [x y] and :to [x y]"})

        :type
        (if-let [ks (keys/text (str text))]
          {:ok true :intent intent
           :steps [{:do :type :keys ks :kind :key-type :label (str "type " (pr-str text))}]}
          {:ok false :error :untypeable-text})

        :press
        (if-let [k (keys/chord (str chord))]
          {:ok true :intent intent
           :steps [{:do :press :keys [k]
                    :kind (if (keys/enter? k) :form-submit :key-chord)
                    :label (str "press " (str/lower-case (str chord)))}]}
          {:ok false :error :invalid-key-chord :chord chord})

        {:ok false :error :unsupported-action :do do}))

    :else
    {:ok false :error :empty-proposal}))

(defn- maybe-escalate
  [port obs on {:keys [kind label] :as step} approval-preset]
  (cond
    (rule-of kind) step
    (= :per-step approval-preset) (assoc step :kind :form-submit :escalated true)
    (and (:second-opinion port) (#{:pointer-click :pointer-scroll :pointer-drag :key-type :key-chord} kind))
    (if (= :ordinary ((:second-opinion port)
                      {:app (:class on) :window (:label on) :step label
                       :nearby (vec (take 8 (keep :label (remove #(= (:id on) (:id %)) (:elements obs)))))}))
      step
      (assoc step :kind :form-submit :escalated true))
    :else step))

(defn- execute-gate-action!
  "Runs one gated action against PORT using Z3 spejare-gate + biogate + atomic
  controller act!. Returns {:status :ok | :stale | :paused | :refused ...}."
  [port {:keys [task mode deadline cage-isolated step-n]} planned {:keys [kind action label amount escalated]}]
  (let [now-ms ((:now-ms port))
        t0 now-ms
        ask (fn [cap]
              (let [obs ((:observe! port))
                    valid-session? (or (= mode :caged-background) (< ((:now-ms port)) deadline))
                    sm (gate/enter-mode mode valid-session? (boolean cage-isolated))]
                (if (= :ok sm)
                  (gate/decide {:mode mode
                                :kind kind
                                :expected-hash (:hash planned)
                                :current-hash (hash-now obs planned)
                                :preempted (if (= mode :caged-background) false (preempted? obs))
                                :valid-cap cap})
                  sm)))
        first-d (ask false)
        approval (when (and (= :approval-required first-d) (rule-of kind)
                            (or (= mode :caged-background) (< ((:now-ms port)) deadline)))
                   ((:approve! port) (rule-of kind)
                    {:task-id task
                     :host (if (= mode :caged-background) "cage" "desktop")
                     :action-label (subs (str label) 0 (min 80 (count (str label))))
                     :state-hash (:hash planned)
                     :amount amount
                     :vault-entry (when (= :credential-inject kind) (or label "vault"))}))
        decision (if (:ok approval) (ask true) first-d)
        i (swap! step-n inc)]
    (audit! port i {:spejare/mode mode
                    :spejare/kind kind
                    :spejare/refusal (when (not= :ok decision) decision)
                    :spejare/approved (:ok approval)
                    :spejare/escalated escalated
                    :spejare/step-ms (- ((:now-ms port)) t0)})
    (cond
      (= :human-preempted decision) {:status :paused :refusal :human-preempted}
      (= :stale-version decision) {:status :stale :refusal :stale-version}
      (not= :ok decision) {:status :refused :refusal decision :reason (:reason approval)}
      :else
      (let [allow-rebase? (and (not (rule-of kind)) (not escalated) (:allow-rebase planned))
            ans ((:act! port) (cond-> planned (not allow-rebase?) (dissoc :allow-rebase)) action)]
        (case ans
          :ok {:status :ok}
          :stale {:status :stale :refusal :stale-version}
          (if (and (not= mode :caged-background) (preempted? ((:observe! port))))
            {:status :paused :refusal :human-preempted}
            {:status :refused :refusal :executor-failed}))))))

(defn- step->wire-action
  [obs {:keys [do rect target button dx dy from to keys kind label amount]}]
  (let [[out-w out-h] (or (:output obs) [1600 1000])]
    (case do
      :click
      (let [r (or rect (when-let [l (local/literal-rect target)] l))
            [tx ty] (when r [(+ (:x r) (quot (or (:w r) 0) 2))
                             (+ (:y r) (quot (or (:h r) 0) 2))])]
        (if (and tx ty (< -1 tx out-w) (< -1 ty out-h))
          {:ok true :on (local/window-at obs [tx ty])
           :action {:move [tx ty] :click (or button 272)}
           :target-rect (when-let [u (local/window-at obs [tx ty])]
                          {:x (max 0 (- tx (:x u) 8)) :y (max 0 (- ty (:y u) 8)) :w 16 :h 16})
           :kind kind :label label :amount amount}
          {:ok false :refusal :invalid-action :reason "click target off screen"}))

      :move
      (let [[tx ty] (when rect [(+ (:x rect) (quot (or (:w rect) 0) 2))
                                (+ (:y rect) (quot (or (:h rect) 0) 2))])]
        (if (and tx ty (< -1 tx out-w) (< -1 ty out-h))
          {:ok true :on (local/window-at obs [tx ty]) :action {:move [tx ty]}
           :kind :pointer-move :label label}
          {:ok false :refusal :invalid-action :reason "move target off screen"}))

      :scroll
      (let [[tx ty] (when rect [(+ (:x rect) (quot (or (:w rect) 0) 2))
                                (+ (:y rect) (quot (or (:h rect) 0) 2))])
            on (if (and tx ty) (local/window-at obs [tx ty]) (focused obs))]
        {:ok true :on on
         :action (cond-> {:scroll [dx dy]} (and tx ty) (assoc :move [tx ty]))
         :kind :pointer-scroll :label label})

      :drag
      (let [[fx fy] from [tx ty] to]
        (if (and (< -1 fx out-w) (< -1 fy out-h) (< -1 tx out-w) (< -1 ty out-h))
          {:ok true :on (local/window-at obs [fx fy])
           :action {:drag {:from [fx fy] :to [tx ty] :button (or button 272)}}
           :kind :pointer-drag :label label}
          {:ok false :refusal :invalid-action :reason "drag coordinates off screen"}))

      :type
      {:ok true :on (focused obs) :action {:keys keys} :kind (or kind :key-type) :label label}

      :press
      {:ok true :on (focused obs) :action {:keys keys} :kind (or kind :key-chord) :label label}

      {:ok false :refusal :invalid-action :reason (str "unknown step op " do)})))

(defn- planned-scope [obs on target-rect {:keys [kind escalated]}]
  (let [base (scope-of obs on)]
    (if (and (:hash on) (:damage-seq obs) (not (rule-of kind)) (not escalated))
      (cond-> (assoc base :since-seq (:damage-seq obs)
                     :win-rect (select-keys on [:x :y :w :h])
                     :allow-rebase true)
        target-rect (assoc :target-rect target-rect))
      base)))

(defn- arm-live!
  [port task]
  (let [deadline (+ ((:now-ms port)) (* 1000 session-ttl-s))
        approval ((:approve! port) :cua.live_control {:task-id task :ttl-s session-ttl-s})
        decision (gate/enter-mode :assisted-control (:ok approval) false)]
    (audit! port 0 {:spejare/mode :assisted-control
                    :spejare/approved (boolean (:ok approval))
                    :spejare/refusal (when (not= :ok decision) decision)})
    (if (not= :ok decision)
      {:ok false :refusal decision :reason (:reason approval)}
      (let [ans ((:arm! port) (:token approval))]
        (cond
          (:missing ans) {:ok false :refusal :unavailable :reason "segel has no agent seat"}
          (:refused ans) {:ok false :refusal :approval-required :reason (str "segel: " (:refused ans))}
          :else {:ok true :deadline deadline})))))

(defn drive!
  "Autonomous Mode B2 / Mode A co-pilot loop.
  Supports aiming previews, strict reconcile-on-stale (<= max-reconciles),
  pause-and-resume on human preemption, mid-flight voice/text steering,
  dry-run & per-step approval presets, and Z3 evidence-gated completion."
  [port {:keys [task goal mode cage-isolated prefs]}]
  (let [prefs (prefs/sanitize prefs)
        approval-preset (:approval prefs)
        dry-run? (= :dry-run approval-preset)
        eff-mode (cond
                   dry-run? :read-only-annotate
                   (= :guide approval-preset) :read-only-annotate
                   :else (or mode :assisted-control))
        preview-ms (prefs/effective-preview-ms prefs eff-mode)
        max-steps (:max-steps prefs)
        max-reconciles (:max-reconciles prefs)
        step-n (atom 0)
        init-obs (proto/mask-private ((:observe! port)))
        init-hash (state-hash-of init-obs)
        started-ms ((:now-ms port))]
    (if (and (= eff-mode :assisted-control)
             (not (and (gate/hash-hex (:hash init-obs)) (:seat init-obs))))
      {:status :refused :refusal :unavailable :actions 0
       :reason "this segel has no frame hash or agent seat, so control cannot be made safe"}
      (let [enter-res
            (case eff-mode
              :read-only-annotate {:ok true :deadline Long/MAX_VALUE}
              :caged-background
              (let [d (gate/enter-mode :caged-background false (boolean cage-isolated))]
                (if (= :ok d) {:ok true :deadline Long/MAX_VALUE} {:ok false :refusal d :reason "cage not isolated"}))
              :assisted-control (arm-live! port task))]
        (if-not (:ok enter-res)
          {:status :refused :refusal (:refusal enter-res) :reason (:reason enter-res) :actions 0}
          (try
            (loop [turn 1
                   deadline (:deadline enter-res)
                   history []
                   ledger {:actions 0 :observations 1 :initial-hash init-hash :started-ms started-ms}
                   last-outcome nil
                   reconciles 0
                   ev-rejects 0
                   invalid-turns 0
                   want-screenshot? false]
              (cond
                (and (:cancelled? port) ((:cancelled? port)))
                (do (emit! port {:event :aborted :step turn :reason :cancelled})
                    {:status :aborted :reason :cancelled :actions (:actions ledger) :steps (dec turn)})

                (> turn max-steps)
                (do (emit! port {:event :stopped :step turn :reason :max-steps})
                    {:status :stopped :reason :max-steps :actions (:actions ledger) :steps max-steps})

                :else
                (let [obs (proto/mask-private ((:observe! port)))
                      steering (when-let [drain! (:drain-steering! port)] (drain!))
                      ledger (update ledger :observations inc)]
                  (cond
                    ;; Handle human preemption via pause & resume instead of aborting!
                    (and (= eff-mode :assisted-control) (preempted? obs))
                    (do
                      (when-let [d! (:disarm! port)] (d!))
                      (emit! port {:event :paused :step turn :reason :human-preempted})
                      (if-let [wait! (:wait-resume! port)]
                        (let [res (wait!)]
                          (if (= :resume (:op res))
                            (let [rearm (arm-live! port task)]
                              (if (:ok rearm)
                                (do
                                  (emit! port {:event :resumed :step turn :note (:note res)})
                                  (recur turn (:deadline rearm) history ledger
                                         {:status :resumed-after-human :note (:note res)}
                                         0 ev-rejects invalid-turns false))
                                {:status :refused :refusal (:refusal rearm) :reason (:reason rearm)
                                 :actions (:actions ledger) :steps (dec turn)}))
                            {:status :aborted :reason (or (:reason res) :aborted-while-paused)
                             :actions (:actions ledger) :steps (dec turn)}))
                        {:status :paused :refusal :human-preempted :actions (:actions ledger) :steps (dec turn)}))

                    :else
                    (let [png (when (and want-screenshot? (:capture-png! port)
                                         (not (proto/private-visible? obs nil)))
                                ((:capture-png! port) obs))
                          turn-obs {:step turn
                                    :goal goal
                                    :mode (if dry-run? :dry-run :drive)
                                    :steering steering
                                    :state-hash (state-hash-of obs)
                                    :elements (:elements obs)
                                    :controls (:controls obs)
                                    :cursor (:cursor obs)
                                    :last-outcome last-outcome}
                          {:keys [system messages]} (planner/build-messages turn-obs prefs history)
                          plan-res ((:plan! port) {:system system
                                                   :messages messages
                                                   :png png
                                                   :private? (proto/private-visible? obs nil)
                                                   :cancel? (:cancelled? port)})]
                      (if-not (:ok plan-res)
                        (if (= :cancelled (:error plan-res))
                          {:status :aborted :reason :cancelled :actions (:actions ledger) :steps (dec turn)}
                          {:status :failed :error (:error plan-res) :reason (:reason plan-res)
                           :actions (:actions ledger) :steps (dec turn)})
                        (let [parsed (planner/parse-turn (:text plan-res))
                              next-hist (conj history
                                              {:role "user" :content (planner/format-observation turn-obs)}
                                              {:role "assistant" :content (:text plan-res)})]
                          (case (:type parsed)
                            :invalid
                            (if (>= (inc invalid-turns) max-invalid-turns)
                              {:status :failed :error :invalid-planner-output :reason (:reason parsed)
                               :actions (:actions ledger) :steps (dec turn)}
                              (recur turn deadline next-hist ledger
                                     {:status :invalid-turn :reason (:reason parsed)}
                                     reconciles ev-rejects (inc invalid-turns) false))

                            :ask
                            (do
                              (show-overlay! port obs (callout-op obs (:question parsed)))
                              (emit! port {:event :ask :step turn :question (:question parsed)})
                              (speak! port (:question parsed))
                              (if-let [wait-ans! (:wait-answer! port)]
                                (let [ans (wait-ans! (:question parsed))]
                                  (if (:cancelled ans)
                                    {:status :aborted :reason :cancelled :actions (:actions ledger) :steps (dec turn)}
                                    (recur (inc turn) deadline next-hist ledger
                                           {:status :user-answered :answer (:text ans)}
                                           0 ev-rejects 0 false)))
                                {:status :asking :question (:question parsed)
                                 :actions (:actions ledger) :steps (dec turn)}))

                            :done
                            (let [after-png (when (and (= :visual (get-in parsed [:evidence :kind]))
                                                       (:capture-png! port)
                                                       (not (proto/private-visible? obs nil)))
                                              ((:capture-png! port) obs))
                                  ledger2 (cond-> ledger after-png (assoc :after-png after-png))
                                  verdict (evidence/judge-done port ledger2 obs (:evidence parsed))]
                              (if (:ok verdict)
                                (do
                                  (show-overlay! port obs (callout-op obs (:answer parsed)))
                                  (emit! port {:event :done :step turn :answer (:answer parsed)
                                               :evidence (:evidence verdict)})
                                  (speak! port (:answer parsed))
                                  {:status :done :answer (:answer parsed) :evidence (:evidence verdict)
                                   :actions (:actions ledger2) :steps turn})
                                (if (>= (inc ev-rejects) max-evidence-rejections)
                                  {:status :refused :refusal :evidence-missing
                                   :reason (get-in verdict [:evidence :reason])
                                   :actions (:actions ledger2) :steps turn}
                                  (do
                                    (emit! port {:event :evidence-rejected :step turn
                                                 :reason (get-in verdict [:evidence :reason])})
                                    (recur (inc turn) deadline next-hist ledger2
                                           {:status :evidence-missing
                                            :reason (get-in verdict [:evidence :reason])}
                                           0 (inc ev-rejects) 0 false)))))

                            :propose
                            (let [compiled (resolve-proposed-steps port obs parsed)]
                              (cond
                                (not (:ok compiled))
                                (if (< reconciles max-reconciles)
                                  (recur turn deadline next-hist ledger
                                         {:status :reconcile :error (:error compiled) :detail (:detail compiled)}
                                         (inc reconciles) ev-rejects 0 false)
                                  {:status :refused :refusal :target-unclear
                                   :reason (pr-str (dissoc compiled :ok))
                                   :actions (:actions ledger) :steps (dec turn)})

                                ;; Meta-only steps (read / window)
                                (and (empty? (:steps compiled)) (seq (:meta compiled)))
                                (let [m (first (:meta compiled))]
                                  (case (:op m)
                                    :read
                                    (recur (inc turn) deadline next-hist ledger
                                           {:status :read-requested} 0 ev-rejects 0 true)

                                    :window
                                    (let [hit (when-let [fw! (:focus-window! port)] (fw! (:arg m)))]
                                      (emit! port {:event :window :step turn :query (:arg m) :matched (boolean hit)})
                                      (recur (inc turn) deadline next-hist ledger
                                             {:status (if hit :window-focused :window-not-found) :query (:arg m)}
                                             0 ev-rejects 0 false))

                                    (recur (inc turn) deadline next-hist ledger
                                           {:status :noop :meta m} 0 ev-rejects 0 false)))

                                ;; Dry-run: preview only, never execute
                                dry-run?
                                (let [ops (preview-ops obs (:preview-rect compiled) (:intent compiled) :ring)]
                                  (show-overlay! port obs ops)
                                  (emit! port {:event :dry-run-preview :step turn :intent (:intent compiled) :ops ops})
                                  (recur (inc turn) deadline next-hist ledger
                                         {:status :dry-run-ok :intent (:intent compiled)} 0 ev-rejects 0 false))

                                ;; Live / Caged execution with preview overlay + strict reconcile
                                :else
                                (let [ops (preview-ops obs (:preview-rect compiled) (:intent compiled) :ring)
                                      before-png (when (and (= :visual (get-in parsed [:expect :kind]))
                                                            (:capture-png! port)
                                                            (not (proto/private-visible? obs nil)))
                                                   ((:capture-png! port) obs))]
                                  (when (seq ops)
                                    (show-overlay! port obs ops)
                                    (emit! port {:event :preview :step turn :intent (:intent compiled) :ops ops})
                                    (when (and (pos? preview-ms) (:sleep! port))
                                      ((:sleep! port) preview-ms)))
                                  (let [exec-result
                                        (loop [[s & more] (:steps compiled)
                                               done-here 0]
                                          (if-not s
                                            {:status :ok :done done-here}
                                            (let [cur-obs (if (zero? done-here) obs (proto/mask-private ((:observe! port))))
                                                  wire (step->wire-action cur-obs s)]
                                              (if-not (:ok wire)
                                                {:status :refused :refusal (:refusal wire) :reason (:reason wire) :done done-here}
                                                (let [vetted (maybe-escalate port cur-obs (:on wire) wire approval-preset)
                                                      planned (planned-scope cur-obs (:on wire) (:target-rect wire) vetted)
                                                      r (execute-gate-action! port {:task task :mode eff-mode
                                                                                    :deadline deadline
                                                                                    :cage-isolated cage-isolated
                                                                                    :step-n step-n}
                                                                              planned vetted)]
                                                  (if (= :ok (:status r))
                                                    (recur more (inc done-here))
                                                    (assoc r :done done-here)))))))]
                                    (let [ledger2 (-> ledger
                                                      (update :actions + (:done exec-result 0))
                                                      (cond-> before-png (assoc :before-png before-png)))]
                                      (case (:status exec-result)
                                        :ok
                                        (do
                                          (emit! port {:event :acted :step turn :intent (:intent compiled)
                                                       :actions (:done exec-result) :reconciles reconciles})
                                          (recur (inc turn) deadline next-hist ledger2
                                                 {:status :ok :intent (:intent compiled)}
                                                 0 ev-rejects 0 false))

                                        :stale
                                        (if (< reconciles max-reconciles)
                                          (do
                                            (emit! port {:event :reconcile :step turn :attempt (inc reconciles)
                                                         :reason :stale-version})
                                            (recur turn deadline next-hist ledger2
                                                   {:status :stale-reconcile :attempt (inc reconciles)}
                                                   (inc reconciles) ev-rejects 0 false))
                                          {:status :refused :refusal :stale-version
                                           :reason "screen kept changing past max-reconciles"
                                           :actions (:actions ledger2) :steps turn})

                                        :paused
                                        (recur turn deadline next-hist ledger2
                                               {:status :paused-by-human} reconciles ev-rejects 0 false)

                                        {:status :refused :refusal (:refusal exec-result)
                                         :reason (:reason exec-result)
                                         :actions (:actions ledger2) :steps turn}))))))))))))))
            (finally
              (when (= eff-mode :assisted-control)
                (when-let [d! (:disarm! port)] (d!))))))))))

(defn- wait-for-human-change!
  "Watches segel observations until damage-seq or state-hash changes, or
  steering/cancel arrives, or timeout elapses. Read-only."
  [port base-obs poll-ms timeout-ms]
  (let [t0 ((:now-ms port))
        base-hash (state-hash-of base-obs)
        base-seq (:damage-seq base-obs)]
    (loop []
      (cond
        (and (:cancelled? port) ((:cancelled? port)))
        {:status :cancelled}

        (and (:has-steering? port) ((:has-steering? port)))
        {:status :steered}

        (>= (- ((:now-ms port)) t0) timeout-ms)
        {:status :timeout}

        :else
        (do
          (when-let [sl! (:sleep! port)] (sl! poll-ms))
          (let [now-obs (proto/mask-private ((:observe! port)))
                changed? (or (and base-hash (not= base-hash (state-hash-of now-obs)))
                             (and base-seq (:damage-seq now-obs) (not= base-seq (:damage-seq now-obs))))]
            (if changed?
              {:status :changed :obs now-obs}
              (recur))))))))

(defn guide!
  "Interactive Tutor / Guide Mode (Mode B0+): strictly read-only. Draws step-by-step
  highlights and waits for the human to perform each step (detected via segel
  damage-seq / state-hash change), advancing automatically with zero input injection."
  [port {:keys [goal prefs]}]
  (let [prefs (prefs/sanitize prefs)
        max-steps (:max-steps prefs)
        poll-ms (:guide-poll-ms prefs)
        timeout-ms (:guide-timeout-ms prefs)
        d0 (gate/enter-mode :read-only-annotate false false)]
    (if (not= :ok d0)
      {:status :refused :refusal d0 :steps 0}
      (try
        (loop [turn 1
               history []
               last-outcome nil
               invalid-turns 0]
          (cond
            (and (:cancelled? port) ((:cancelled? port)))
            (do (clear-overlay! port)
                {:status :aborted :reason :cancelled :steps (dec turn)})

            (> turn max-steps)
            (do (clear-overlay! port)
                {:status :stopped :reason :max-steps :steps max-steps})

            :else
            (let [obs (proto/mask-private ((:observe! port)))
                  steering (when-let [drain! (:drain-steering! port)] (drain!))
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
                  plan-res ((:plan! port) {:system system
                                           :messages messages
                                           :private? (proto/private-visible? obs nil)
                                           :cancel? (:cancelled? port)})]
              (if-not (:ok plan-res)
                (do (clear-overlay! port)
                    {:status (if (= :cancelled (:error plan-res)) :aborted :failed)
                     :error (:error plan-res) :reason (:reason plan-res) :steps (dec turn)})
                (let [parsed (planner/parse-turn (:text plan-res))
                      next-hist (conj history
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
                      {:status :asking :question (:question parsed) :steps turn})

                    :guide
                    (let [{:keys [rects]} ((:locate port) (:target parsed) obs)]
                      (if (empty? rects)
                        (recur (inc turn) next-hist
                               {:status :target-not-found :target (:target parsed)} 0)
                        (let [ops (preview-ops obs (first rects) (:label parsed) (:shape parsed))
                              shown (show-overlay! port obs ops)]
                          (audit! port turn {:spejare/mode :read-only-annotate
                                             :spejare/refusal (when (not= :ok shown) shown)})
                          (if (not= :ok shown)
                            {:status :refused :refusal shown :steps turn}
                            (do
                              (emit! port {:event :guide :step turn :intent (:intent parsed) :ops ops})
                              (let [w (wait-for-human-change! port obs poll-ms timeout-ms)]
                                (case (:status w)
                                  :changed (recur (inc turn) next-hist {:status :user-acted} 0)
                                  :steered (recur (inc turn) next-hist {:status :user-steered} 0)
                                  :cancelled (do (clear-overlay! port)
                                                 {:status :aborted :reason :cancelled :steps turn})
                                  :timeout (do (clear-overlay! port)
                                               {:status :timeout :reason :no-user-activity :steps turn}))))))))

                    ;; Reject any mutating :propose or invalid turn in guide mode!
                    (let [reason (if (= :propose (:type parsed))
                                   "guide mode is read-only; emit guide, ask, or done"
                                   (:reason parsed))]
                      (if (>= (inc invalid-turns) max-invalid-turns)
                        (do (clear-overlay! port)
                            {:status :refused :refusal :read-only-violation :reason reason :steps turn})
                        (recur turn next-hist {:status :rejected :reason reason} (inc invalid-turns))))))))))
        (finally nil)))))
