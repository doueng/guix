(ns picker
  "Ask segel to show a pick list or window hints, and remember choices. segel
  answers {:op :request :name :palette|:window-hints :args {..}} with
  {:ok :value} over its control socket (segel-ipc)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [segel-ipc :as segel]))

(defn request!
  "Send REQ, an EDN map such as {:op :request :name :palette :args {..}}, to
  segel and return its reply map. Blocks until the person picks or cancels."
  [req]
  (edn/read-string (segel/ctl req)))

(defn pick!
  "Show ENTRIES, maps of :label :keys :source :value and an optional
  :shortcut, and return the chosen :value, or nil when cancelled. Typing an
  entry's :shortcut exactly ranks it first."
  [prompt entries]
  (let [reply (request! {:op :request :name :palette
                         :args {:prompt prompt :entries (mapv #(select-keys % [:label :keys :source :value :shortcut]) entries)}})]
    (when-not (:ok reply)
      (throw (ex-info (str "segel palette failed: " (:error reply)) reply)))
    (:value reply)))

(defn history-path [context]
  (str (or (System/getenv "XDG_STATE_HOME") (str (fs/home) "/.local/state")) "/palette/" (name context) ".edn"))

(defn history [context]
  (let [f (history-path context)]
    (if (fs/exists? f) (edn/read-string (slurp f)) [])))

(defn remember! [context value]
  (let [f (history-path context)]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str (vec (take 100 (distinct (cons value (history context)))))))))

(defn by-history
  "ENTRIES with the ones chosen most recently in CONTEXT first."
  [context entries]
  (let [rank (zipmap (history context) (range))]
    (sort-by #(get rank (:value %) Long/MAX_VALUE) entries)))
