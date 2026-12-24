(ns varv.biogate
  "Action-bound capability gate client for biogate (/run/biogate/req.sock).
  Enforces :capability-gates rules from policy.edn before crossing high-impact
  boundaries (:system.switch, :vcs.push, :fs.local-access, :net.egress,
  :budget.override), failing closed if biogate is unavailable or denies."
  (:require [clojure.string :as str])
  (:import [java.net UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels SocketChannel]))

(def default-socket "/run/biogate/req.sock")
(def default-phone-port 8444)

(defn- hex-encode [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (.getBytes s "UTF-8"))))

(defn rule-of
  "Return the :capability-gates rule map for RULE-KEY, or nil."
  [policy rule-key]
  (get-in policy [:capability-gates :rules rule-key]))

(defn canonical-args
  "Deterministically serialize the bound payload fields listed in (:bind rule).
  Throws ex-info (:missing-bound-arg) if any bound field is absent or blank."
  [rule payload]
  (let [fields (sort-by name (:bind rule))]
    (str/join
     ";"
     (for [k fields
           :let [v (get payload k)]]
       (do
         (when (or (nil? v) (and (string? v) (str/blank? v)))
           (throw (ex-info (str "missing required bound arg " k)
                           {:error :missing-bound-arg :field k})))
         (str (name k) "=" (str/replace (str v) #"[\r\n;]" "_")))))))

(defn phone-approve-url
  "Root-owned Tailscale Serve :8444 deep link for away-from-laptop WebAuthn
  approval, or nil when RULE forbids remote phone approval."
  [policy rule host req-id]
  (when (and (:phone-allowed rule)
             (not (str/blank? (str host)))
             (not (str/blank? (str req-id))))
    (let [port (or (get-in policy [:capability-gates :phone-origin-port])
                   default-phone-port)]
      (str "https://" host ":" port "/approve/" req-id))))

(defn- read-reply
  "The trimmed line CH sends, which may arrive in pieces."
  [ch]
  (loop [reply ""]
    (let [buf (ByteBuffer/allocate 1024)
          n (.read ch buf)
          reply (str reply (String. (.array buf) 0 (max n 0) "UTF-8"))]
      (if (or (neg? n) (str/includes? reply "\n"))
        (str/trim reply)
        (recur reply)))))

(defn- send-req
  "Send one line over biogate UNIX socket and return its reply, or \"no answer\"
  after WAIT-MS. The socket is closed either way, which also ends the read."
  [sock-path line wait-ms]
  (let [ch (SocketChannel/open (UnixDomainSocketAddress/of (str sock-path)))]
    (try
      (.write ch (ByteBuffer/wrap (.getBytes (str line "\n") "UTF-8")))
      (deref (future (try (read-reply ch) (catch java.io.IOException e (str "no answer: " (ex-message e))))) wait-ms "no answer")
      (finally
        (.close ch)))))

(defn- reply-wait-ms
  "How long to wait for the person: both of :routing's prompts and a margin."
  [policy]
  (let [{:keys [laptop-timeout-ms phone-timeout-ms]} (get-in policy [:capability-gates :routing])]
    (+ (or laptop-timeout-ms 15000) (or phone-timeout-ms 60000) 5000)))

(defn request-capability!
  "Request a single-use 192-byte Ed25519 CapTokenV1 from biogate for RULE-KEY
  bound to PAYLOAD. Fails closed if rule is unknown, args are incomplete, or
  biogate is unreachable or denies."
  [policy rule-key payload]
  (let [rule (rule-of policy rule-key)]
    (when-not rule
      (throw (ex-info (str "unknown capability rule " rule-key)
                      {:error :unknown-rule :rule rule-key})))
    (let [sock (or (get-in policy [:capability-gates :biogate-socket]) default-socket)
          action (name (:action rule))
          ttl-s (min 15 (max 1 (long (or (:ttl-s rule) 10))))
          canon (canonical-args rule payload)
          line (str "REQ " action " " ttl-s " " (hex-encode canon))]
      (try
        (let [resp (send-req sock line (reply-wait-ms policy))]
          (if (and (str/starts-with? resp "OK ")
                   (re-matches #"[0-9a-f]{384}" (subs resp 3)))
            {:ok true
             :token (subs resp 3)
             :action (:action rule)
             :canonical-args canon}
            {:ok false
             :reason resp
             :action (:action rule)
             :canonical-args canon}))
        (catch Exception e
          {:ok false
           :reason (str "biogate unreachable: " (.getMessage e))
           :action (:action rule)
           :canonical-args canon})))))

(defn gate!
  "Require a valid biogate CapTokenV1 for RULE-KEY + PAYLOAD before calling
  (F {:token ... :canonical-args ...}). Throws :capability-denied on refusal."
  [policy rule-key payload f]
  (let [res (request-capability! policy rule-key payload)]
    (if (:ok res)
      (f res)
      (throw (ex-info (str "capability denied for " rule-key ": " (:reason res))
                      (assoc res :error :capability-denied :rule rule-key))))))
