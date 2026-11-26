(ns riverwm.wire
  "The Wayland wire format over a Unix socket, enough for river's window
  management protocols: no file descriptors cross it, so plain bb can speak it.
  Message layouts come from the protocol XML files."
  (:require [clojure.data.xml :as xml]
            [clojure.string :as str])
  (:import (java.net UnixDomainSocketAddress)
           (java.nio ByteBuffer ByteOrder)
           (java.nio.channels SocketChannel)))

(defn- messages [iface tag]
  (vec (for [m (:content iface) :when (= tag (:tag m))]
         {:name (get-in m [:attrs :name])
          :args (vec (for [a (:content m) :when (= :arg (:tag a))] (:attrs a)))})))

(defn parse-protocol
  "Interface name -> {:requests [..] :events [..]} for one protocol XML file."
  [path]
  (into {} (for [i (:content (xml/parse-str (slurp path))) :when (= :interface (:tag i))]
             [(get-in i [:attrs :name]) {:requests (messages i :request) :events (messages i :event)}])))

(defn connect
  "Open the compositor's socket. IFACES is the merged parse-protocol map."
  [socket-path ifaces]
  {:ch (SocketChannel/open (UnixDomainSocketAddress/of ^String socket-path))
   :ifaces ifaces
   :objects (atom {1 "wl_display"})
   :next-id (atom 1)
   :in (doto (ByteBuffer/allocate 65536) (.order ByteOrder/LITTLE_ENDIAN))
   :out (java.io.ByteArrayOutputStream. 8192)
   :lock (Object.)})

(defn- pad4 [n] (* 4 (quot (+ n 3) 4)))

(defn- put-string [^ByteBuffer buf s]
  (let [b (.getBytes (str s "\u0000") "UTF-8")]
    (.putInt buf (count b))
    (.put buf b)
    (dotimes [_ (- (pad4 (count b)) (count b))] (.put buf (byte 0)))))

(defn interface-of [conn id] (@(:objects conn) id))

(defn request!
  "Send request NAME on object ID with VALS in argument order; an untyped
  new_id (wl_registry.bind) takes interface name and version first. Returns the
  new object's id, if the request creates one."
  [{:keys [ifaces objects next-id lock ^java.io.ByteArrayOutputStream out]} id name & vals]
  (locking lock
    (let [iface (@objects id)
          requests (get-in ifaces [iface :requests])
          op (first (keep-indexed (fn [i m] (when (= name (:name m)) i)) requests))
          _ (when-not op (throw (ex-info (str "no request " name " on " iface) {:id id :iface iface})))
          buf (doto (ByteBuffer/allocate 4096) (.order ByteOrder/LITTLE_ENDIAN) (.position 8))
          created (volatile! nil)]
      (loop [args (:args (requests op)) vals vals]
        (when-let [a (first args)]
          (case (:type a)
            "new_id" (let [nid (swap! next-id inc)]
                       (vreset! created nid)
                       (if-let [i (:interface a)]
                         (do (swap! objects assoc nid i) (.putInt buf (int nid)) (recur (rest args) vals))
                         (let [[i v] vals]
                           (put-string buf i) (.putInt buf (int v)) (.putInt buf (int nid))
                           (swap! objects assoc nid i)
                           (recur (rest args) (drop 2 vals)))))
            "string" (do (put-string buf (first vals)) (recur (rest args) (rest vals)))
            "fixed" (do (.putInt buf (int (Math/round (* 256.0 (double (first vals)))))) (recur (rest args) (rest vals)))
            "array" (let [^bytes b (first vals)]
                      (.putInt buf (alength b))
                      (.put buf b)
                      (dotimes [_ (- (pad4 (alength b)) (alength b))] (.put buf (byte 0)))
                      (recur (rest args) (rest vals)))
            (do (.putInt buf (unchecked-int (long (or (first vals) 0)))) (recur (rest args) (rest vals))))))
      (let [size (.position buf)]
        (.putInt buf 0 (int id))
        (.putInt buf 4 (int (bit-or (bit-shift-left size 16) op)))
        (.write out (.array buf) 0 size))
      @created)))

(defn flush!
  "Write every request made since the last flush in one go; next-event! flushes
  before it waits, so a whole manage or render answer leaves as one write."
  [{:keys [^SocketChannel ch lock ^java.io.ByteArrayOutputStream out]}]
  (locking lock
    (when (pos? (.size out))
      (let [buf (ByteBuffer/wrap (.toByteArray out))]
        (.reset out)
        (while (.hasRemaining buf) (.write ch buf))))))

(defn forget! [conn id] (swap! (:objects conn) dissoc id))

(defn- read-at-least! [{:keys [^SocketChannel ch ^ByteBuffer in]} n]
  (loop []
    (when (< (.position in) n)
      (if (neg? (.read ch in))
        (throw (ex-info "compositor closed the connection" {:eof true}))
        (recur)))))

(defn next-event!
  "Block for the next event: [object-id interface event-name values]."
  [{:keys [^ByteBuffer in ifaces objects] :as conn}]
  (flush! conn)
  (read-at-least! conn 8)
  (let [id (.getInt in 0)
        word (.getInt in 4)
        size (unsigned-bit-shift-right word 16)
        op (bit-and word 0xffff)]
    (read-at-least! conn size)
    (let [body (doto (.duplicate in) (.order ByteOrder/LITTLE_ENDIAN) (.position 8) (.limit size))
          iface (@objects id)
          ev (get-in ifaces [iface :events op])
          vals (vec (for [a (:args ev)]
                      (case (:type a)
                        "string" (let [n (.getInt body) b (byte-array n)]
                                   (.get body b)
                                   (.position body (+ (.position body) (- (pad4 n) n)))
                                   (String. b 0 (max 0 (dec n)) "UTF-8"))
                        "array" (let [n (.getInt body)] (.position body (+ (.position body) (pad4 n))) nil)
                        "new_id" (let [nid (.getInt body)] (swap! objects assoc nid (:interface a)) nid)
                        "fixed" (/ (.getInt body) 256.0)
                        "uint" (Integer/toUnsignedLong (.getInt body))
                        (.getInt body))))]
      (.flip in) (.position in size) (.compact in)
      [id iface (:name ev) vals])))
