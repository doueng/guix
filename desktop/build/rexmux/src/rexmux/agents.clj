(ns rexmux.agents
  (:require [clojure.string :as str]))

(def states ["blocked" "error" "done" "working" "idle"])
(def rank (zipmap states (range)))
(def icon {"blocked" "!" "error" "✗" "done" "✓" "working" "●" "idle" "○"})

(def empty-state {:blocks {}})

(defn status [{:keys [records]}]
  (first (sort-by #(rank (:state %) 99) (vals records))))

(defn report [state {:keys [session server block id record]}]
  (let [id (or id "")
        st (:state record)]
    (cond
      (or (nil? record) (= "clear" st))
      (let [s (update-in state [:blocks block :records] dissoc id)]
        (if (empty? (get-in s [:blocks block :records])) (update s :blocks dissoc block) s))

      (not (contains? rank st)) state

      :else
      (-> state
          (assoc-in [:blocks block :session] session)
          (cond-> server (assoc-in [:blocks block :server] server))
          (assoc-in [:blocks block :records id] (select-keys record [:state :kind :app :msg :title :updated_at]))
          (update-in [:blocks block] #(cond-> % (not= "done" st) (assoc :seen? false)))))))

(defn block-closed [state block] (update state :blocks dissoc block))

(defn focused [state block]
  (if (get-in state [:blocks block]) (assoc-in state [:blocks block :seen?] true) state))

(defn wants-attention? [{:keys [seen?] :as entry}]
  (let [st (:state (status entry))]
    (or (= "blocked" st) (= "error" st) (and (= "done" st) (not seen?)))))

(defn attention [state]
  (->> (:blocks state)
       (filter (comp wants-attention? val))
       (map (fn [[b e]] (merge {:block b :session (:session e) :server (:server e)} (status e))))
       (sort-by (juxt #(rank (:state %)) :block))
       vec))

(defn listing [state]
  (->> (:blocks state)
       (map (fn [[b e]] (merge {:block b :session (:session e) :server (:server e) :seen? (boolean (:seen? e))} (status e))))
       (sort-by (juxt #(rank (:state %) 99) :block))
       vec))

(defn next-in [items current]
  (when (seq items)
    (let [blocks (mapv :block items)
          i (.indexOf ^java.util.List blocks current)]
      (nth items (if (neg? i) 0 (mod (inc i) (count items)))))))

(defn next-blocked [state current]
  (next-in (filterv #(= "blocked" (:state %)) (attention state)) current))

(defn next-attention [state current]
  (next-in (attention state) current))

(defn line [{:keys [state kind app msg block]}]
  (str (icon state "?") " " (or app "agent")
       (when kind (str " (" kind ")"))
       (when-not (str/blank? msg) (str ": " (str/replace msg #"\s+" " ")))
       "  " (subs (str block) (max 0 (- (count (str block)) 6)))))

(defn from-event [msg]
  (let [sid (get-in msg [:payload :session_id])
        ev (get-in msg [:payload :event])
        bp (:payload ev)]
    (case (:type ev)
      "block_event" (case (:name bp)
                      "program_status_changed" {:session sid :block (:block_id bp) :id (get-in bp [:payload :id]) :record (get-in bp [:payload :record])}
                      "program_status_removed" {:session sid :block (:block_id bp) :id (get-in bp [:payload :id]) :record nil}
                      nil)
      "block_closed" {:session sid :block (:block_id bp) :closed true}
      nil)))
