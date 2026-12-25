(ns utkik.conn.local
  (:require [clojure.string :as str]
            [utkik.connector :as connector]))

(defn next-handle
  [state]
  (str "L" (inc (reduce max 0 (keep (fn [t] (when (= :local (:source t))
                                                (some->> (:external-id t) (re-matches #"L(\d+)") second parse-long)))
                                    (vals (:threads state)))))))

(defn new-thread [state {:keys [title body project]}]
  (when (str/blank? title) (throw (ex-info "a new thread needs a title" {:error :invalid})))
  (let [handle (next-handle state)]
    [{:command :upsert-thread!
      :args (cond-> {:source :local :external-id handle :title title}
              project (assoc :project project)
              (not (str/blank? body)) (assoc :message {:text body :from :owner :milestone false}))}
     {:command :read! :args {:thread (str "local:" handle)}}]))

(defn dispatch [_ctx {:keys [action thread card]}]
  (case action
    (:send :approve :accept) [{:command :resolve-card! :args {:thread thread :card (:id card) :state :resolved}}]
    :cancel [{:command :upsert-thread! :args {:id thread :work-state :cancelled}}]
    []))

(connector/register! {:source :local :dispatch dispatch :new-thread new-thread})
