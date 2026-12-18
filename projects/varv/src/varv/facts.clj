(ns varv.facts
  "Read-optimized mirror from varv.runs / varv.super into virke.facts SPSC ring.
   varv/super.db remains the authoritative ACID ledger (per docs/mmap-fact-store-design.html §8)."
  (:require [clojure.string :as str]))

(defonce ^:private ring-handle (atom nil))
(defonce ^:private ring-tried? (atom false))

(defn- fvar [sym]
  (when-let [ns-obj (find-ns 'snabb.facts)]
    (ns-resolve ns-obj sym)))

(defn- ensure-ring! []
  (when (and (find-ns 'snabb.facts) (not= "1" (System/getenv "VIRKE_FACTS_DISABLE")))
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

(defn mirror-super-state!
  "Mirror high-level varv super worker/thread state into virke.facts."
  [{:keys [thread-id worker-state heavy-holder ask-open? open-threads focused-thread]}]
  (when-let [rh (ensure-ring!)]
    (when-let [push! (fvar 'ring-push!)]
      (when-let [eid-fn (fvar 'entity-id)]
        (try
          (when thread-id
            (let [te (eid-fn "varv/thread" (str thread-id))]
              (when worker-state (push! rh te :varv/worker-state (name worker-state)))
              (when (some? ask-open?) (push! rh te :varv/ask-open? (boolean ask-open?)))))
          (let [se (eid-fn "varv/super" "main")]
            (when heavy-holder (push! rh se :varv/heavy-slot-holder (str heavy-holder)))
            (when open-threads (push! rh se :varv/open-threads (vec (map str open-threads)) :keyframe))
            (when focused-thread (push! rh se :varv/focused-thread (str focused-thread) :keyframe)))
          (catch Throwable _ nil))))))
