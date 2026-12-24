(ns spejare.wire
  "One line out, the reply back, over a UNIX socket: how segel and
  biogate are both asked."
  (:require [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream]
           [java.net UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels SocketChannel]))

(defn- exchange [path line]
  (with-open [ch (SocketChannel/open (UnixDomainSocketAddress/of (str path)))]
    (let [out (ByteBuffer/wrap (.getBytes (str line "\n") "UTF-8"))
          buf (ByteBuffer/allocate 8192)
          got (ByteArrayOutputStream.)]
      (while (.hasRemaining out) (.write ch out))
      (loop []
        (.clear buf)
        (let [n (.read ch buf)]
          (when (pos? n)
            (.write got (.array buf) 0 n)
            (when-not (= 10 (aget (.array buf) (dec n))) (recur)))))
      (str/trim (String. (.toByteArray got) "UTF-8")))))

(defn listening?
  "Whether anything accepts a connection to the socket at PATH."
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
