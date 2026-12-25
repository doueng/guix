(ns utkik.put-away-test
  "What the owner puts away stays away: any run of alerts, questions and owner
  commands, against a small model of which cards still ask something."
  (:require [clojure.test :refer [deftest]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.model :as m]
            [utkik.policy :as policy]
            [utkik.props :as props]))

(def ^:private t0 1766140000000)
(def ^:private hour 3600000)
(def ^:private threads {:alert "obs:disk:/" :ask "varv:T7"})

(def ^:private gen-op
  (let [thread (gen/elements [:alert :alert :ask])]
    (gen/frequency
     [[4 (gen/return [:fire])]
      [2 (gen/return [:question])]
      [2 (gen/tuple (gen/return :archive) thread gen/boolean)]
      [2 (gen/tuple (gen/return :cancel) thread)]
      [2 (gen/tuple (gen/return :snooze) thread (gen/choose 1 40))]
      [1 (gen/tuple (gen/return :dismiss) thread)]
      [3 (gen/tuple (gen/return :wait) (gen/choose 1 30))]])))

(defn- command [now [op who x]]
  (case op
    :fire {:command :ingest! :args {:source :obs :actor :obs :kind :inferred :signature "disk:/" :severity :high
                                    :title "/ is almost full" :text "/ is almost full"}}
    :question {:command :upsert-thread! :args {:source :varv :external-id "T7" :title "Deploy?"
                                               :cards [{:short-id "1" :kind :choice :text "which branch" :options ["main" "next"]}]}}
    :archive {:command :archive! :args (cond-> {:thread (threads who)} x (assoc :dismiss true))}
    :cancel {:command :cancel! :args {:thread (threads who)}}
    :snooze {:command :snooze! :args {:thread (threads who) :until (+ now (* x hour))}}
    :dismiss {:command :dismiss! :args {:thread (threads who)}}))

(defn- expect
  "The oracle: MODEL maps a thread to {:due ms}, when its card asks, or to
  {:gone ms}, when the owner dismissed it. Nil where the card has never been."
  [model now [op who x]]
  (let [c (get model who)]
    (case op
      :fire (update model :alert (fn [{:keys [due gone] :as c}]
                                   (cond due c
                                         gone {:due (max now (+ gone (* 24 hour)))}
                                         :else {:due now})))
      ;; The source asking the same question again does not undo a dismissal.
      :question (update model :ask #(or % {:due now}))
      :archive (if (and (:due c) (or (= :alert who) x)) (assoc model who {:gone now}) model)
      :cancel (if (and (:due c) (= :alert who)) (assoc model who {:gone now}) model)
      :snooze (if (and (= :alert who) (some-> (:due c) (<= now))) (assoc model who {:due (+ now (* x hour))}) model)
      :dismiss (if (:due c) (assoc model who {:gone now}) model))))

(defn- refused? [model [op who]]
  (and (not (#{:fire :question} op))
       (or (nil? (get model who)) (and (= :dismiss op) (nil? (:due (get model who)))))))

(defn- wrong
  "The first difference between the inbox and MODEL at NOW, or nil."
  [st now model]
  (first (for [[who {:keys [due]}] model
               :let [asks (boolean (some-> due (<= now)))
                     v (m/full-view st now (threads who))]
               :when (not= [asks (if asks 1 0)] [(= :needs-decision (:bucket v)) (:badge v)])]
           {:thread who :asks asks :bucket (:bucket v) :badge (:badge v)})))

(defn- run-ops [ops]
  (let [pol (policy/load-policy {:policy {:accept-mode :observe}})]
    (loop [[[kind who x :as op] & more] ops, st m/empty-state, now t0, model {}]
      (cond
        (nil? op) true
        (= :wait kind) (let [now (+ now (* who hour))]
                         (if-let [w (wrong st now model)]
                           (throw (ex-info (pr-str :after op w) {}))
                           (recur more st now model)))
        (refused? model op) (recur more st now model)
        :else
        (let [was (get model who)
              r (m/decide st now (cond-> (command now op) (= :fire kind) (assoc-in [:args :policy] pol)))
              st (#'m/fold-all st (:events r))
              model (expect model now op)
              w (wrong st now model)
              n (when (#{:archive :snooze} kind) (get-in r [:result :open]))]
          (when w (throw (ex-info (pr-str :after op w) {})))
          (when (and n (not= n (:badge (m/full-view st now (threads who)))))
            (throw (ex-info (pr-str :open-miscounted op n) {})))
          (when (:due was)
            (props/reached! [kind who]))
          (when (and (= :archive kind) (= :ask who) (:due was) (not x)) (props/reached! :question-kept))
          (when (and (= :fire kind) (some-> (get-in model [:alert :due]) (> now))) (props/reached! :fired-quietly))
          (recur more st now model))))))

(deftest what-the-owner-puts-away-stays-away
  (props/check "put away" 300
               [[:archive :alert] [:archive :ask] [:cancel :alert] [:snooze :alert] [:dismiss :alert] :question-kept :fired-quietly]
               (prop/for-all [ops (gen/vector gen-op 1 25)] (run-ops ops))))
