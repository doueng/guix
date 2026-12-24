#!/usr/bin/env snabb
;; Sample the subscription's 5-hour and 7-day utilization every INTERVAL
;; seconds into OUT (JSON lines), to calibrate how tokens map onto the window.
;; Usage: bb sample-usage.bb OUT [INTERVAL-S] [HOURS]
(require '[babashka.http-client :as http] '[cheshire.core :as json] '[babashka.fs :as fs])
(let [[out iv hrs] *command-line-args*
      iv (parse-long (or iv "120")) end (+ (System/currentTimeMillis) (* 3600000 (parse-double (or hrs "12"))))]
  (loop []
    (let [tok (-> (str (fs/home) "/.claude/.credentials.json") slurp (json/parse-string true) :claudeAiOauth :accessToken)
          r (try (http/get "https://api.anthropic.com/api/oauth/usage"
                           {:headers {"Authorization" (str "Bearer " tok) "anthropic-beta" "oauth-2025-04-20"}
                            :throw false :timeout 20000})
                 (catch Exception e {:status -1 :body (ex-message e)}))
          p (when (= 200 (:status r)) (json/parse-string (:body r) true))]
      (spit out (str (json/generate-string {:ts (str (java.time.Instant/now)) :status (:status r)
                                            :five_hour (:five_hour p) :seven_day (:seven_day p)
                                            :seven_day_opus (:seven_day_opus p)}) "\n") :append true))
    (Thread/sleep (* 1000 iv))
    (when (< (System/currentTimeMillis) end) (recur))))