(ns socratic.app.fsrs
  "The phone's FSRS: js/fsrs.mjs over ts-fsrs, bundled as window.SocraticFSRS.
  Every card's memory is the replay of its logs."
  (:require [socratic.deck :as deck]))

(defn- lib [] (.-SocraticFSRS js/window))

(defn scheduler
  "A promise of a scheduler for SETTINGS and fitted PARAMS (nil for defaults)."
  [{:keys [model retention]} params]
  (.scheduler (lib) #js {:version (or model "FSRS-7")
                          :desiredRetention (or retention 0.9)
                          :weights (when (and params (= model (:model params)) (seq (:w params)))
                                     (clj->js (:w params)))}))

(defn memory
  "[memory-map states-before] for one card: {:due :state :stability :reps :r}
  and the state before each review."
  [s card logs now]
  (let [r (.replay (lib) s (:id card) (:created-at card) (clj->js (map #(select-keys % [:rating :at]) logs)))
        c (.-card r)]
    [{:due (.due (lib) c) :state (.-state c) :stability (.-stability c) :difficulty (.-difficulty c)
      :reps (or (.-reps c) 0) :lapses (or (.-lapses c) 0) :r (.retrievability (lib) s c now) :js c}
     (vec (.-states r))]))

(defn all-memory
  "{:mem {id memory} :states-before {id [state ...]}} for CARDS."
  [s cards logs-by-card now]
  (reduce (fn [acc c]
            (let [[m st] (memory s c (get logs-by-card (:id c)) now)]
              (-> acc (assoc-in [:mem (:id c)] m) (assoc-in [:states-before (:id c)] st))))
          {:mem {} :states-before {}}
          (vals cards)))

(defn preview
  "{rating due-ms} if the card were graded now."
  [s mem now]
  (let [p (.preview (lib) s (:js mem) now)]
    (into {} (for [g [1 2 3 4]] [g (aget p g)]))))

(defn interval-label [now due]
  (let [m (/ (- due now) 60000)]
    (cond (< m 1) "<1m"
          (< m 60) (str (js/Math.round m) "m")
          (< m (* 60 24)) (str (js/Math.round (/ m 60)) "h")
          (< m (* 60 24 30)) (str (js/Math.round (/ m 1440)) "d")
          (< m (* 60 24 365)) (str (.toFixed (/ m 43200) 1) "mo")
          :else (str (.toFixed (/ m 525600) 1) "y"))))

(def day-ms deck/day-ms)
