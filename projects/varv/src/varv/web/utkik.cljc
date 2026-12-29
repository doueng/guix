(ns varv.web.utkik
  "Shared pure helpers for the Utkik Super-Agent Desk view on phone and desktop."
  (:require [clojure.string :as str]))

(defn sub-route
  "The mission id in R (e.g. \"/m/M1\" or \"/t/M1\"), or nil for the Desk."
  [r]
  (not-empty (second (re-matches #"/(?:m|t)/(.*)" (str r)))))

(defn loops-route?
  "True when sub-route R selects the mobile/desktop Loops trace view (#utkik/loops)."
  [r]
  (let [s (str r)]
    (or (= "/loops" s) (str/starts-with? s "/loops/"))))

(defn link-step
  "What to do at NOW about SSE stream LINK {:phase :closed/:connecting/:open,
   :at ms, :heard ms, :retry-at ms}: :open, :close or nil."
  [{:keys [phase at heard retry-at]} now wanted? {:keys [connect-ms quiet-ms]}]
  (case phase
    :connecting (when (or (not wanted?) (> (- now at) connect-ms)) :close)
    :open (when (or (not wanted?) (> (- now (max at (or heard 0))) quiet-ms)) :close)
    (when (and wanted? (>= now (or retry-at 0))) :open)))

(defn router-off?
  "Whether varv INBOX says its Router is switched off, so utkik is the main Desk."
  [inbox]
  (false? (get-in inbox [:router :enabled])))

(defn landing
  "Without a Router, #inbox, #router, and empty # land directly on the Utkik Desk."
  [view hash inbox]
  (if (and (router-off? inbox)
           (or (= [:inbox] view) (= [:router] view) (#{"" "#"} (str/trim (str hash)))))
    [:utkik ""]
    view))

(defn open-gates
  "Missions with an open decision gate, ordered by attention rank."
  [missions]
  (vec (filter #(= "open" (name (or (get-in % [:gate :state]) ""))) missions)))

(defn active-missions
  "Non-archived missions for the quick pill strip."
  [missions]
  (vec (remove #(= "archived" (name (or (:attention %) ""))) missions)))

(defn mission-by-id [missions id]
  (some #(when (= id (:id %)) %) missions))
