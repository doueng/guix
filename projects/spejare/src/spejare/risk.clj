(ns spejare.risk
  "What a step may commit, judged from its words and its keys. Every front end
  asks here, so the same words mean the same thing typed, spoken, planned or
  sent over MCP. Words only ever raise a step: no text makes one ordinary that
  another text made a submit or a payment."
  (:require [clojure.string :as str]
            [spejare.keys :as keys]))

(def ^:private submits
  #"(?i)\b(submit|send|publish|post|confirm|delete|remove|sign|apply|accept|revoke|transfer)\b")

(def ^:private pays
  #"(?i)\b(pay|payment|buy|purchase|checkout|place\s+order|order|subscribe|donate)\b")

(def ^:private priced
  #"(?:[$€£]\s*\d+(?:[.,]\d{1,2})?|\d+(?:[.,]\d{1,2})?\s*(?:usd|eur|sek|gbp|kr))")

(def ^:private spoken-price
  #"[$€£]?\d+(?:\.\d\d)?(?:\s?(?:usd|eur|sek|gbp))?")

(def rule-of
  "The biogate rule a kind of step needs an approval of its own for."
  {:form-submit :cua.submit :payment-confirm :cua.payment :credential-inject :cua.credential})

(def ^:private severity
  {:pointer-move 0 :pointer-click 1 :pointer-scroll 1 :pointer-drag 1 :key-type 1 :key-chord 1
   :form-submit 2 :payment-confirm 3 :credential-inject 4})

(defn commits? [kind] (contains? rule-of kind))

(defn raise
  "The stricter of two step kinds: risk only goes up."
  [a b]
  (if (> (get severity b 0) (get severity a 0)) b a))

(defn click-kind
  "The kind of a click that TEXTS describe: what the person or the planner
  called it, and what the screen reads there. The strictest text decides."
  [& texts]
  (let [said (str/join "\n" (remove nil? texts))]
    (cond
      (re-find pays said) :payment-confirm
      (re-find submits said) :form-submit
      :else :pointer-click)))

(defn key-kind
  "The kind of one key or chord. Enter submits wherever it is pressed, and so
  do the control characters a terminal reads as it."
  [k]
  (if (keys/enter? k) :form-submit :key-chord))

(defn amount
  "The priced amount S names, as `$149.99` or `20 sek`, or nil."
  [s]
  (some-> (re-find priced (str/lower-case (str s))) str/trim))

(defn spoken-amount
  "The amount after `for` in a spoken target, as in `pay invoice for 20`."
  [target]
  (re-find spoken-price (str/lower-case (or (second (re-find #"(?i)\bfor\s+(.+)" (str target))) ""))))
