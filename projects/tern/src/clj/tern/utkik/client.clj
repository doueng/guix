(ns tern.utkik.client
  "HTTP+JSON+SSE client for the local `utkik serve` Super-Agent Desk daemon."
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io BufferedInputStream ByteArrayOutputStream]
           [java.net InetSocketAddress Socket]))

(def ^:dynamic *data-dir* nil)

(defn data-dir
  ([] (or *data-dir* (data-dir (System/getenv))))
  ([env]
   (or (not-empty (get env "UTKIK_DATA_DIR"))
       (str (or (not-empty (get env "XDG_DATA_HOME"))
                (str (System/getProperty "user.home") "/.local/share"))
            "/utkik"))))

(defn new-id
  []
  (format "c-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE)))

(defn- read-file [dir fname]
  (let [f (io/file dir fname)]
    (when (.exists f) (str/trim (slurp f)))))

(defn endpoint
  ([] (endpoint (data-dir)))
  ([dir]
   (let [port (some-> (read-file dir "port") parse-long)]
     (when-not port
       (throw (ex-info (str "utkik is not running (no " dir "/port); start it with: utkik serve")
                       {:error :down :dir dir})))
     {:port port
      :url (str "http://127.0.0.1:" port)
      :token (or (not-empty (System/getenv "UTKIK_TOKEN"))
                 (read-file dir "token"))})))

(defn- req-headers [token & [extra]]
  (merge (cond-> {"Content-Type" "application/json"
                  "Accept" "application/json"}
           token (assoc "Authorization" (str "Bearer " token)))
         extra))

(defn- parse-json [s]
  (when-not (str/blank? (str s))
    (try (json/parse-string (str s) true)
         (catch Throwable _ nil))))

(defn- down-ex [ep e]
  (ex-info (str "utkik is not running on port " (:port ep) ": " (or (ex-message e) e))
           {:error :down :port (:port ep)} e))

(defn get-json
  ([path] (get-json (data-dir) path {}))
  ([dir path] (get-json dir path {}))
  ([dir path {:keys [timeout-ms token]}]
   (let [ep (endpoint dir)
         tok (or token (:token ep))]
     (try
       (let [r (http/get (str (:url ep) path)
                         {:headers (req-headers tok)
                          :timeout (or timeout-ms 5000)
                          :throw false})
             parsed (parse-json (:body r))]
         (when (>= (:status r) 400)
           (throw (ex-info (str "utkik HTTP " (:status r) ": " (or (:message parsed) (:error parsed) (:body r)))
                           {:error (keyword (or (:error parsed) :http)) :status (:status r)})))
         parsed)
       (catch clojure.lang.ExceptionInfo e (throw e))
       (catch java.net.ConnectException e (throw (down-ex ep e)))
       (catch java.io.IOException e (throw (down-ex ep e)))))))

(defn post-json
  ([path body] (post-json (data-dir) path body {}))
  ([dir path body] (post-json dir path body {}))
  ([dir path body {:keys [timeout-ms token]}]
   (let [ep (endpoint dir)
         tok (or token (:token ep))]
     (try
       (let [r (http/post (str (:url ep) path)
                          {:headers (req-headers tok)
                           :body (json/generate-string (or body {}))
                           :timeout (or timeout-ms 15000)
                           :throw false})
             parsed (parse-json (:body r))]
         (when (>= (:status r) 400)
           (throw (ex-info (str (or (:message parsed) (:error parsed) (str "HTTP " (:status r))))
                           {:error (keyword (or (:error parsed) :http)) :status (:status r)})))
         parsed)
       (catch clojure.lang.ExceptionInfo e (throw e))
       (catch java.net.ConnectException e (throw (down-ex ep e)))
       (catch java.io.IOException e (throw (down-ex ep e)))))))

(defn state!
  ([] (get-json (data-dir) "/api/state"))
  ([dir] (get-json dir "/api/state")))

(defn desk!
  ([text] (desk! (data-dir) text {}))
  ([text opts] (desk! (data-dir) text opts))
  ([dir text {:keys [project cwd source receipt-id]}]
   (post-json dir "/api/desk"
              (cond-> {:text (str text) :source (or source "tern")}
                project (assoc :project project)
                cwd (assoc :cwd cwd)
                receipt-id (assoc :receipt_id receipt-id)))))

(defn signal!
  ([sig] (signal! (data-dir) sig))
  ([dir {:keys [type source actor explicit subject data receipt-id]}]
   (post-json dir "/api/signal"
              (cond-> {:type (if (keyword? type)
                               (if (namespace type) (str (namespace type) "/" (name type)) (name type))
                               (str type))
                       :source (if (keyword? source) (name source) (or source "tern"))
                       :actor (if (keyword? actor) (name actor) (or actor "owner"))
                       :data (or data {})}
                (some? explicit) (assoc :explicit (boolean explicit))
                subject (assoc :subject subject)
                receipt-id (assoc :receipt_id receipt-id)))))

(defn call!
  "Command-style wrapper over POST /api/cmd (used by tern.mod.varv and scripts).
   Returns {:ok ...} or {:error ... :message ...}."
  ([command args] (call! (data-dir) command args {}))
  ([dir command args] (call! dir command args {}))
  ([dir command args {:keys [timeout-ms id token]}]
   (let [ep (endpoint dir)
         tok (or token (:token ep))
         cmd (if (keyword? command) (name command) (str command))]
     (try
       (let [r (http/post (str (:url ep) "/api/cmd")
                          {:headers (req-headers tok)
                           :body (json/generate-string {:command cmd :args (or args {}) :id (or id (new-id))})
                           :timeout (or timeout-ms 15000)
                           :throw false})
             parsed (or (parse-json (:body r))
                        {:error :http :message (str "HTTP " (:status r) ": " (:body r))})]
         (if (contains? parsed :ok)
           (update parsed :ok (fn [v]
                                (cond-> v
                                  (and (map? v) (string? (:verdict v))) (update :verdict keyword))))
           (update parsed :error #(if (string? %) (keyword %) (or % :http)))))
       (catch java.net.ConnectException e (throw (down-ex ep e)))
       (catch java.io.IOException e (throw (down-ex ep e)))))))

(defn request!
  ([command args] (request! (data-dir) command args))
  ([dir command args]
   (let [r (call! dir command args)]
     (if (contains? r :ok)
       (:ok r)
       (throw (ex-info (str (some-> (:error r) name) (when (:message r) (str ": " (:message r))))
                       (dissoc r :message)))))))

;; ---------------------------------------------------------------------------
;; SSE streaming over raw Socket (handles both chunked HTTP/1.1 and plain)
;; ---------------------------------------------------------------------------

(defn- read-crlf-line
  [^BufferedInputStream in]
  (let [baos (ByteArrayOutputStream.)]
    (loop [prev -1]
      (let [b (.read in)]
        (cond
          (neg? b) (when (pos? (.size baos)) (.toString baos "UTF-8"))
          (= b 10) (let [bs (.toByteArray baos)
                         n (alength bs)
                         len (if (and (pos? n) (= 13 (aget bs (dec n)))) (dec n) n)]
                     (String. bs 0 len "UTF-8"))
          :else (do (.write baos b) (recur b)))))))

(defn- read-exact-bytes
  [^BufferedInputStream in ^long n]
  (let [buf (byte-array n)]
    (loop [off 0]
      (if (>= off n)
        buf
        (let [r (.read in buf off (- n off))]
          (when (pos? r) (recur (+ off r))))))))

(defn- process-sse-chunk!
  [buf-atom chunk on-state]
  (let [combined (str @buf-atom chunk)
        parts (str/split combined #"\r?\n" -1)
        tail (peek parts)
        complete (pop parts)]
    (reset! buf-atom tail)
    (doseq [line complete]
      (when (str/starts-with? line "data:")
        (let [payload (str/trim (subs line 5))]
          (when-let [st (parse-json payload)]
            (on-state st)))))))

(defn- stream-once!
  [dir sock-atom alive? on-state]
  (let [{:keys [port token]} (endpoint dir)
        s (Socket.)]
    (reset! sock-atom s)
    (try
      (.connect s (InetSocketAddress. "127.0.0.1" (int port)) 3000)
      (let [out (.getOutputStream s)
            req (str "GET /api/events HTTP/1.1\r\n"
                     "Host: 127.0.0.1:" port "\r\n"
                     "Accept: text/event-stream\r\n"
                     (when token (str "Authorization: Bearer " token "\r\n"))
                     "Connection: keep-alive\r\n\r\n")]
        (.write out (.getBytes req "UTF-8"))
        (.flush out)
        (let [in (BufferedInputStream. (.getInputStream s))
              status-line (read-crlf-line in)]
          (when (and status-line (re-find #" 200 " status-line))
            (let [headers (loop [acc {}]
                            (let [l (read-crlf-line in)]
                              (if (or (nil? l) (= "" l))
                                acc
                                (let [[k v] (str/split l #":\s*" 2)]
                                  (recur (assoc acc (str/lower-case (str k)) (str v)))))))
                  chunked? (str/includes? (str/lower-case (get headers "transfer-encoding" "")) "chunked")
                  line-buf (atom "")]
              (if chunked?
                (loop []
                  (when @alive?
                    (when-let [sz-line (read-crlf-line in)]
                      (let [hex (str/trim (first (str/split sz-line #";" 2)))
                            sz (try (Long/parseLong hex 16) (catch Throwable _ -1))]
                        (when (pos? sz)
                          (when-let [bs (read-exact-bytes in sz)]
                            (read-crlf-line in)
                            (process-sse-chunk! line-buf (String. ^bytes bs "UTF-8") on-state)
                            (recur)))))))
                (loop []
                  (when @alive?
                    (when-let [line (read-crlf-line in)]
                      (process-sse-chunk! line-buf (str line "\n") on-state)
                      (recur)))))))))
      (finally
        (reset! sock-atom nil)
        (try (.close s) (catch Throwable _))))))

(defn watch-events!
  "Starts a background SSE listener on GET /api/events.
   Calls (on-state state-map) on every pushed snapshot and (on-error ex) on disconnects.
   Returns a zero-arg stop! function."
  ([on-state] (watch-events! (data-dir) on-state nil))
  ([on-state on-error] (watch-events! (data-dir) on-state on-error))
  ([dir on-state on-error]
   (let [alive? (atom true)
         sock (atom nil)]
     (future
       (loop [backoff-ms 400]
         (when @alive?
           (let [ok? (try
                       (stream-once! dir sock alive? on-state)
                       true
                       (catch Throwable e
                         (when (and @alive? on-error) (on-error e))
                         false))]
             (when @alive?
               (try (Thread/sleep (long (if ok? 400 backoff-ms))) (catch InterruptedException _))
               (recur (min 3000 (* backoff-ms 2))))))))
     (fn stop! []
       (reset! alive? false)
       (when-let [s @sock]
         (try (.close ^Socket s) (catch Throwable _)))))))
