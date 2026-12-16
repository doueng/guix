(ns picker
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [segel-ipc :as segel]))

(defn request! [req]
  (edn/read-string (segel/ctl req)))

(defn pick! [prompt entries]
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

(defn by-history [context entries]
  (let [rank (zipmap (history context) (range))]
    (sort-by #(get rank (:value %) Long/MAX_VALUE) entries)))
