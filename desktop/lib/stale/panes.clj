(ns stale.panes
  (:require [clojure.string :as str])
  (:import [java.io DataInputStream DataOutputStream]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]))

(defn hub-socket [argv env]
  (or (second (drop-while #(not= "--open" %) argv))
      (str (or (not-empty (get env "XDG_RUNTIME_DIR")) "/tmp")
           "/brygga-windows-" (str/replace (or (not-empty (get env "WAYLAND_DISPLAY")) "wayland-0") "/" "_") ".sock")))

(defn ask-hub! [sock timeout-ms]
  (try
    (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
      (.connect ch (UnixDomainSocketAddress/of sock))
      (let [out (DataOutputStream. (Channels/newOutputStream ch))
            in (DataInputStream. (Channels/newInputStream ch))]
        (.write out (byte-array [82 0 0 0 0]))
        (.flush out)
        (let [answer (future (try (let [t (.readUnsignedByte in)
                                        n (.readInt in)
                                        b (byte-array n)]
                                    (.readFully in b)
                                    (if (= 82 t) (String. b "UTF-8") {:error (str "the hub answered a frame of type " (char t))}))
                                  (catch java.io.EOFException _
                                    {:error "the hub closed the connection: it predates the handover, so reload it first (M-x Client: reload)"})))]
          (let [a (deref answer timeout-ms ::late)]
            (if (= ::late a) {:error (str "no answer from the hub in " (quot timeout-ms 1000) " s")} a)))))
    (catch Exception e {:error (str "no hub answers on " sock ": " (ex-message e))})))

(defn reload! [{:keys [pid start-ms argv env alive? stop! timeout-ms]}]
  (let [sock (hub-socket argv env)
        a (ask-hub! sock (or timeout-ms 40000))]
    (cond
      (map? a) {:exit 1 :out "" :err (:error a)}
      (not (str/starts-with? a "done")) {:exit 1 :out "" :err (str "the hub: " a)}
      :else
      (let [moved (second (str/split a #" "))
            gone? (loop [n 0] (cond (not (alive? pid)) true
                                    (< n 50) (do (Thread/sleep 100) (recur (inc n)))
                                    :else false))]
        (when-not gone? (stop! pid start-ms))
        {:exit 0 :err ""
         :out (str moved " window(s) moved to a new brygga-panes"
                   (when-not gone? "; the old one, which predates retire, was stopped by pid"))}))))
