;; make refresh's graceful reload of brygga-panes, the one process that draws
;; every Rex pane window in the windows mode (T232, T225). The hub
;; (desktop/build/brygga/src/brygga/windows.clj) does the handover: asked
;; with an R frame on its socket, it retires the old brygga-panes, opens each
;; window again on the installed build, places the new windows, closes the old
;; ones and answers with an R frame. Here: ask, wait for the answer, and make
;; sure the old process is gone, stopping it by pid when it predates retire.
(ns stale.panes
  (:require [clojure.string :as str])
  (:import [java.io DataInputStream DataOutputStream]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]))

(defn hub-socket
  "The hub socket brygga-panes ARGV names (--open SOCK SLOT), else the hub's
  default for the display in ENV, its environment."
  [argv env]
  (or (second (drop-while #(not= "--open" %) argv))
      (str (or (not-empty (get env "XDG_RUNTIME_DIR")) "/tmp")
           "/brygga-windows-" (str/replace (or (not-empty (get env "WAYLAND_DISPLAY")) "wayland-0") "/" "_") ".sock")))

(defn ask-hub!
  "Send the hub on SOCK an R frame and return its answer, such as \"done 3
  retired\", or {:error why}. Waits up to TIMEOUT-MS."
  [sock timeout-ms]
  (try
    (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
      (.connect ch (UnixDomainSocketAddress/of sock))
      (let [out (DataOutputStream. (Channels/newOutputStream ch))
            in (DataInputStream. (Channels/newInputStream ch))]
        ;; An R frame with no payload: the type byte, a zero length.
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

(defn reload!
  "Hand the windows of brygga-panes PID (started at START-MS, with ARGV and ENV)
  to a new one. ALIVE? tells whether a pid runs; STOP! stops PID if it is
  still the one that started at START-MS. Returns {:exit :out :err}."
  [{:keys [pid start-ms argv env alive? stop! timeout-ms]}]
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
        ;; A brygga-panes from before retire stays up with no windows left.
        (when-not gone? (stop! pid start-ms))
        {:exit 0 :err ""
         :out (str moved " window(s) moved to a new brygga-panes"
                   (when-not gone? "; the old one, which predates retire, was stopped by pid"))}))))
