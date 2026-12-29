(ns utkik.signal
  "CloudEvents-style typed Signal envelope and causal lineage (Jido-inspired).
   Every inbound command, provider output, sensor observation, and human action
   enters utkik as an immutable Signal."
  (:require [clojure.string :as str]))

(def ^:private seq-counter (atom 0))

(defn new-id
  ([] (new-id (System/currentTimeMillis)))
  ([now-ms]
   (format "sig-%x-%04d" (long now-ms) (swap! seq-counter inc))))

(def valid-types
  #{:desk/message
    :desk/reply
    :mission/create
    :mission/steer
    :mission/cancel
    :mission/reopen
    :mission/archive
    :mission/propose-plan
    :mission/escalate
    :gate/open
    :gate/resolve
    :run/started
    :run/delta
    :run/settled
    :run/failed
    :run/cancelled
    :policy/set-mode
    :policy/set-frozen
    :policy/set-loop-mode
    :loop/trigger
    :loop/step
    :loop/complete
    :provider/health
    :sensor/request-sync
    :sensor/fleet-sync
    :sensor/agy-hook
    :sensor/anomaly})

(defn make-signal
  [{:keys [id type source subject actor causation-id correlation-id at data explicit?]
    :or {source :desk
         actor :owner
         explicit? true
         data {}}}]
  (when-not (contains? valid-types type)
    (throw (ex-info (str "Unknown signal type: " type) {:error :invalid-signal :type type})))
  (let [ts (or at (System/currentTimeMillis))
        sid (or id (new-id ts))]
    {:id sid
     :type type
     :source (keyword source)
     :actor (keyword actor)
     :explicit? (boolean explicit?)
     :subject subject
     :causation-id causation-id
     :correlation-id (or correlation-id sid)
     :at (long ts)
     :data (or data {})}))

(defn child-signal
  [parent opts]
  (make-signal
   (merge {:causation-id (:id parent)
           :correlation-id (or (:correlation-id parent) (:id parent))
           :subject (:subject parent)}
          opts)))

(defn summarize
  [{:keys [id type source subject data]}]
  (let [detail (or (:text data) (:reason data) (:summary data) (:mode data) (:provider data) (:title data) "")]
    (str id " " (name type)
         " [" (name source) "]"
         (when subject (str " -> " subject))
         (when-not (str/blank? (str detail))
           (let [s (str/replace (str detail) #"\s+" " ")]
             (str " : " (if (> (count s) 72) (str (subs s 0 71) "…") s)))))))
