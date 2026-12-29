(ns spejare.broker
  "The host broker: the only code that sends input. Every front end, the
  command line, the planner of `do` and the MCP server, hands it steps as
  data, and it runs only what spejare-gate allows. The world is a map of
  functions (a port), so the same code runs against segel and biogate or
  against a simulation:

    :observe!   -> an observation (spejare.segel/observation)
    :locate     prompt obs -> {:tier :rects}
    :annotate!  ops -> segel's answer
    :arm!       biogate's token -> segel's answer
    :disarm!    -> segel's answer
    :act!       {:window :hash} action -> :ok, :stale or :dropped (segel/act!)
    :approve!   rule payload -> {:ok bool :token hex :reason str}
    :second-opinion  optional: {:app :window :step :nearby} -> :ordinary, or
                anything else to have an ordinary step approved first
    :now-ms     -> monotonic milliseconds
    :pause!     waits a moment for the screen to settle
    :audit!     n facts -> nil"
  (:require [clojure.string :as str]
            [spejare.apps :as apps]
            [spejare.gate :as gate]
            [spejare.local :as local]
            [spejare.risk :as risk]))

(def session-ttl-s 120)
(def ^:private settle-polls 40)
(def ^:private type-chunk 16)
(def ^:private left-button 272)

(defn- clamp [lo x hi] (max lo (min x hi)))

(defn- label-text [s]
  (let [s (str/trim (str/replace (str s) #"\p{Cntrl}+" " "))]
    (not-empty (subs s 0 (min 80 (count s))))))

(defn mark
  [kind {:keys [x y w h label]} [out-w out-h]]
  (let [text (label-text label)
        half 20
        [x y w h] (if (and w h) [x y w h] [(- x half) (- y half) (* 2 half) (* 2 half)])
        x1 (max 0 x)
        y1 (max 0 y)
        w (- (min out-w (+ x w)) x1)
        h (- (min out-h (+ y h)) y1)
        cx (+ x1 (quot w 2))
        cy (+ y1 (quot h 2))]
    (cond-> (case kind
              :ring {:kind :ring :x cx :y cy :r (clamp 1 (quot (max w h) 2) out-w)}
              :box {:kind :box :x x1 :y y1 :w w :h h}
              :arrow {:kind :arrow
                      :x1 (if (>= cx 120) (- cx 120) (min (dec out-w) (+ cx 120)))
                      :y1 (if (>= cy 120) (- cy 120) (min (dec out-h) (+ cy 120)))
                      :x2 cx :y2 cy}
              :label {:kind :label :x x1 :y y1})
      text (assoc :label text))))

(defn- draw-decision
  [kind ops output]
  (let [session (gate/enter-mode :read-only-annotate false)
        action (gate/decide-draw kind)]
    (or (some #(when (not= :ok %) %)
              (list* session action (map-indexed (fn [i op] (gate/decide-mark op output i)) ops)))
        :ok)))

(defn annotate!
  "Finds what PROMPT asks for and draws it. Read-only: it never calls :act!,
  :arm! or :approve!."
  [{:keys [observe! locate annotate! now-ms audit!]} prompt {:keys [dry-run]}]
  (let [t0 (now-ms)
        {:keys [output] :as obs} (observe!)
        {:keys [tier rects ocr-ms]} (locate prompt obs)
        ops (mapv #(mark (local/shape-of prompt) % output) rects)
        decision (draw-decision :annotate ops output)
        result (cond
                 (empty? ops) {:status :nothing-found}
                 (not= :ok decision) {:status :refused :refusal decision}
                 dry-run {:status :dry-run :ops ops}
                 :else (let [answer (annotate! ops)]
                         (if (:missing answer)
                           {:status :unsupported :missing (:missing answer) :ops ops}
                           {:status :drawn :ops ops})))]
    (audit! 0 (cond-> {:spejare/mode :read-only-annotate :spejare/tier tier
                       :spejare/refusal (:refusal result) :spejare/step-ms (- (now-ms) t0)}
                (some? ocr-ms) (assoc :spejare/ocr-ms ocr-ms)))
    (cond-> (assoc result :tier tier)
      (some? ocr-ms) (assoc :ocr-ms ocr-ms))))

(defn clear!
  [{:keys [clear! audit!]}]
  (let [decision (draw-decision :clear-annotations [] [1 1])]
    (audit! 0 {:spejare/mode :read-only-annotate
               :spejare/refusal (when (not= :ok decision) decision)})
    (if (= :ok decision)
      (let [answer (clear!)]
        (if (:missing answer) {:status :unsupported :missing (:missing answer)} {:status :cleared}))
      {:status :refused :refusal decision})))

(defn- refuse! [refusal & [reason extra]]
  (throw (ex-info (name refusal) (merge {:refusal refusal :reason reason} extra))))

(defn- preempted?
  [{:keys [seat]}]
  (not (and (true? (:active seat)) (false? (:preempted seat)))))

(defn- focused [{:keys [elements]}] (some #(when (:focused %) %) elements))

(defn- same-window [obs {:keys [id]}] (when id (some #(when (= id (:id %)) %) (:elements obs))))

(defn- scope
  [obs e]
  (if (:hash e) {:window (:window e) :hash (:hash e)} {:window nil :hash (:hash obs)}))

(defn aim-point
  "Where a rect is clicked: its :at, else its middle."
  [{:keys [x y w h at]}]
  (or at [(+ x (quot (or w 0) 2)) (+ y (quot (or h 0) 2))]))

(defn seen
  "What RECT was found under on OBS: the window at its aim and that window's
  hash. A step that carries it with its :rect runs only while the same window
  still shows the same thing there."
  [obs rect]
  (scope obs (local/window-at obs (aim-point rect))))

(defn- hash-now
  [obs {:keys [window]}]
  (or (when window (some #(when (= window (:window %)) (:hash %)) (:elements obs)))
      (:hash obs)))

(defn- settle
  [{:keys [observe! pause!]} aim]
  (loop [obs (observe!) n settle-polls]
    (pause!)
    (let [next (observe!)
          still? (= (scope obs (aim obs)) (scope next (aim next)))]
      (if (or (preempted? next) still? (zero? n))
        next
        (recur next (dec n))))))

(def ^:private vetted-kinds #{:pointer-click :pointer-scroll :pointer-drag :key-type :key-chord})

(defn- vet
  "STEP, or STEP as a submit when it needs an approval of its own after all:
  the session asks for one at every step, or the second opinion does not call
  it ordinary. A step that already commits, and a pointer that only moves,
  stay as they are."
  [{:keys [second-opinion]} {:keys [every-step]} obs on {:keys [kind label] :as step}]
  (cond
    (not (vetted-kinds kind)) step
    every-step (assoc step :kind :form-submit :escalated true)
    (and second-opinion
         (let [obs (apps/mask-all obs)
               on (when on (apps/mask on))]
           (not= :ordinary (second-opinion {:app (:class on) :window (:label on)
                                            :step (if (= :pointer-click kind) (str "click " label) label)
                                            :nearby (vec (take 8 (keep :label (remove #(= (:id on) (:id %)) (:elements obs)))))}))))
    (assoc step :kind :form-submit :escalated true)
    :else step))

(defn- clip
  [label]
  (let [label (str label)]
    (if (< 80 (count label)) (str (subs label 0 79) "…") label)))

(defn- rebase-context
  [obs on target-rect {:keys [kind escalated]}]
  (when (and (:hash on) (:damage-seq obs) (not (risk/rule-of kind)) (not escalated))
    (cond-> {:since-seq (:damage-seq obs)
             :win-rect (select-keys on [:x :y :w :h])
             :allow-rebase true}
      target-rect (assoc :target-rect target-rect))))

(defn- attempt!
  [{:keys [observe! act! approve! now-ms audit!]} {:keys [task deadline n]} planned {:keys [kind action label amount escalated] :as step}]
  (let [t0 (now-ms)
        rule (risk/rule-of kind)
        ask (fn [cap]
              (let [now (observe!)
                    live? (< (now-ms) deadline)
                    session (gate/enter-mode :assisted-control live?)]
                (if (= :ok session)
                  [(gate/decide {:mode :assisted-control :kind kind
                                 :expected-hash (:hash planned) :current-hash (hash-now now planned)
                                 :preempted (preempted? now) :valid-cap cap})
                   false]
                  [session (not live?)])))
        [first-answer first-expired?] (ask false)
        needs-approval? (and (= :approval-required first-answer) rule (not first-expired?))
        live-to-ask? (when needs-approval? (< (now-ms) deadline))
        approval (when live-to-ask?
                   (approve! rule {:task-id task :host "desktop" :action-label (clip label)
                                   :state-hash (:hash planned) :amount amount
                                   :vault-entry (when (= :credential-inject kind) (clip label))}))
        [decision expired?] (cond
                              (:ok approval) (ask true)
                              (and needs-approval? (not live-to-ask?)) [:approval-required true]
                              :else [first-answer first-expired?])
        i (swap! n inc)]
    (audit! i {:spejare/mode :assisted-control :spejare/kind kind
               :spejare/refusal (when (not= :ok decision) decision)
               :spejare/approved (:ok approval)
               :spejare/escalated escalated
               :spejare/step-ms (- (now-ms) t0)})
    (when (not= :ok decision)
      (refuse! decision (:reason approval) (when expired? {:expired true})))
    (case (act! (cond-> planned (or rule escalated) (dissoc :allow-rebase)) action)
      :ok nil
      :stale (refuse! :stale-version)
      (refuse! (if (preempted? (observe!)) :human-preempted :executor-failed)))))

(defn- place [element] (select-keys element [:id :x :y :w :h]))

(defn- reach!
  "Moves the pointer to what STEP aims at, its :target as the tiers find it or
  the :rect it brings, and answers what is there once the pointer has
  arrived. A :rect comes with :seen, and is refused when its window no longer
  shows what it was found on."
  [{:keys [locate] :as port} session {:keys [target rect] was :seen}]
  (let [start (settle port (constantly nil))
        {:keys [rects tier ocr-ms]} (if rect {:rects [rect] :tier :given} (locate target start))
        _ (when (not= 1 (count rects)) (refuse! :target-unclear (str (count rects) " places match: " target)))
        [out-w out-h] (:output start)
        [tx ty] (aim-point (first rects))
        _ (when-not (and (integer? tx) (integer? ty) (< -1 tx out-w) (< -1 ty out-h))
            (refuse! :invalid-action "the target is off the screen"))
        under (local/window-at start [tx ty])
        _ (when (and rect (not= ::direct was) (not= was (scope start under)))
            (refuse! :stale-version "the screen changed since the target was found"))
        target-rect (when under
                      {:x (max 0 (- tx (:x under) 8))
                       :y (max 0 (- ty (:y under) 8))
                       :w 16 :h 16})
        move-step {:kind :pointer-move :action {:move [tx ty]}}]
    ((:audit! port) @(:n session) (cond-> {:spejare/tier tier}
                                    (some? ocr-ms) (assoc :spejare/ocr-ms ocr-ms)))
    (attempt! port session (merge (scope start under) (rebase-context start under target-rect move-step)) move-step)
    (let [there (settle port #(same-window % under))
          now-under (local/window-at there [tx ty])]
      (when (if under
              (not= (place under) (place now-under))
              (not= (map place (:elements start)) (map place (:elements there))))
        (refuse! :stale-version))
      {:obs there :on now-under :scope (scope there now-under) :target-rect target-rect})))

(defn- key-aim
  [port]
  (let [obs (settle port focused)
        on (focused obs)]
    {:obs obs :on on :scope (scope obs on)}))

(defn- pointer-aim
  [port]
  (let [under #(when-let [at (:cursor %)] (local/window-at % at))
        obs (settle port under)
        on (under obs)]
    {:obs obs :on on :scope (scope obs on)}))

(defn- type!
  [port session keys label & [kind]]
  (let [step-kind (or kind :key-type)
        whole? (or (= :credential-inject step-kind) (:every-step session))
        chunks (if whole? [keys] (partition-all type-chunk keys))]
    (reduce (fn [vetted chunk]
              (let [{:keys [obs on scope]} (key-aim port)
                    step {:kind step-kind :action {:keys chunk} :label label}]
                (attempt! port session scope
                          (if (and vetted (= vetted (:id on))) step (vet port session obs on step)))
                (:id on)))
            nil chunks)))

(def ^:private buttons #{272 273 274})

(defn- point? [p] (and (vector? p) (= 2 (count p)) (every? integer? p)))

(defn- run-step! [port session {:keys [do target rect keys label kind amount button dx dy from to] :as step}]
  (let [go! (fn [{:keys [obs on scope target-rect]} step]
              (let [vetted (vet port session obs on step)]
                (attempt! port session (merge scope (rebase-context obs on target-rect vetted)) vetted)))
        button (or button left-button)]
    (when-not (buttons button) (refuse! :invalid-action "no such pointer button"))
    (case do
      :move (reach! port session step)
      :click (go! (reach! port session step)
                  {:kind (or kind :pointer-click) :action {:click button} :label (or label target) :amount amount})
      :scroll (do
                (when-not (and (number? dx) (number? dy)) (refuse! :invalid-action "scroll takes two numbers"))
                (go! (if (or target rect) (reach! port session step) (pointer-aim port))
                     {:kind (or kind :pointer-scroll) :action {:scroll [(double dx) (double dy)]} :label (or label "scroll")}))
      :drag (do
              (when-not (and (point? from) (point? to)) (refuse! :invalid-action "drag takes two points"))
              (let [{:keys [obs] :as there} (reach! port session (assoc step
                                                                        :rect {:x (first from) :y (second from)}
                                                                        :seen (or (:seen step) ::direct)))
                    [out-w out-h] (:output obs)]
                (when-not (and (< -1 (first to) out-w) (< -1 (second to) out-h))
                  (refuse! :invalid-action "the drag ends off the screen"))
                (go! there {:kind (or kind :pointer-drag) :action {:drag {:from from :to to :button button}} :label (or label "drag")})))
      :type (type! port session keys label kind)
      :press (go! (key-aim port) {:kind (or kind :key-chord) :action {:keys keys} :label label})
      (refuse! :invalid-action (str "no such step: " do)))))

(defn open!
  "Asks for one live session for TASK: biogate's approval, then segel's agent
  seat armed with its token. {:ok true :session s}, or {:ok false :refusal
  :reason}. OPTS: :every-step, so that each step asks for an approval of its
  own; :resume, an earlier session whose counts go on."
  [{:keys [observe! approve! arm! disarm! now-ms audit!]} task {:keys [every-step resume]}]
  (let [obs (observe!)]
    (if-not (and (gate/hash-hex (:hash obs)) (:seat obs))
      {:ok false :refusal :unavailable
       :reason "this segel has no frame hash or agent seat, so control cannot be made safe"}
      (let [deadline (+ (now-ms) (* 1000 session-ttl-s))
            approval (approve! :cua.live_control {:task-id task :ttl-s session-ttl-s})
            decision (gate/enter-mode :assisted-control (:ok approval))]
        (audit! 0 {:spejare/mode :assisted-control :spejare/approved (boolean (:ok approval))
                   :spejare/refusal (when (not= :ok decision) decision)})
        (if (not= :ok decision)
          {:ok false :refusal decision :reason (:reason approval)}
          (let [answer (arm! (:token approval))
                refused (cond (:missing answer) [:unavailable "this segel has no agent seat"]
                              (:refused answer) [:approval-required (str "segel: " (:refused answer))])]
            (if-let [[refusal reason] refused]
              (do (disarm!) {:ok false :refusal refusal :reason reason})
              {:ok true
               :session {:task task :deadline deadline :every-step (boolean every-step)
                         :n (or (:n resume) (atom 0))
                         :acted (or (:acted resume) (atom 0))}})))))))

(defn step!
  "Runs one STEP of SESSION: {:ok true}, or {:ok false :refusal :reason} at
  the first thing that holds it back. A step is {:do :click|:move|:scroll
  :target} or the same with :rect and :seen, {:do :drag :from :to}, {:do :type
  :keys} or {:do :press :keys}, with :kind, :label, :amount and :button."
  [port {:keys [acted] :as session} step]
  (let [port (update port :act! (fn [act!]
                                  (fn [planned action]
                                    (let [answer (act! planned action)]
                                      (when (= :ok answer) (swap! acted inc))
                                      answer))))]
    (try
      (run-step! port session step)
      {:ok true}
      (catch clojure.lang.ExceptionInfo e
        (if-let [r (:refusal (ex-data e))]
          (cond-> {:ok false :refusal r}
            (:reason (ex-data e)) (assoc :reason (:reason (ex-data e)))
            (:expired (ex-data e)) (assoc :expired true))
          (throw e))))))

(defn close!
  "Ends SESSION: the agent seat is disarmed."
  [{:keys [disarm!]} _session]
  (disarm!))

(defn control!
  "Runs STEPS (spejare.local/steps) as TASK, one approved session long. The
  first refusal ends it."
  [port task steps]
  (let [{:keys [ok session refusal reason]} (open! port task {})]
    (if-not ok
      {:status :refused :refusal refusal :reason reason :actions 0}
      (try
        (when-let [warm! (:warm-batch! port)]
          (let [targets (vec (keep :target steps))]
            (when (>= (count targets) 2)
              (warm! targets (settle port (constantly nil))))))
        (loop [[s & more] steps]
          (if-not s
            {:status :done :actions @(:acted session)}
            (let [r (step! port session s)]
              (if (:ok r)
                (recur more)
                (-> (dissoc r :ok :expired) (assoc :status :refused :actions @(:acted session)))))))
        (finally (close! port session))))))
