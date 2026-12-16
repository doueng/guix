(ns rexmux.rex
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin (or (System/getenv "REXMUX_REX") "rex"))

(defn- base [server] (cond-> [bin "--autostart=false"] (:address server) (into ["-S" (:address server)])))

(defn call [server method args]
  (let [{:keys [exit out err]} (apply p/sh (concat (base server) ["api" "call" method (json/generate-string (or args {}))]))]
    (if (zero? exit)
      (when-not (str/blank? out) (json/parse-string out true))
      (throw (ex-info (str/trim (str err out)) {:method method :args args})))))

(defn help [server]
  (let [{:keys [exit out err]} (apply p/sh (concat (base server) ["api" "list" "--json"]))]
    (if (zero? exit) (json/parse-string out true) (throw (ex-info (str/trim err) {})))))

(defn sessions [server] (:sessions (call server "session.list" {})))

(defn program-statuses [server]
  (vec (for [{:keys [session_id]} (sessions server)
             {:keys [block_id creator_name]} (:blocks (call server "session.list_blocks" {:session_id session_id}))
             :when (= "com.superlogical.terminal" creator_name)
             rec (:records (try (call server "com.superlogical.terminal.program_status"
                                      {:session_id session_id :block_id block_id :args {}})
                                (catch Exception _ nil)))]
         {:session session_id :block block_id :id (or (:id rec) "") :record rec})))

(defn capture [server session block]
  (let [{:keys [out]} (apply p/sh (concat (base server) ["capture" "-s" session "-b" block]))]
    out))
