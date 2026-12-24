(ns spejare.redact
  "Keeps secrets out of what leaves the host: model prompts, element labels,
  error text."
  (:require [clojure.string :as str]))

(def ^:private secret-name #"(?i)KEY|TOKEN|SECRET|PASSW|CREDENTIAL")

(def ^:private secret-shapes
  [#"(?i)bearer\s+[A-Za-z0-9._~+/=-]{8,}"
   #"\b(?:sk|pk|rk)-[A-Za-z0-9_-]{16,}"
   #"\bgh[pousr]_[A-Za-z0-9]{20,}"
   #"\bgithub_pat_[A-Za-z0-9_]{20,}"
   #"\bxox[a-z]-[A-Za-z0-9-]{10,}"
   #"\bAKIA[0-9A-Z]{16}\b"
   #"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+"])

(defn env-secrets
  "The values in ENV whose names say they are secret, longest first, so one
  that contains another goes whole. Short ones would blank ordinary words."
  [env]
  (->> env
       (keep (fn [[k v]] (when (and (re-find secret-name k) (>= (count v) 8)) v)))
       (sort-by (comp - count))
       vec))

(defn scrub
  "S with every value in SECRETS and everything shaped like a credential
  replaced by [redacted]."
  [secrets s]
  (let [s (reduce #(str/replace %1 %2 "[redacted]") (str s) secrets)]
    (reduce #(str/replace %1 %2 "[redacted]") s secret-shapes)))
