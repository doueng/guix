(ns brygga.slots)

(defn new-state [] {:slots {} :next 1})

(defn plan [state want]
  (let [want (vec (distinct want))
        wanted (set want)
        slots (:slots state)
        keeper (reduce (fn [k [id s]]
                         (let [b (:block s)]
                           (if (and (wanted b) (or (nil? (k b)) (< id (k b)))) (assoc k b id) k)))
                       {} slots)
        kept (set (vals keeper))
        free (vec (sort (remove kept (keys slots))))
        missing (remove keeper want)]
    (loop [[b & more :as bs] missing free free st state acts []]
      (cond
        (empty? bs) [(reduce (fn [st id] (update st :slots dissoc id)) st free)
                     (into acts (map #(vector :close %) free))]
        (seq free) (let [id (first free)]
                     (recur more (subvec free 1) (assoc-in st [:slots id :block] b) (conj acts [:assign id b])))
        :else (let [id (:next st)]
                (recur more free (-> st (assoc-in [:slots id] {:block b}) (update :next inc)) (conj acts [:open id b])))))))

(defn slot-of [state block]
  (some (fn [[id s]] (when (= block (:block s)) id)) (:slots state)))

(defn gone [state slot]
  (update state :slots dissoc slot))

(defn adopt [state slot]
  (cond-> (update state :next max (inc slot))
    (not (contains? (:slots state) slot)) (assoc-in [:slots slot] {:block nil})))
