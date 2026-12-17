(ns rexmux.agents
  (:require [clojure.string :as str]))

(def states ["blocked" "error" "done" "working" "idle"])
(def rank (zipmap states (range)))
(def icon {"blocked" "!" "error" "✗" "done" "✓" "working" "●" "idle" "○"})

(def empty-state {:blocks {}})

(defn status [{:keys [records]}]
  (second (first (sort-by (fn [[id r]] [(rank (:state r) 99) (str id)]) records))))

(defn report [state {:keys [session server block id record]}]
  (let [id (or id "")
        st (:state record)
        prev-st (get-in state [:blocks block :records id :state])]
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
          (update-in [:blocks block] #(cond-> %
                                        (or (not= "done" st)
                                            (and (not= "done" prev-st) (not= block (:focused state))))
                                        (assoc :seen? false)))))))

(defn block-closed [state block] (update state :blocks dissoc block))

(defn focused [state block]
  (cond-> (assoc state :focused block)
    (get-in state [:blocks block]) (assoc-in [:blocks block :seen?] true)))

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
  (let [m (when (some? msg) (str msg))]
    (str (icon state "?") " " (or app "agent")
         (when kind (str " (" kind ")"))
         (when-not (str/blank? m) (str ": " (str/replace m #"\s+" " ")))
         "  " (subs (str block) (max 0 (- (count (str block)) 6))))))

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
