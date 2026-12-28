(ns varv.facts
  "Read-optimized mirror from varv.runs / varv.super into virke.facts SPSC ring.
   varv/super.db remains the authoritative ACID ledger (per docs/mmap-fact-store-design.html §8)."
  (:require [varv.sysenv :as sysenv]))

(defonce ^:private ring-handle (atom nil))
(defonce ^:private ring-tried? (atom false))

(defn- fvar [sym]
  (when-let [ns-obj (find-ns 'snabb.facts)]
    (ns-resolve ns-obj sym)))

(defn- ensure-ring! []
  (when (and (find-ns 'snabb.facts) (not= "1" (sysenv/getenv "VIRKE_FACTS_DISABLE")))
    (or @ring-handle
        (when-not @ring-tried?
          (reset! ring-tried? true)
          (try
            (let [rh ((fvar 'ring-open) "varv" 5)]
              (reset! ring-handle rh)
              rh)
            (catch Throwable _ nil))))))

(defn mirror-run!
  "Mirror a committed varv.runs entry (:turn, :tool, :llm) into virke.facts."
  [dir run teq]
  (when-let [rh (ensure-ring!)]
    (when-let [push! (fvar 'ring-push!)]
      (when-let [eid-fn (fvar 'entity-id)]
        (let [eid (eid-fn "varv/run" (str (or (:id run) dir)))
              kind (str (:kind run))
              ms (long (or (:ms run) 0))]
          (try
            (case kind
              "turn" (push! rh eid :varv/turn-ms ms)
              "tool" (do (when-let [nm (:name run)]
                           (push! rh eid :varv/tool-name (str nm)))
                         (push! rh eid :varv/tool-ms ms))
              "llm" (when teq
                      (push! rh eid :varv/llm-teq (double teq)))
              nil)
            (catch Throwable _ nil)))))))

(defn- thread-facts
  [{:keys [threads workers asks]}]
  (let [order #(parse-long (subs (:id %) 1))
        newest (reduce (fn [m {:keys [thread] :as w}]
                         (cond-> m (< (or (some-> (m thread) order) -1) (order w)) (assoc thread w)))
                       {} (vals workers))
        asking (into #{} (comp (filter #(= :open (:state %))) (map :thread)) (vals asks))]
    (update-vals threads (fn [{:keys [id]}] {:worker-state (:state (newest id)) :ask-open? (contains? asking id)}))))

(defn open-threads
  "The ids of STATE's threads that are not archived, oldest first."
  [state]
  (->> (vals (:threads state)) (remove :resolved-at) (map :id)
       (sort-by #(or (parse-long (subs % 1)) 0)) vec))

(defn super-changes
  "What `mirror-super-state!` must be told, one map per call, for the facts to
  follow the super state from BEFORE to AFTER. Empty for a commit that touched
  none of it, as most deliveries and health passes."
  [before after]
  (when-not (every? #(identical? (% before) (% after)) [:threads :workers :asks])
    (let [was (thread-facts before)
          open (open-threads after)]
      (concat (for [[id now] (thread-facts after)
                    :when (not= now (was id))]
                (assoc now :thread-id id))
              (when (not= open (open-threads before)) [{:open-threads open}])))))

(defn renewal
  "Every fact of STATE's open threads, as `super-changes` gives them. A starting
  controller tells them all: the last one may have died between a commit and
  its facts, and nothing says which."
  [state]
  (let [open (open-threads state)]
    (concat (for [[id now] (thread-facts (update state :threads select-keys open))] (assoc now :thread-id id))
            [{:open-threads open}])))

(defn mirror-super-state!
  "Mirror high-level varv super worker/thread state into virke.facts. A
  :heavy-holder of nil says the slot is free, written as \"\"."
  [{:keys [thread-id worker-state heavy-holder ask-open? open-threads focused-thread] :as change}]
  (when-let [rh (ensure-ring!)]
    (when-let [push! (fvar 'ring-push!)]
      (when-let [eid-fn (fvar 'entity-id)]
        (try
          (when thread-id
            (let [te (eid-fn "varv/thread" (str thread-id))]
              (when worker-state (push! rh te :varv/worker-state (name worker-state)))
              (when (some? ask-open?) (push! rh te :varv/ask-open? (boolean ask-open?)))))
          (let [se (eid-fn "varv/super" "main")]
            (when (contains? change :heavy-holder) (push! rh se :varv/heavy-slot-holder (str heavy-holder)))
            (when open-threads (push! rh se :varv/open-threads (vec (map str open-threads)) :keyframe))
            (when focused-thread (push! rh se :varv/focused-thread (str focused-thread) :keyframe)))
          (catch Throwable _ nil))))))

(defn mirror-self-event!
  "Mirror a varv.self telemetry event (:define, :exercise, :discard, :probe,
  :promote) into virke.facts when the ring is active."
  [{:keys [event id symbol vent passed ok ms action]}]
  (when-let [rh (ensure-ring!)]
    (when-let [push! (fvar 'ring-push!)]
      (when-let [eid-fn (fvar 'entity-id)]
        (try
          (let [eid (eid-fn "varv/self" (str (or id symbol event)))]
            (when event (push! rh eid :varv/self-event (str event)))
            (when symbol (push! rh eid :varv/self-symbol (str symbol)))
            (when vent (push! rh eid :varv/self-vent (str vent)))
            (when (some? passed) (push! rh eid :varv/self-passed? (boolean passed)))
            (when (some? ok) (push! rh eid :varv/self-probe-ok? (boolean ok)))
            (when ms (push! rh eid :varv/self-ms (long ms)))
            (when action (push! rh eid :varv/self-action (str action))))
          (catch Throwable _ nil))))))
