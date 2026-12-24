(ns socratic.gens.deck
  "Generators for deck properties: wide timestamps (including near epoch 0 and
  04:00 local boundaries), timezone offsets (including half-hour zones),
  cards with ties, both suspended & deleted flags, omitted/nil mem entries,
  multi-subject decks, and multi-log/unsorted/future-dated histories."
  (:require [clojure.test.check.generators :as gen]))

(def day-ms 86400000)

(def subjects ["julius-caesar" "laptop" "other"])

(defn ref-day-start
  "Independent reference for the study day start holding T at OFFSET-MIN."
  [t offset-min]
  (let [shift (- (* (or offset-min 0) 60000) (* 4 3600000))
        local (+ t shift)]
    (- (* (Math/floorDiv (long local) (long day-ms)) day-ms) shift)))

(def gen-offset-min
  (gen/frequency
   [[4 (gen/elements [0 -720 -480 -210 60 330 540 840])]
    [4 (gen/choose -720 840)]
    [1 (gen/return nil)]]))

(defn gen-now-for [offset-min]
  (let [off (or offset-min 0)
        shift (- (* off 60000) (* 4 3600000))
        boundary-at (fn [day-idx] (- (* day-idx day-ms) shift))]
    (gen/frequency
     [[3 (gen/let [d (gen/elements [-2 -1 0 1 20000])
                   delta (gen/elements [-1 0 1])]
           (+ (boundary-at d) delta))]
      [3 (gen/choose (- (* 3 day-ms)) (* 3 day-ms))]
      [4 (gen/choose 1600000000000 1800000000000)]])))

(def gen-card-spec
  (gen/hash-map
   :subject (gen/elements subjects)
   :created-at (gen/elements [100 200 200 300 400 500])
   :suspended (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
   :deleted (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
   :mem-kind (gen/frequency [[2 (gen/return :omit)]
                             [1 (gen/return :nil-state)]
                             [7 (gen/return :present)]])
   :state (gen/elements [0 1 2 3])
   :due-delta (gen/frequency
               [[3 (gen/elements [-1 0 1])]
                [3 (gen/elements [(- day-ms) (- 3600000) 0 3600000 day-ms])]
                [4 (gen/choose (* -10 day-ms) (* 15 day-ms))]])))

(defn gen-card-logs [now d0]
  (let [d1 (+ d0 day-ms)
        gen-at (gen/frequency
                [[3 (gen/elements [(dec d0) d0 (inc d0) (dec d1) d1 (inc d1)])]
                 [2 (gen/elements [(dec now) now (inc now)])]
                 [2 (gen/choose (- d0 (* 12 day-ms)) (+ d1 (* 3 day-ms)))]
                 [2 (gen/choose (+ d1 1) (+ d1 (* 5 day-ms)))]])]
    (gen/frequency
     [[1 (gen/return [])]
      [4 (gen/vector (gen/hash-map :at gen-at :rating (gen/choose 1 4)) 1 5)]])))

(def gen-deck
  (gen/let [offset-min gen-offset-min
            now (gen-now-for offset-min)
            specs (gen/vector gen-card-spec 0 28)
            log-entries (gen/vector (gen-card-logs now (ref-day-start now offset-min)) 0 20)
            npd-mode (gen/frequency [[1 (gen/return :omit)]
                                     [1 (gen/return :nil)]
                                     [2 (gen/return :zero)]
                                     [6 (gen/return :int)]])
            npd-val (gen/choose 1 25)
            subject (gen/frequency [[3 (gen/return nil)]
                                    [4 (gen/elements subjects)]
                                    [1 (gen/return "unmatched-subject")]])]
    (let [ids (mapv #(str "c" %) (range (count specs)))
          cards (into {}
                      (map (fn [id sp]
                             [id {:id id
                                  :subject (:subject sp)
                                  :created-at (:created-at sp)
                                  :suspended (:suspended sp)
                                  :deleted (:deleted sp)}])
                           ids specs))
          mem (into {}
                    (keep identity
                          (map (fn [id sp]
                                 (case (:mem-kind sp)
                                   :omit nil
                                   :nil-state [id {:state nil :due (+ now (:due-delta sp))}]
                                   :present [id {:state (:state sp) :due (+ now (:due-delta sp))}]))
                               ids specs)))
          logs-by-card (into {}
                             (map-indexed
                              (fn [i ls]
                                (let [cid (str "hist-" i)]
                                  [cid (vec (map-indexed
                                             (fn [j l]
                                               (assoc l :id (str "l-" i "-" j) :card cid))
                                             ls))]))
                              log-entries))
          base (cond-> {:cards cards
                        :mem mem
                        :logs-by-card logs-by-card
                        :now now
                        :offset-min offset-min}
                 (some? subject) (assoc :subject subject))]
      (case npd-mode
        :omit base
        :nil (assoc base :new-per-day nil)
        :zero (assoc base :new-per-day 0)
        :int (assoc base :new-per-day npd-val)))))

(def gen-retention-input
  (gen/let [now (gen/choose 1000000000 1800000000000)
            days (gen/choose 1 60)
            n-cards (gen/choose 0 12)
            per-card (gen/vector
                      (gen/vector
                       (gen/hash-map
                        :delta (gen/frequency
                                [[2 (gen/elements [(- (* days day-ms)) (- (* days day-ms) 1) 0 1])]
                                 [3 (gen/choose (- (* (+ days 10) day-ms)) (* 5 day-ms))]])
                        :rating (gen/choose 1 4)
                        :state (gen/elements [0 1 2 3]))
                       0 6)
                      n-cards)]
    (let [logs-by-card (into {}
                             (map-indexed
                              (fn [i es]
                                [(str "c" i)
                                 (vec (map-indexed
                                       (fn [j e]
                                         {:id (str "l" i "-" j)
                                          :card (str "c" i)
                                          :at (+ now (:delta e))
                                          :rating (:rating e)})
                                       es))])
                              per-card))
          states-before (into {}
                              (map-indexed
                               (fn [i es]
                                 [(str "c" i) (mapv :state es)])
                               per-card))]
      {:input {:logs-by-card logs-by-card :states-before states-before :now now}
       :days days})))

(def gen-log-batches
  "Two batches of logs that share some card ids, timestamps (:at ties), and
  duplicate log ids (sometimes with different payloads to test first-wins)."
  (let [gen-id (gen/elements ["l1" "l2" "l3" "l4" "l5" "l6"])
        gen-card (gen/elements ["c1" "c2" "c3"])
        gen-log (gen/hash-map :id gen-id
                              :card gen-card
                              :at (gen/elements [1000 2000 2000 3000 4000])
                              :rating (gen/choose 1 4))]
    (gen/tuple (gen/vector gen-log 0 10)
               (gen/vector gen-log 0 10))))
