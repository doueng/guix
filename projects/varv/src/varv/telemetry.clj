(ns varv.telemetry
  "In-memory bounded telemetry ring for ephemeral controller heartbeats
  (:machine-observed and routine :health-observed). Keeps durable work history
  in super.db free of operational chatter while preserving live observability.")

(def default-capacity 256)

(def ^:private durable-classifications
  #{:needs-human :session-ended})

(defn make-ring
  "Create a bounded thread-safe telemetry ring holding at most CAP samples."
  ([] (make-ring default-capacity))
  ([cap]
   {:cap (max 1 (long cap))
    :seq (atom 0)
    :items (atom clojure.lang.PersistentQueue/EMPTY)}))

(defn push!
  "Append one ephemeral telemetry sample {seq, at, kind, data} to RING."
  [{:keys [cap seq items]} kind data]
  (let [n (swap! seq inc)
        entry {:seq n :at (or (:at data) (System/currentTimeMillis)) :kind kind :data data}]
    (swap! items (fn [q]
                   (let [q' (conj q entry)]
                     (if (> (count q') cap) (pop q') q'))))
    entry))

(defn snapshot
  "Return recent telemetry entries from RING (optionally after AFTER-SEQ)."
  ([ring] (snapshot ring nil))
  ([{:keys [seq items]} after-seq]
   (let [xs (vec @items)]
     {:seq @seq
      :items (if after-seq
               (filterv #(> (:seq %) (long after-seq)) xs)
               xs)})))

(defn routine-health?
  "True when updating worker W to HEALTH is pure operational heartbeat chatter
  (no asks answered in chat and neither entering nor leaving trouble), so it can
  update in-memory state + telemetry ring instead of bloating super.db."
  [w health answered]
  (and (empty? answered)
       (not (durable-classifications (:classification health)))
       (not (durable-classifications (get-in w [:health :classification])))))
