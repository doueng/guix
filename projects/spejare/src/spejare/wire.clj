(ns spejare.wire
  (:require [clojure.string :as str])
  (:import [java.io BufferedReader ByteArrayOutputStream InputStreamReader]
           [java.net UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels SocketChannel]
           [java.nio.charset StandardCharsets]))

(defn- write-line! [^SocketChannel ch ^String line]
  (let [out (ByteBuffer/wrap (.getBytes (str line "\n") StandardCharsets/UTF_8))]
    (while (.hasRemaining out) (.write ch out))))

(defn- exchange [path line]
  (with-open [ch (SocketChannel/open (UnixDomainSocketAddress/of (str path)))]
    (write-line! ch line)
    (let [buf (ByteBuffer/allocate 8192)
          got (ByteArrayOutputStream.)]
      (loop []
        (.clear buf)
        (let [n (.read ch buf)]
          (when (pos? n)
            (.write got (.array buf) 0 n)
            (when-not (= 10 (aget (.array buf) (dec n))) (recur)))))
      (str/trim (String. (.toByteArray got) StandardCharsets/UTF_8)))))

(defn listening?
  [path]
  (try (with-open [_ (SocketChannel/open (UnixDomainSocketAddress/of (str path)))] true)
       (catch java.io.IOException _ false)))

(defn ask
  "Sends LINE to the socket at PATH and returns its one-line answer, trimmed.
  Throws an IOException when nothing listens there or MS pass first."
  [path line ms]
  (let [answer (future (try (exchange path line) (catch java.io.IOException e e)))
        got (deref answer ms (java.io.IOException. (str "no answer in " ms " ms")))]
    (if (instance? Throwable got) (throw got) got)))

(defonce ^:private pool (atom {}))

(defn- close-conn! [{:keys [^SocketChannel ch]}]
  (when ch
    (try (.close ch) (catch Exception _ nil))))

(defn- open-conn [path]
  (let [ch (SocketChannel/open (UnixDomainSocketAddress/of (str path)))
        in (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))]
    {:ch ch :in in}))

(defn- slot-for [path]
  (let [k (str path)]
    (or (get @pool k)
        (let [s {:lock (Object.) :conn (atom nil)}]
          (get (swap! pool #(if (contains? % k) % (assoc % k s))) k)))))

(defn- drop-conn! [{:keys [conn]}]
  (when-let [c @conn]
    (reset! conn nil)
    (close-conn! c)))

(defn- send-recv! [path {:keys [conn] :as slot} line idempotent?]
  (let [reused? (some? @conn)
        {:keys [^SocketChannel ch ^BufferedReader in]} (or @conn (reset! conn (open-conn path)))
        wrote (try (write-line! ch line) :ok
                   (catch java.io.IOException e
                     (drop-conn! slot)
                     (if reused? :retry (throw e))))]
    (if (= :retry wrote)
      (send-recv! path slot line false)
      (let [reply (try (.readLine in)
                       (catch java.io.IOException e
                         (drop-conn! slot)
                         (if (and reused? idempotent?) ::retry (throw e))))]
        (cond
          (= ::retry reply) (send-recv! path slot line false)
          (nil? reply) (do (drop-conn! slot)
                           (if (and reused? idempotent?)
                             (send-recv! path slot line false)
                             (throw (java.io.IOException. "socket closed before reply"))))
          :else (str/trim reply))))))

(defn ask-keepalive
  "Like ask, but reuses a persistent Unix socket per PATH. On a closed or
  evicted idle connection, reconnects once automatically (always on write
  failure; on read EOF/error only when IDEMPOTENT? is true)."
  ([path line ms] (ask-keepalive path line ms true))
  ([path line ms idempotent?]
   (let [slot (slot-for path)
         answer (future
                  (locking (:lock slot)
                    (try (send-recv! path slot line idempotent?)
                         (catch java.io.IOException e e))))
         got (deref answer ms ::timeout)]
     (cond
       (= ::timeout got) (do (drop-conn! slot)
                             (throw (java.io.IOException. (str "no answer in " ms " ms"))))
       (instance? Throwable got) (throw got)
       :else got))))

(defn close-all!
  "Closes all persistent Unix sockets held by ask-keepalive."
  []
  (doseq [[_ slot] @pool]
    (drop-conn! slot))
  (reset! pool {})
  nil)
