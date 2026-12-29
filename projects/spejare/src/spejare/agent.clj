(ns spejare.agent
  "What stands between an agent and the broker. A step that the person did not
  type or say, the planner's in `do` or a tool call over MCP, is admitted here
  first: the windows it touches are held to spejare.apps/policy, and the port
  it then runs on checks them again at the moment of each input."
  (:require [spejare.apps :as apps]
            [spejare.broker :as broker]
            [spejare.local :as local]
            [spejare.risk :as risk]))

(def ^:private chunk 16)
(def ^:private frame-tries 5)

(defn- focused [{:keys [elements]}] (some #(when (:focused %) %) elements))

(defn escalate
  "STEP as steps that each ask for an approval of their own. Text is typed in
  pieces, so that every piece is shown before it is typed."
  [{:keys [do kind text label] :as step}]
  (if (and (= :type do) (not (risk/commits? kind)))
    (let [parts (partition-all chunk (map vector (:keys step) (or text (repeat nil))))]
      (map-indexed (fn [i part]
                     {:do :press :keys (mapv first part) :kind :form-submit
                      :label (if text
                               (str "type \"" (apply str (map second part)) "\"")
                               (str label " (" (inc i) "/" (count parts) ")"))})
                   parts))
    [(cond-> step (not (risk/commits? kind)) (assoc :kind :form-submit))]))

(defn- action-windows
  "The windows ACTION lands in on OBS."
  [obs action]
  (cond
    (:keys action) [(focused obs)]
    (:drag action) (let [{:keys [from to]} (:drag action)]
                     [(when from (local/window-at obs from))
                      (when to (local/window-at obs to))])
    :else (let [at (or (:move action) (:cursor obs))]
            [(when at (local/window-at obs at))])))

(defn guard
  "PORT for an agent's steps. Each input is checked against the policy of the
  window it lands in, as that window is at that moment, and is bound to the
  whole frame. CONFIRMED is the editor the person is asked about at each
  step, or nil."
  [{:keys [observe! act! approve!] :as port} confirmed]
  (assoc port
         :approve! (fn [rule payload]
                     (approve! rule (cond-> payload (and confirmed (:host payload)) (assoc :host confirmed))))
         :act! (fn [{:keys [window hash]} action]
                 (loop [tries frame-tries]
                   (let [obs (observe!)
                         now (if window
                               (some #(when (= window (:window %)) (:hash %)) (:elements obs))
                               (:hash obs))
                         wins (action-windows obs action)
                         {:keys [verdict refusal reason]} (apps/policy wins)
                         move-only? (and (:move action) (= 1 (count action)))
                         unconfirmed-editor? (and (= :confirm verdict)
                                                  (not move-only?)
                                                  (some #(and (apps/editor? %) (not= confirmed (:class %))) wins))]
                     (cond
                       (not= hash now) :stale
                       (= :refuse verdict) (throw (ex-info (name refusal) {:refusal refusal :reason reason}))
                       unconfirmed-editor?
                       (throw (ex-info "approval-required" {:refusal :approval-required
                                                           :reason "a code editor came up; ask again"}))
                       :else (let [answer (act! {:window nil :hash (:hash obs)} action)]
                               (if (and (= :stale answer) (< 1 tries))
                                 (recur (dec tries))
                                 answer))))))))

(defn- touched
  "How many places STEP's target fits on OBS, and the windows the step would
  touch there."
  [{:keys [locate]} obs {:keys [do target rect from to]}]
  (let [at-rect (fn [{:keys [id] :as r}]
                  (cons (local/window-at obs (broker/aim-point r))
                        (when id (filter #(= id (:id %)) (:elements obs)))))
        under-cursor #(when-let [at (:cursor obs)] (local/window-at obs at))]
    (case do
      (:click :move :scroll)
      (cond
        rect {:places 1 :windows (vec (at-rect rect))}
        target (let [{:keys [rects]} (locate target obs)]
                 {:places (count rects) :windows (vec (mapcat at-rect rects))})
        :else {:places 1 :windows [(under-cursor)]})
      :drag {:places 1 :windows (mapv #(when (and (vector? %) (= 2 (count %)) (every? number? %))
                                         (local/window-at obs %))
                                      [from to])}
      {:places 1 :windows [(focused obs)]})))

(defn admit
  "What to hand the broker for STEP as OBS shows the screen: {:port :steps},
  or {:refusal :reason} when the policy holds it back."
  [port obs step]
  (let [{:keys [places windows]} (touched port obs step)
        {:keys [verdict refusal reason]} (apps/policy windows)]
    (cond
      (= :off-limits-app refusal) {:refusal refusal :reason reason}
      (not= 1 places) {:refusal :target-unclear :reason (str places " places match: " (:target step))}
      (= :refuse verdict) {:refusal refusal :reason reason}
      (= :confirm verdict) {:port (guard port (:class (some #(when (apps/editor? %) %) windows)))
                            :steps (vec (escalate step))}
      :else {:port (guard port nil) :steps [step]})))
