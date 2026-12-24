(ns socratic.sync
  "Merging the phone's changes into the store. Review logs are facts: a set
  keyed by id, so a retried or duplicated upload changes nothing. Cards are
  edited in place: the later :updated-at wins, and a tie keeps the stored one.
  The phone applies the same rules to what the server sends back."
  (:require [clojure.string :as str]
            [socratic.vocab :as vocab]))

(def card-keys [:id :subject :kind :front :back :refs :origin :created-at :updated-at :suspended :deleted])
(def log-keys [:id :card :rating :at :duration-ms :device])

(defn valid-log? [l]
  (and (map? l)
       (let [{:keys [id card rating at duration-ms device]} l]
         (and (string? id) (not (str/blank? id))
              (string? card) (not (str/blank? card))
              (contains? #{1 2 3 4} rating)
              (int? at) (pos? at)
              (or (nil? duration-ms) (and (int? duration-ms) (not (neg? duration-ms))))
              (or (nil? device) (string? device))))))

(defn valid-card? [c]
  (and (map? c)
       (let [{:keys [id subject kind front back refs created-at updated-at]} c]
         (and (string? id) (not (str/blank? id))
              (string? subject) (not (str/blank? subject))
              (contains? vocab/card-kinds kind)
              (string? front) (not (str/blank? front))
              (string? back) (not (str/blank? back))
              (or (nil? refs) (and (sequential? refs) (every? string? refs)))
              (int? created-at)
              (int? updated-at)))))

(defn card-wins?
  "Whether INCOMING should replace STORED (nil when absent)."
  [stored incoming]
  (or (nil? stored) (> (:updated-at incoming) (:updated-at stored))))

(defn merge-batch
  "What to write, given the stored cards and log ids it touches:
  {:cards [winning incoming cards] :logs [new logs] :rejected n}."
  [{:keys [stored-cards stored-log-ids]} {:keys [cards logs]}]
  (let [good-cards (filter valid-card? cards)
        good-logs (filter valid-log? logs)
        ;; Within one batch, the latest edit of a card is the one that counts.
        latest (vals (reduce (fn [m c] (if (card-wins? (get m (:id c)) c) (assoc m (:id c) c) m)) {} good-cards))
        new-logs (vals (reduce (fn [m l] (if (or (contains? stored-log-ids (:id l)) (contains? m (:id l))) m (assoc m (:id l) l))) {} good-logs))]
    {:cards (vec (filter #(card-wins? (get stored-cards (:id %)) %) latest))
     :logs (vec (sort-by (juxt :at :id) new-logs))
     :rejected (+ (- (count cards) (count good-cards)) (- (count logs) (count good-logs)))}))
