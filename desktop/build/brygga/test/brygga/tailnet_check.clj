(ns brygga.tailnet-check
  "Live: the Rex phone app's endpoint answers (T282). The local Rex server
  serves its API on the tailnet as an embedded node, rex.<tailnet>.ts.net,
  which rex server tailscale on starts and a server restart stops; the client
  turns it on at each connect (brygga.main/tailnet-on!). This fails when the
  config asks for it and the node is not running, or when its /api/control
  does not answer over HTTPS: 426, the WebSocket upgrade it wants, means the
  phone can connect. Changes nothing, so a failure says what to run."
  (:require [babashka.http-client :as http]
            [babashka.process :as p]
            [clojure.string :as str]
            [brygga.main :as main]))

(defn node-host
  "The tailnet name in rex whoami's OUT, as in tailscale: running · rex.x.ts.net,
  else nil."
  [out]
  (second (re-find #"(?m)^tailscale: running\S*\s+\S+\s+(\S+\.ts\.net)" (str out))))

(defn -main [& _]
  (let [cfg (main/load-config (main/config-path))
        fail (fn [& msg] (println "FAIL" (str/join " " msg)) (System/exit 1))]
    (if-not (:tailscale cfg)
      (println "skip: :tailscale is not set in" (main/config-path))
      (let [{:keys [exit out err]} (p/sh {:continue true :in ""} "rex" "--autostart=false" "whoami")
            host (node-host out)]
        (cond
          (not (zero? exit)) (fail "no local Rex server answers:" (str/trim (str err)))
          (not host) (fail "the Rex server's tailnet node is not running:"
                           (or (some #(when (str/starts-with? % "tailscale:") %) (str/split-lines out)) "no tailscale line")
                           "; run rex server tailscale on, or reconnect brygga")
          :else
          (let [url (str "https://" host "/api/control")
                r (try (http/get url {:throw false :timeout 15000
                                      :client (http/client {:connect-timeout 10000})})
                       (catch Exception e {:error (or (ex-message e) (str e))}))]
            (if (= 426 (:status r))
              (println "ok" url "answers 426, a WebSocket endpoint the phone can reach")
              (fail url "did not answer as Rex:" (or (:error r) (:status r))))))))))
