(ns socratic.optimiser
  "When and how to fit the learner's FSRS parameters. The fitting itself is
  fsrs-rs, run by js/optimise.mjs under node."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [socratic.db :as db]))

(def min-reviews
  "Anki suggests optimising once a preset has about 400 reviews."
  400)

(defn due?
  "Whether to fit again: enough reviews, and none fitted yet for the model or
  the history has grown by half since."
  [{:keys [reviews last-fit-reviews]}]
  (and (>= reviews min-reviews)
       (or (nil? last-fit-reviews) (>= reviews (* 3/2 last-fit-reviews)))))

(defn- history
  "Every card's logs, as the optimiser reads them."
  []
  (let [cards (into {} (map (juxt :id identity)) (db/q ["select id, created_at from cards"]))]
    (vec (for [[card logs] (group-by :card (db/all-logs))]
           {:id card
            :createdAt (or (:created_at (cards card)) (apply min (map :at logs)))
            :logs (mapv #(select-keys % [:rating :at]) logs)}))))

(defn node [] (or (System/getenv "SOCRATIC_NODE") "node"))
(defn script [] (or (System/getenv "SOCRATIC_OPTIMISE") "release/optimise.mjs"))

(defonce running (atom false))

(defn run!
  "Fit parameters for MODEL now and record the result. Returns the record."
  [model]
  (when (compare-and-set! running false true)
    (try
      (let [settings (db/meta-get "settings")
            input {:model model
                   :current (:w (db/current-params model))
                   :retention (get settings "retention" 0.9)
                   :tzOffsetMin (get settings "tzOffsetMin" 0)
                   :nextDayStartsAt 4
                   :cards (history)}
            r (p/shell {:in (json/generate-string input) :out :string :err :string :continue true
                        :extra-env {"NAPI_RS_FORCE_WASI" "1"}}
                       (node) (script))]
        (if-not (zero? (:exit r))
          (let [rec {:model model :w [] :reviews (count (mapcat :logs (:cards input))) :accepted false
                     :note (str "optimiser failed: " (subs (str/trim (:err r)) 0 (min 300 (count (str/trim (:err r))))))}]
            (db/add-params! rec)
            rec)
          (let [out (json/parse-string (:out r) true)
                rec {:model model :w (or (:w out) []) :reviews (:reviews out)
                     :loss-before (:lossBefore out) :loss-after (:lossAfter out)
                     :accepted (boolean (:accepted out)) :note (:note out)}]
            (db/add-params! rec)
            rec)))
      (finally (reset! running false)))))

(defn maybe-run!
  "Fit in the background when due?."
  [model]
  (let [last (first (filter #(= model (:model %)) (db/params-history)))]
    (when (and (not @running)
               (due? {:reviews (db/review-count) :last-fit-reviews (:reviews last)}))
      (future (try (run! model) (catch Exception e (binding [*out* *err*] (println "optimiser:" (ex-message e)))))))))
