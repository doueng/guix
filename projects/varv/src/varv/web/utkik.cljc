(ns varv.web.utkik
  "What the server and the page must agree on about utkik: which actions a card
  takes, how a pushed patch rebuilds the inbox, and when the stream reopens.
  The page holds JSON, so enums arrive here as strings or keywords."
  (:require [clojure.string :as str]))

(defn- nm [x] (when (some? x) (name x)))

(defn actions
  "The owner actions CARD takes now, as utkik.core/step-card allows them
  (utkik_web_test compares the two)."
  [{:keys [kind state]}]
  (case (nm kind)
    ("choice" "draft") (if (#{"open" "drafted"} (nm state)) #{:pick :edit-draft :send :dismiss} #{})
    "approval" (if (#{"open" "drafted"} (nm state)) #{:approve :dismiss} #{})
    "triage" (if (#{"open" "deferred"} (nm state)) #{:accept :defer :dismiss} #{})
    #{}))

(defn live-card? [card] (boolean (seq (actions card))))

(defn holds-snooze?
  "Whether CARD keeps its thread under Needs you through a snooze: it is live and cannot be put off."
  [card]
  (let [can (actions card)]
    (boolean (and (seq can) (not (contains? can :defer))))))

(defn options
  "CARD's options as [{:n :label :recommended}], numbered from 1 as :pick! takes them."
  [{:keys [options recommended]}]
  (map-indexed (fn [i o]
                 (let [label (if (map? o) (or (:label o) (:text o) (pr-str o)) (str o))]
                   {:n (inc i) :label label
                    :recommended (or (= recommended (inc i)) (= (str recommended) label))}))
               options))

(defn tag
  "The short name a row leads with: a varv thread's or ticket's handle, else its source."
  [{:keys [source handle]}]
  (if (#{"varv" "ticket" "local"} (nm source)) (str handle) (nm source)))

;; The list

(defn query
  "The inbox a FILTER needs, as the parameters /api/utkik/inbox and /stream take."
  [filter limit]
  (cond-> {:limit limit :archived (if (= "archived" filter) "1" "0")}
    (str/starts-with? (str filter) "source:") (assoc :source (subs filter 7))))

(defn shown-sections
  "INBOX's sections that FILTER shows, without the empty ones."
  [inbox filter]
  (for [{:keys [section threads] :as s} (:sections inbox)
        :let [section (nm section)]
        :when (and (seq threads)
                   (case filter
                     "you" (= "needs-decision" section)
                     "archived" (= "archived" section)
                     (not= "archived" section)))]
    s))

(defn sub-route
  "The thread id in R, what follows #utkik in the hash, or nil for the list."
  [r]
  (not-empty (second (re-matches #"/t/(.*)" (str r)))))

;; Patches

(def max-upserts
  "More changed rows than this and the whole inbox is sent instead."
  40)

(defn- rows [inbox] (into {} (for [s (:sections inbox) t (:threads s)] [(:id t) t])))

(defn patch
  "What turns inbox PREV into CURR, or nil when the whole of CURR should be sent."
  [prev curr]
  (when (:sections prev)
    (let [old (rows prev)
          upsert (vec (for [[id t] (rows curr) :when (not= t (get old id))] t))]
      (when (<= (count upsert) max-upserts)
        (-> (dissoc curr :sections)
            (assoc :base (:rev prev)
                   :upsert upsert
                   :sections (mapv #(-> % (dissoc :threads) (assoc :ids (mapv :id (:threads %)))) (:sections curr))))))))

(defn patched
  "HELD with patch P applied, or nil when P was not made from HELD."
  [held p]
  (when (and held (= (:rev held) (:base p)))
    (let [known (into (rows held) (map (juxt :id identity)) (:upsert p))]
      (when (every? known (mapcat :ids (:sections p)))
        (-> (dissoc p :base :upsert)
            (assoc :sections (mapv #(-> % (dissoc :ids) (assoc :threads (mapv known (:ids %)))) (:sections p))))))))

;; The stream

(defn link-step
  "What to do at NOW about stream LINK {:phase :closed/:connecting/:open, :at
  when that began, :heard the last word on it, :retry-at}: :open, :close or
  nil. A phone's sleep leaves streams that never fail, so silence closes them."
  [{:keys [phase at heard retry-at]} now wanted? {:keys [connect-ms quiet-ms]}]
  (case phase
    :connecting (when (or (not wanted?) (> (- now at) connect-ms)) :close)
    :open (when (or (not wanted?) (> (- now (max at (or heard 0))) quiet-ms)) :close)
    (when (and wanted? (>= now (or retry-at 0))) :open)))

(defn router-off?
  "Whether varv INBOX says its Router is switched off, so utkik is the inbox."
  [inbox]
  (false? (get-in inbox [:router :enabled])))

(defn landing
  "The view to show for VIEW, which location HASH named, given varv's INBOX:
  without a Router the page opens on utkik, and the Router's page is no more."
  [view hash inbox]
  (if (and (router-off? inbox)
           (or (= [:router] view) (#{"" "#"} (str/trim (str hash)))))
    [:utkik ""]
    view))
