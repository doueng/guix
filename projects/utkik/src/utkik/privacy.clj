(ns utkik.privacy
  "Secret & PII hygiene mirroring `projects/virke/src/facts/privacy.zig`.
   Applied before storing loop artifacts or sending untrusted sensor data to models."
  (:require [clojure.string :as str]))

(def secret-substrings
  ["token" "secret" "password" "passwd" "apikey" "api_key" "api-key"
   "private_key" "private-key" "credential" "cookie" "bearer" "osc7577"])

(def ^:private sensitive-url-markers
  ["token=" "code=" "key=" "session=" "auth=" "access_token" "id_token"
   "oauth" "login" "signin" "accounts.google." "bankid" "bank" "checkout"])

(def ^:private secret-value-patterns
  [#"(?i)(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}"
   #"\b(sk-[A-Za-z0-9_-]{16,})\b"
   #"\b(ghp_[A-Za-z0-9]{20,})\b"
   #"\b(github_pat_[A-Za-z0-9_]{20,})\b"
   #"\b(AIza[0-9A-Za-z_-]{20,})\b"
   #"\b(xox[baprs]-[A-Za-z0-9-]{10,})\b"
   #"(?i)\b((?:api[_-]?key|access[_-]?token|password|passwd|secret|token)\s*[:=]\s*)([^\s\"',;}{]+)"])

(defn secret-key?
  "True when a map key or header name looks like a secret holder."
  [k]
  (let [s (str/lower-case (name (if (keyword? k) k (str k))))]
    (boolean
     (or (some #(str/includes? s %) secret-substrings)
         (str/includes? s "_key")
         (str/includes? s "-key")
         (= s "key")))))

(defn scrub-url
  "Strips query strings and fragments from URLs containing auth/session/banking markers."
  [url]
  (let [s (str url)
        low (str/lower-case s)]
    (if (some #(str/includes? low %) sensitive-url-markers)
      (let [q (str/index-of s "?")
            f (str/index-of s "#")
            cut (cond
                  (and q f) (min q f)
                  q q
                  f f
                  :else (count s))]
        (subs s 0 cut))
      s)))

(defn scrub-text
  "Redacts inline secrets and scrubs auth/session query parameters from URLs in TEXT."
  [text]
  (if-not (string? text)
    text
    (let [with-urls (str/replace text #"https?://[^\s<>\"')\]}]+" scrub-url)]
      (-> with-urls
          (str/replace #"(?i)(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}" "$1[REDACTED]")
          (str/replace #"\b(?:sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,})\b" "[REDACTED]")
          (str/replace #"(?i)\b((?:api[_-]?key|access[_-]?token|password|passwd|secret|token)\s*[:=]\s*)([^\s\"',;}{]+)" "$1[REDACTED]")))))

(defn scrub-data
  "Recursively scrubs maps, collections, and strings for secret keys and inline tokens."
  [x]
  (cond
    (map? x) (into (empty x)
                   (map (fn [[k v]]
                          [k (if (secret-key? k) "[REDACTED]" (scrub-data v))])
                        x))
    (vector? x) (mapv scrub-data x)
    (sequential? x) (mapv scrub-data x)
    (string? x) (scrub-text x)
    :else x))

(defn fence
  "Fences untrusted external text inside <TAG>...</TAG>, neutralizing closing tags."
  [tag body]
  (let [safe (str/replace (scrub-text (str body))
                          (re-pattern (str "(?i)</\\s*" (java.util.regex.Pattern/quote (str tag)) "\\s*>"))
                          (str "[/" tag "]"))]
    (str "<" tag ">\n" safe "\n</" tag ">")))
