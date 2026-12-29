(ns varv.utkik
  "Bridge between varv.web (Tailscale-authenticated phone/desktop UI) and the
   local utkik Super-Agent Desk HTTP+SSE daemon."
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server]
            [varv.utkik-client :as client])
  (:import [java.io BufferedReader InputStreamReader]))

(def data-dir client/data-dir)
(def call client/call)

(defn state [dir]
  (client/get-json dir "/api/state"))

(defn policy [dir]
  (client/get-json dir "/api/policy"))

(defn loops [dir]
  (client/get-json dir "/api/loops"))

(defn loop-artifact [dir lid step-idx]
  (client/get-json dir (str "/api/loops/" lid "/step/" step-idx)))

(defn run-loop! [dir body]
  (client/post-json dir "/api/loops/run"
                    (merge {:source "phone"}
                           (select-keys body [:loop_kind :title :items :dedup_key :cooldown_ms :backend :limits :source :actor :explicit :receipt_id]))))

(defn desk! [dir body]
  (client/post-json dir "/api/desk"
                    (merge {:source "phone"} (select-keys body [:text :project :cwd :source :receipt_id]))))

(defn signal! [dir body]
  (client/post-json dir "/api/signal"
                    (merge {:source "phone"} (select-keys body [:type :subject :data :source :actor :explicit :receipt_id]))))

(defn- send-sse! [ch event data]
  (server/send! ch (str "event: " event "\ndata: " (if (string? data) data (json/generate-string data)) "\n\n") false))

(defn stream
  "Proxies live SSE state events from local utkik serve to the phone client,
   with periodic keepalive pings for iOS Safari."
  [dir request]
  (let [closed (atom false)]
    (server/as-channel
     request
     {:on-open
      (fn [ch]
        (server/send! ch {:status 200
                          :headers {"Content-Type" "text/event-stream; charset=utf-8"
                                    "Cache-Control" "no-cache"
                                    "Connection" "keep-alive"
                                    "X-Accel-Buffering" "no"}}
                      false)
        (if-let [{:keys [url token]} (client/endpoint dir)]
          (do
            ;; Keepalive pings every 7s so iOS Safari link-step stays green
            (future
              (while (not @closed)
                (Thread/sleep 7000)
                (when-not @closed
                  (try (send-sse! ch "ping" {:at (System/currentTimeMillis)})
                       (catch Throwable _ (reset! closed true))))))
            ;; Proxy upstream SSE stream from utkik serve
            (future
              (try
                (let [resp (http/get (str url "/api/events")
                                     {:headers {"Authorization" (str "Bearer " token)}
                                      :as :stream
                                      :throw false})]
                  (with-open [rdr (BufferedReader. (InputStreamReader. (:body resp) "UTF-8"))]
                    (loop [ev nil]
                      (when-not @closed
                        (when-let [line (.readLine rdr)]
                          (cond
                            (str/starts-with? line "event:") (recur (str/trim (subs line 6)))
                            (str/starts-with? line "data:")
                            (do (send-sse! ch (or ev "state") (str/trim (subs line 5)))
                                (recur nil))
                            :else (recur ev)))))))
                (catch Throwable e
                  (when-not @closed
                    (try (send-sse! ch "down" {:error (or (ex-message e) "utkik stream closed")})
                         (catch Throwable _)))))))
          (do
            (send-sse! ch "down" {:error "utkik daemon is not running"})
            (server/close ch))))
      :on-close (fn [_ _] (reset! closed true))})))
