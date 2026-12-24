(ns spejare.biogate
  "Approval from biogate (/run/biogate/req.sock): a single-use CapTokenV1 bound
  to the arguments the person sees. Anything but a well-formed token is a
  refusal."
  (:require [clojure.string :as str]
            [spejare.wire :as wire]))

(def socket "/run/biogate/req.sock")

(def rules
  "What each approval is bound to. The :cua.* rules of the design; biogate
  denies an action name it does not know."
  {:cua.live_control {:action "cua_live_control" :bind [:task-id :ttl-s]}
   :cua.submit {:action "cua_submit" :bind [:action-label :host :state-hash :task-id]}
   :cua.credential {:action "cua_credential" :bind [:host :state-hash :task-id :vault-entry]}
   :cua.payment {:action "cua_payment" :bind [:amount :host :state-hash :task-id]}})

(def ^:private token-ttl-s 10)
;; Long enough for the laptop's prompt and then the phone's.
(def ^:private answer-ms 90000)

(defn canonical-args
  "PAYLOAD's bound fields as k=v;k=v in name order, or nil when one is missing:
  the person must see everything they approve."
  [{:keys [bind]} payload]
  (when (every? #(not (str/blank? (str (get payload %)))) bind)
    (str/join ";" (for [k (sort-by name bind)]
                    (str (name k) "=" (str/replace (str (get payload k)) #"[\r\n;]" "_"))))))

(defn- hex [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (.getBytes s "UTF-8"))))

(defn approve!
  "Asks biogate at SOCKET-PATH for RULE-KEY bound to PAYLOAD. {:ok true :token}
  only for a full token, its 384 hex digits; otherwise {:ok false :reason}.
  Only its shape is checked here: segel checks the signature."
  [socket-path rule-key payload]
  (let [rule (get rules rule-key)
        args (when rule (canonical-args rule payload))]
    (if-not args
      {:ok false :reason (str rule-key " lacks an argument to approve")}
      (try
        (let [reply (wire/ask socket-path (str "REQ " (:action rule) " " token-ttl-s " " (hex args)) answer-ms)]
          (if-let [[_ token] (re-matches #"OK ([0-9a-f]{384})" reply)]
            {:ok true :token token}
            {:ok false :reason (if (str/starts-with? reply "DENIED")
                                 (str "biogate: " reply)
                                 "biogate gave no valid token")}))
        (catch java.io.IOException e
          {:ok false :reason (str "biogate unreachable: " (ex-message e))})))))
