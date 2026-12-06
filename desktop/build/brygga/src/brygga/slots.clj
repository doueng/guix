(ns brygga.slots
  "Which Ghostty window shows which Rex pane in the windows mode
  (brygga.windows), with no I/O. A slot is one window: its relay (brygga-render
  --relay) connects to the hub and names its slot. plan keeps every pane that
  should show in exactly one slot and no slot on two panes
  (verify/quint/windows.qnt):

  - a slot whose pane still shows keeps it;
  - a pane without a slot takes a free slot, one whose pane no longer shows,
    so a project switch repoints the windows it has instead of closing and
    opening them; else a new window opens for it;
  - a free slot left over closes.

  STATE: {:slots {slot {:block b}} :next n}; a slot still opening has its
  block reserved. Actions: [:open slot block] (open a window for it),
  [:assign slot block] (repoint an open window), [:close slot].")

(defn new-state [] {:slots {} :next 1})

(defn plan
  "STATE and the actions that make it show WANT, the panes in order."
  [state want]
  (let [want (vec (distinct want))
        wanted (set want)
        slots (:slots state)
        ;; Each shown pane keeps its oldest slot; the rest are free, oldest first.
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

(defn slot-of
  "The slot that shows BLOCK, or nil."
  [state block]
  (some (fn [[id s]] (when (= block (:block s)) id)) (:slots state)))

(defn gone
  "STATE without SLOT, whose window closed."
  [state slot]
  (update state :slots dissoc slot))

(defn adopt
  "STATE with SLOT, a window this hub did not open (its relay outlived the
  hub before it), as a free slot plan can repoint."
  [state slot]
  (cond-> (update state :next max (inc slot))
    (not (contains? (:slots state) slot)) (assoc-in [:slots slot] {:block nil})))
