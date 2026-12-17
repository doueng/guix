(ns brygga.rex
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.ws :as ws])
  (:import [java.util Base64]))

;; Revision 24 is required for block.method program_resume_records (OSC 7577).
(def api-revision 24)
(def api-min-revision 14)

(defn socket-path [address]
  (let [a (or address (System/getenv "REX_SERVER")
              (str (or (not-empty (System/getenv "XDG_RUNTIME_DIR"))
                       (str "/run/user/" (str/trim (:out (babashka.process/sh "id" "-u")))))
                   "/rex/server.sock"))]
    (str/replace a #"^unix://" "")))

(defn connect! [sock label on-msg]
  (let [c (ws/connect sock "/api/control" "rex.control.v1")
        _ (ws/send-text c (json/generate-string {:type "hello" :api_revision api-revision :api_min_revision api-min-revision
                                                  :client {:kind "app" :platform "linux" :name "brygga"
                                                           :version "0.1.0" :label label}}))
        welcome (loop [] (let [[k s] (ws/read-msg c)]
                           (case k :text (json/parse-string s true) :close (throw (ex-info "server closed" {})) (recur))))
        _ (when-not (= "welcome" (:type welcome)) (throw (ex-info (str "expected welcome, got " welcome) {})))
        ids (atom 0)]
    (future
      (try
        (loop []
          (let [[k s] (ws/read-msg c)]
            (case k
              :text (let [m (json/parse-string s true)]
                      (case (:type m)
                        "response" (on-msg [:response (:id m)
                                             (if (some? (:error m))
                                               {:error (str (get-in m [:error :message] "error") " (" (get-in m [:error :code]) ")")}
                                               {:ok (:payload m)})])
                        "event" (on-msg [:event (:payload m)])
                        nil)
                      (recur))
              :close (on-msg [:closed "server closed the connection"])
              (recur))))
        (catch Exception e (on-msg [:closed (str (ex-message e))]))))
    {:ws c
     :client-id (get-in welcome [:client :id] "")
     :api-revision (:api_revision welcome)
     :send! (fn [method payload]
              (let [id (str (swap! ids inc))]
                (ws/send-text c (json/generate-string {:type "request" :id id :method method :payload payload}))
                id))}))

(def ^:private latin1 java.nio.charset.StandardCharsets/ISO_8859_1)

(defn splitter [nonce]
  {:marker (str "\u001b_rex1;" nonce ";") :pending (atom "")})

(defn- partial-suffix [^String hay ^String marker]
  (or (first (for [k (range (min (dec (count marker)) (count hay)) 0 -1)
                   :when (str/ends-with? hay (subs marker 0 k))] k))
      0))

(defn feed!
  [{:keys [^String marker pending]} ^bytes input]
  (let [vt (fn [parts ^String t] (cond-> parts (seq t) (conj (.getBytes t latin1))))
        s0 (str @pending (String. input latin1))]
    (if (and (= "" @pending) (pos? (alength input)) (nil? (str/index-of s0 marker)) (zero? (partial-suffix s0 marker)))
      [input]
      (loop [s s0 parts []]
       (let [i (str/index-of s marker)]
         (if i
           (let [body (+ i (count marker))
                 j (str/index-of s "\u001b\\" body)]
             (if j
               (let [m (try (let [v (json/parse-string (String. (.getBytes (subs s body j) latin1) "UTF-8") true)]
                              (when (map? v) v))
                            (catch Exception _ nil))]
                 (recur (subs s (+ j 2)) (cond-> (vt parts (subs s 0 i)) m (conj m))))
               (do (reset! pending (subs s i)) (vt parts (subs s 0 i)))))
           (let [cut (- (count s) (partial-suffix s marker))]
             (reset! pending (subs s cut))
             (vt parts (subs s 0 cut)))))))))

(defn stream-out [block part]
  (cond (not (map? part))
        (let [^bytes b part
              prefix (.getBytes (str block "\u0000") "UTF-8")
              out (byte-array (+ (alength prefix) (alength b)))]
          (System/arraycopy prefix 0 out 0 (alength prefix))
          (System/arraycopy b 0 out (alength prefix) (alength b))
          [\d out])
        (= "resize" (:type part)) [\r (str block " " (:cols part 80) " " (:rows part 24))]
        :else [:msg part]))

(defn open-stream! [sock ticket on-data on-msg on-close]
  (let [raw (.decode (Base64/getUrlDecoder) ^String ticket)
        d (ws/connect sock "/api/data" "rex.data.terminal.v1")
        stopped (atom false)]
    (ws/send-binary d (byte-array (cons (byte 1) (seq raw))))
    (future
      (let [why (try
                  (let [welcome (loop [] (let [[k b] (ws/read-msg d)]
                                           (case k :binary b :close (throw (ex-info "closed before welcome" {})) (recur))))]
                    (when (or (not= 0x81 (bit-and 0xff (aget ^bytes welcome 0))) (< (alength ^bytes welcome) 32))
                      (throw (ex-info (str "data handshake rejected") {})))
                    (let [nonce (.getLong (doto (java.nio.ByteBuffer/wrap welcome 24 8) (.order java.nio.ByteOrder/LITTLE_ENDIAN)))
                          sp (splitter (Long/toUnsignedString nonce))]
                      (loop []
                        (let [[k b] (ws/read-msg d)]
                          (case k
                            :binary (do (doseq [part (feed! sp b)]
                                          (if (map? part) (on-msg part) (on-data part)))
                                        (recur))
                            :close "stream closed"
                            (recur))))))
                  (catch Exception e (if @stopped "stopped" (str (ex-message e)))))]
        (on-close why)))
    (fn [] (reset! stopped true) (ws/close! d))))
