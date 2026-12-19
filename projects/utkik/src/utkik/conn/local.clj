(ns utkik.conn.local
  "The :local connector: threads that live only in utkik, created with
  `utkik new` or `c` in the inbox. Their handles are L1, L2 and so on. A
  decision on one is carried out in the store itself: a sent, approved or
  accepted card is resolved at once, and a cancel marks the thread
  :cancelled. Notes and replies are already in the thread as owner messages."
  (:require [clojure.string :as str]
            [utkik.connector :as connector]))

(defn next-handle
  "The next free local handle in STATE: L<n+1> after the highest L<n>."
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
     ;; the owner wrote it, so it is read
     {:command :read! :args {:thread (str "local:" handle)}}]))

(defn dispatch [_ctx {:keys [action thread card]}]
  (case action
    (:send :approve :accept) [{:command :resolve-card! :args {:thread thread :card (:id card) :state :resolved}}]
    :cancel [{:command :upsert-thread! :args {:id thread :work-state :cancelled}}]
    []))

(connector/register! {:source :local :dispatch dispatch :new-thread new-thread})
