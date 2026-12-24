(ns spejare.broker
  "The host broker: turns a prompt into proposals and runs only what
  spejare-gate allows. The world is a map of functions (a port), so the same
  code runs against segel and biogate or against a simulation:

    :observe!   -> an observation (spejare.segel/observation)
    :locate     prompt obs -> {:tier :rects}
    :annotate!  ops -> segel's answer
    :arm!       biogate's token -> segel's answer
    :disarm!    -> segel's answer
    :act!       {:window :hash} action -> :ok, :stale or :dropped (segel/act!)
    :approve!   rule payload -> {:ok bool :token hex :reason str}
    :now-ms     -> monotonic milliseconds
    :pause!     waits a moment for the screen to settle
    :audit!     n facts -> nil"
  (:require [clojure.string :as str]
            [spejare.gate :as gate]
            [spejare.local :as local]))

(def session-ttl-s 120)
(def ^:private settle-polls 40)
;; segel sends a chunk before it reads any device, so this many keys may still
;; arrive after the person grabs the keyboard.
(def ^:private type-chunk 16)
(def ^:private left-button 272)

(defn- clamp [lo x hi] (max lo (min x hi)))

(defn- label-text [s]
  (let [s (str/trim (str/replace (str s) #"\p{Cntrl}+" " "))]
    (not-empty (subs s 0 (min 80 (count s))))))

(defn mark
  "The segel annotation of KIND around RECT, on an output of OUT-W x OUT-H."
  [kind {:keys [x y w h label]} [out-w out-h]]
  (let [text (label-text label)
        half 20
        [x y w h] (if (and w h) [x y w h] [(- x half) (- y half) (* 2 half) (* 2 half)])
        ;; A window may hang over the edge; what is drawn is the part that shows.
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

;; ---------------------------------------------------------------- annotate

(defn- draw-decision
  "The gate's answer for one drawing action and every op it would draw."
  [kind ops output]
  (let [session (gate/enter-mode :read-only-annotate false)
        ;; Drawing is allowed on any frame; the zeroes only fill the request.
        action (gate/decide {:mode :read-only-annotate :kind kind :expected-hash "0" :current-hash "0"})]
    (or (some #(when (not= :ok %) %)
              (list* session action (map-indexed (fn [i op] (gate/decide-mark op output i)) ops)))
        :ok)))

(defn annotate!
  "Finds what PROMPT asks for and draws it. Read-only: it never calls :act!,
  :arm! or :approve!."
  [{:keys [observe! locate annotate! now-ms audit!]} prompt {:keys [dry-run]}]
  (let [t0 (now-ms)
        {:keys [output] :as obs} (observe!)
        {:keys [tier rects]} (locate prompt obs)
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
    (audit! 0 {:spejare/mode :read-only-annotate :spejare/tier tier
               :spejare/refusal (:refusal result) :spejare/step-ms (- (now-ms) t0)})
    (assoc result :tier tier)))

(defn clear!
  [{:keys [clear! audit!]}]
  (let [decision (draw-decision :clear-annotations [] [1 1])]
    (audit! 0 {:spejare/mode :read-only-annotate
               :spejare/refusal (when (not= :ok decision) decision)})
    (if (= :ok decision)
      (let [answer (clear!)]
        (if (:missing answer) {:status :unsupported :missing (:missing answer)} {:status :cleared}))
      {:status :refused :refusal decision})))

;; ---------------------------------------------------------------- control

(defn- refuse! [refusal & [reason]]
  (throw (ex-info (name refusal) {:refusal refusal :reason reason})))

(defn- preempted?
  "A seat that is not armed counts as taken back, whoever disarmed it."
  [{:keys [seat]}]
  (not (and (true? (:active seat)) (false? (:preempted seat)))))

(defn- window-at
  "The topmost element at X Y, or nil."
  [{:keys [elements]} [px py]]
  (last (filter (fn [{:keys [x y w h]}] (and (<= x px (+ x w -1)) (<= y py (+ y h -1)))) elements)))

(defn- focused [{:keys [elements]}] (some #(when (:focused %) %) elements))

(defn- same-window [obs {:keys [id]}] (when id (some #(when (= id (:id %)) %) (:elements obs))))

(defn- scope
  "What an action aimed at element E of OBS is checked against: E's window, so
  that nothing elsewhere on the screen makes it stale, or the whole frame when
  there is no E or segel cannot hash one window."
  [obs e]
  (if (:hash e) {:window (:window e) :hash (:hash e)} {:window nil :hash (:hash obs)}))

(defn- hash-now
  "The hash OBS has for what PLANNED covers. For a window that is gone it is
  the frame's, which is no window's, so the gate finds the plan stale."
  [obs {:keys [window]}]
  (or (when window (some #(when (= window (:window %)) (:hash %)) (:elements obs)))
      (:hash obs)))

(defn- settle
  "An observation in which the element AIM picks, or without one the frame, held
  still over one pause, or the last one seen: if it never settles, the gate's
  own check then refuses it."
  [{:keys [observe! pause!]} aim]
  (loop [obs (observe!) n settle-polls]
    (pause!)
    (let [next (observe!)
          still? (= (scope obs (aim obs)) (scope next (aim next)))]
      (if (or (preempted? next) still? (zero? n))
        next
        (recur next (dec n))))))

(def ^:private rule-of
  {:form-submit :cua.submit :payment-confirm :cua.payment :credential-inject :cua.credential})

(defn- attempt!
  "Runs one ACTION planned on PLANNED (scope), if the gate allows it on the
  screen as it is now. Throws the refusal otherwise."
  [{:keys [observe! act! approve! now-ms audit!]} {:keys [task deadline n]} planned {:keys [kind action label amount]}]
  (let [t0 (now-ms)
        ask (fn [cap]
              (let [now (observe!)
                    session (gate/enter-mode :assisted-control (< (now-ms) deadline))]
                (if (= :ok session)
                  (gate/decide {:mode :assisted-control :kind kind
                                :expected-hash (:hash planned) :current-hash (hash-now now planned)
                                :preempted (preempted? now) :valid-cap cap})
                  session)))
        first-answer (ask false)
        approval (when (and (= :approval-required first-answer) (rule-of kind) (< (now-ms) deadline))
                   (approve! (rule-of kind) {:task-id task :host "desktop" :action-label label
                                             :state-hash (:hash planned) :amount amount}))
        decision (if (:ok approval) (ask true) first-answer)
        i (swap! n inc)]
    (audit! i {:spejare/mode :assisted-control :spejare/kind kind
               :spejare/refusal (when (not= :ok decision) decision)
               :spejare/approved (:ok approval)
               :spejare/step-ms (- (now-ms) t0)})
    (when (not= :ok decision) (refuse! decision (:reason approval)))
    (case (act! planned action)
      :ok nil
      :stale (refuse! :stale-version)
      (refuse! (if (preempted? (observe!)) :human-preempted :executor-failed)))))

(defn- place [element] (select-keys element [:id :x :y :w :h]))

(defn- reach!
  "Moves the pointer onto TARGET and returns the scope of a click there."
  [{:keys [locate] :as port} session target]
  (let [start (settle port (constantly nil))
        {:keys [rects tier]} (locate target start)
        _ (when (not= 1 (count rects)) (refuse! :target-unclear (str (count rects) " places match: " target)))
        {:keys [x y w h]} (first rects)
        [out-w out-h] (:output start)
        tx (+ x (quot (or w 0) 2))
        ty (+ y (quot (or h 0) 2))
        under (window-at start [tx ty])]
    (when-not (and (< -1 tx out-w) (< -1 ty out-h)) (refuse! :invalid-action "the target is off the screen"))
    ((:audit! port) @(:n session) {:spejare/tier tier})
    (attempt! port session (scope start under) {:kind :pointer-move :action {:move [tx ty]}})
    (let [there (settle port #(same-window % under))
          now-under (window-at there [tx ty])]
      ;; Our own move may change the hash, so compare what the target was found by.
      (when (if under
              (not= (place under) (place now-under))
              (not= (map place (:elements start)) (map place (:elements there))))
        (refuse! :stale-version))
      (scope there now-under))))

(defn- type-scope
  "The scope of keys, which go to the focused window."
  [port]
  (let [obs (settle port focused)]
    (scope obs (focused obs))))

(defn- run-step! [port session {:keys [do target keys label kind amount]}]
  (case do
    :move (reach! port session target)
    :click (attempt! port session (reach! port session target)
                     {:kind kind :action {:click left-button} :label target :amount amount})
    :type (doseq [chunk (partition-all type-chunk keys)]
            (attempt! port session (type-scope port) {:kind :key-type :action {:keys chunk}}))
    :press (attempt! port session (type-scope port) {:kind kind :action {:keys keys} :label label})))

(defn control!
  "Runs STEPS (spejare.local/steps) as TASK, one approved session long. The
  first refusal ends it."
  [{:keys [observe! approve! arm! disarm! now-ms audit!] :as port} task steps]
  (let [n (atom 0)
        acted (atom 0)
        port (assoc port :act! (fn [planned action]
                                 (let [answer ((:act! port) planned action)]
                                   (when (= :ok answer) (swap! acted inc))
                                   answer)))
        finish (fn [m] (assoc m :actions @acted))
        obs (observe!)]
    (if-not (and (gate/hash-hex (:hash obs)) (:seat obs))
      (finish {:status :refused :refusal :unavailable
               :reason "this segel has no frame hash or agent seat, so control cannot be made safe"})
      ;; Counted from the question: a stall after the answer must not buy time.
      (let [deadline (+ (now-ms) (* 1000 session-ttl-s))
            approval (approve! :cua.live_control {:task-id task :ttl-s session-ttl-s})
            decision (gate/enter-mode :assisted-control (:ok approval))]
        (audit! 0 {:spejare/mode :assisted-control :spejare/approved (boolean (:ok approval))
                   :spejare/refusal (when (not= :ok decision) decision)})
        (if (not= :ok decision)
          (finish {:status :refused :refusal decision :reason (:reason approval)})
          (try
            (let [answer (arm! (:token approval))]
              (when (:missing answer) (refuse! :unavailable "this segel has no agent seat"))
              (when-let [why (:refused answer)] (refuse! :approval-required (str "segel: " why))))
            (doseq [s steps] (run-step! port {:task task :deadline deadline :n n} s))
            (finish {:status :done})
            (catch clojure.lang.ExceptionInfo e
              (if-let [r (:refusal (ex-data e))]
                (finish (cond-> {:status :refused :refusal r}
                          (:reason (ex-data e)) (assoc :reason (:reason (ex-data e)))))
                (throw e)))
            (finally (disarm!))))))))
