(ns utkik.agy-hook
  "Lightweight Antigravity hook (`utkik-agy-hook start|pre|tool|stop`).
   Always prints `{}` and exits 0 even if utkik daemon is down, so agy is never blocked."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [utkik.client :as client]))

(defn -main [& [phase]]
  (try
    (let [raw (try (slurp *in*) (catch Throwable _ ""))
          payload (when-not (str/blank? raw)
                    (try (json/parse-string raw true) (catch Throwable _ nil)))
          cid (or (:conversationId payload) (:conversation_id payload) (:sessionId payload))]
      (when (and cid (client/endpoint))
        (try
          (client/post-json "/api/signal"
                            {:type "sensor/agy-hook"
                             :source "agy"
                             :actor "system"
                             :explicit false
                             :data {:conversation-id (str cid)
                                    :phase (or phase "start")
                                    :cwd (:cwd payload)
                                    :title (:title payload)}}
                            {:timeout-ms 400})
          (catch Throwable _ nil))))
    (catch Throwable _ nil))
  (println "{}")
  (flush))
