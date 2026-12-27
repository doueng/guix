(ns utkik.notify
  "Desktop notification planner and notify-send runner for Utkik.
  Replaces varv.super.notify once Utkik is the single decision inbox:
  pure `plan` decides which open live decision cards or troubled threads need
  a new desktop alert (approval cards and trouble only; other cards stay in the
  inbox without popping up), deduped by stable key until resolved."
  (:require [babashka.process :as p]
            [utkik.model :as model]))

(defn- card-items
  [views]
  (for [{:keys [id title cards]} views
        card cards
        :when (and (= :open (:state card)) (= :approval (:kind card)))
        :let [cid (:id card)
              kind :approval
              urgency :critical]]
    {:key [:card id cid]
     :thread id
     :card cid
     :kind kind
     :urgency urgency
     :summary (str "Utkik (" (name kind) "): " (or title id))
     :body (or (:text card) (:why card) "Decision waiting in utkik inbox")}))

(defn- trouble-items
  [views]
  (for [{:keys [id title trouble]} views
        :when (some? trouble)]
    {:key [:trouble id trouble]
     :thread id
     :kind :trouble
     :urgency :critical
     :summary (str "Utkik trouble: " (or title id))
     :body (str "Thread " id " needs attention (" (name trouble) ")")}))

(defn plan
  "Pure notification diff for STATE at NOW-MS against PREV-NOTIFIED (set of keys
  already alerted). Returns {:notify [items...] :active #{keys...}}.
  When (:do-not-disturb policy) is true, returns empty :notify while keeping
  current active keys tracked so turning DND off does not storm old items."
  [state now-ms prev-notified policy]
  (let [views (model/views state now-ms)
        all-items (vec (concat (card-items views) (trouble-items views)))
        active (set (map :key all-items))
        prev (or prev-notified #{})
        dnd? (boolean (:do-not-disturb policy))
        to-send (if dnd?
                  []
                  (vec (remove #(contains? prev (:key %)) all-items)))]
    {:notify to-send
     :active active}))

(defn notify-send!
  "Send one desktop notification via notify-send. Best-effort: never throws."
  [{:keys [urgency summary body]}]
  (try
    (p/sh {:continue true :in ""}
          "notify-send"
          "-a" "utkik"
          "-u" (if (= :critical urgency) "critical" "normal")
          "-t" "5000"
          (str summary)
          (str body))
    (catch Exception _ nil))
  nil)

(defn make-notifier
  "Stateful desktop notification hook `(fn [state now-ms policy])` backed by an
  atom of active notified keys. Optional SEND-FN defaults to `notify-send!`."
  ([] (make-notifier notify-send!))
  ([send-fn]
   (let [seen (atom #{})]
     (fn [state now-ms policy]
       (let [{:keys [notify active]} (plan state now-ms @seen policy)]
         (reset! seen active)
         (doseq [item notify] (send-fn item))
         notify)))))
