(ns socratic.deck
  "The review queue and the progress numbers, from cards, logs and each
  card's FSRS memory: {:due ms :state 0-3 :stability days :reps n}, which the
  phone gets by replaying the logs through ts-fsrs. Pure, so the same code is
  property-tested under bb.")

(def day-ms 86400000)

(defn active? [c] (not (or (:deleted c) (:suspended c))))

(defn day-start
  "The start of the study day holding T: days roll over at 4:00 local time,
  as in Anki. OFFSET-MIN is the local offset from UTC."
  [t offset-min]
  (let [local (+ t (* offset-min 60000) (- (* 4 3600000)))]
    (- (* (quot local day-ms) day-ms) (* offset-min 60000) (- (* 4 3600000)))))

(defn new-today
  "How many cards had their first review in the study day holding NOW."
  [logs-by-card now offset-min]
  (let [d (day-start now offset-min)]
    (count (filter (fn [[_ ls]] (when-let [f (first ls)] (>= (:at f) d))) logs-by-card))))

(defn queue
  "Card ids to review now, in order: cards in learning or relearning that are
  due, then due reviews (oldest due first), then new cards (oldest first) up
  to the day's new-card limit."
  [{:keys [cards mem logs-by-card now new-per-day offset-min subject]
    :or {new-per-day 20 offset-min 0}}]
  (let [live (filter #(and (active? %) (or (nil? subject) (= subject (:subject %)))) (vals cards))
        state #(get-in mem [(:id %) :state] 0)
        due #(get-in mem [(:id %) :due] (:created-at %))
        learning (->> live (filter #(#{1 3} (state %))) (filter #(<= (due %) now)) (sort-by due))
        review (->> live (filter #(= 2 (state %))) (filter #(<= (due %) now)) (sort-by due))
        room (max 0 (- new-per-day (new-today logs-by-card now offset-min)))
        fresh (->> live (filter #(= 0 (state %))) (sort-by (juxt :created-at :id)) (take room))]
    (mapv :id (concat learning review fresh))))

(defn forecast
  "Reviews falling due on each of the next N study days, today first
  (today counts everything already overdue)."
  [{:keys [cards mem now offset-min]} n]
  (let [d0 (day-start now (or offset-min 0))
        days (for [c (vals cards)
                   :when (active? c)
                   :let [m (get mem (:id c))]
                   :when (and m (pos? (:state m)))]
               (max 0 (quot (- (:due m) d0) day-ms)))
        f (frequencies days)]
    (mapv #(get f % 0) (range n))))

(defn true-retention
  "Of reviews of cards already in review state, the share not graded Again,
  over the last DAYS days: {:n :passed :rate}."
  [{:keys [logs-by-card states-before now]} days]
  (let [from (- now (* days day-ms))
        rs (for [[cid ls] logs-by-card
                 [l st] (map vector ls (get states-before cid))
                 :when (and (= 2 st) (>= (:at l) from))]
             l)
        n (count rs)
        passed (count (remove #(= 1 (:rating %)) rs))]
    {:n n :passed passed :rate (when (pos? n) (/ passed n))}))

(defn counts
  "Cards by memory state: {:new :learning :review :suspended}."
  [{:keys [cards mem]}]
  (reduce (fn [m c]
            (cond (:deleted c) m
                  (:suspended c) (update m :suspended inc)
                  :else (update m (case (get-in mem [(:id c) :state] 0) 0 :new (1 3) :learning 2 :review) inc)))
          {:new 0 :learning 0 :review 0 :suspended 0}
          (vals cards)))

(defn reviews-per-day
  "Reviews done on each of the last N study days, oldest first."
  [{:keys [logs-by-card now offset-min]} n]
  (let [d0 (day-start now (or offset-min 0))
        f (frequencies (for [ls (vals logs-by-card) l ls
                             :let [k (quot (- d0 (day-start (:at l) (or offset-min 0))) day-ms)]
                             :when (< -1 k n)]
                         k))]
    (mapv #(get f % 0) (reverse (range n)))))

(defn add-logs
  "Index LOGS into LOGS-BY-CARD, once each, every card's logs in time order."
  [logs-by-card logs]
  (let [seen (set (for [ls (vals logs-by-card) l ls] (:id l)))
        fresh (remove #(contains? seen (:id %)) (vals (into {} (map (juxt :id identity)) logs)))]
    (reduce (fn [m [cid ls]] (assoc m cid (vec (sort-by (juxt :at :id) (concat (get m cid) ls)))))
            logs-by-card
            (group-by :card fresh))))
