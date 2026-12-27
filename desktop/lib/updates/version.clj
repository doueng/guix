(ns updates.version
  (:require [clojure.string :as str]))

(defn sha? [s]
  (boolean (and (string? s) (re-matches #"[0-9a-f]{40,64}" s))))

(defn short-rev [v]
  (if (sha? v) (subs v 0 12) (or v "")))

(defn- parse-num [s]
  (when (re-matches #"\d+" s)
    (bigint s)))

(defn- tokenize [s]
  (mapv #(or (parse-num %) %) (re-seq #"\d+|[a-z]+" (str/lower-case (str s)))))

(defn split-version
  "Split version string into [core-tokens prerelease-tokens-or-nil].
  CalVer dates like 2026-12-01 stay numeric in core; hyphen followed by a
  non-numeric label (e.g. -rc1, -alpha.2, -beta) starts prerelease."
  [v]
  (let [s (str/trim (str v))
        s (first (str/split s #"\+" 2))
        [core pre] (if-let [m (re-find #"^([^-]+(?:-\d+)*)-([a-zA-Z].*)$" s)]
                     [(nth m 1) (nth m 2)]
                     [s nil])]
    [(tokenize core) (when pre (tokenize pre))]))

(defn prerelease? [v]
  (boolean (second (split-version v))))

(defn- cmp-token [x y]
  (cond
    (and (number? x) (number? y)) (compare x y)
    (number? x) -1
    (number? y) 1
    :else (compare (str x) (str y))))

(defn- cmp-vecs [a b pad-default]
  (let [n (max (count a) (count b))]
    (loop [i 0]
      (if (= i n)
        0
        (let [x (if (< i (count a)) (nth a i) pad-default)
              y (if (< i (count b)) (nth b i) pad-default)
              c (cmp-token x y)]
          (if (zero? c) (recur (inc i)) c))))))

(defn version-compare
  "Compare two version strings. Final releases sort strictly higher than
  prereleases of the same core version (1.0.0 > 1.0.0-rc1)."
  [a b]
  (let [[ca pa] (split-version a)
        [cb pb] (split-version b)
        core-cmp (cmp-vecs ca cb 0)]
    (if-not (zero? core-cmp)
      core-cmp
      (cond
        (and (nil? pa) (nil? pb)) 0
        (nil? pa) 1
        (nil? pb) -1
        :else (let [n (min (count pa) (count pb))
                    c (loop [i 0]
                        (if (= i n)
                          0
                          (let [r (cmp-token (nth pa i) (nth pb i))]
                            (if (zero? r) (recur (inc i)) r))))]
                (if (zero? c) (compare (count pa) (count pb)) c))))))

(defn newer?
  "True when candidate is strictly newer than current.
  For commit SHAs, any distinct non-nil SHA counts as newer."
  [candidate current]
  (cond
    (or (str/blank? (str candidate)) (= candidate current)) false
    (or (sha? candidate) (sha? current)) (not= candidate current)
    (= candidate "removed") true
    :else (pos? (version-compare candidate current))))

(defn compatible-version-shape?
  "Guard against stray numeric tags (like '123' or '20250101') hijacking dotted
  semver versions (like '0.4.7') when no explicit tag prefix is configured."
  [candidate current]
  (let [cand (str/trim (str candidate))
        curr (str/trim (str current))]
    (cond
      (or (str/blank? cand) (str/blank? curr) (sha? cand) (sha? curr)) true
      (str/includes? curr ".")
      (and (str/includes? cand ".")
           ;; Reject YYYYMMDD-style calver/date jumps (e.g. 20260101.0) against small semver majors.
           (let [c-first (first (first (split-version cand)))
                 u-first (first (first (split-version curr)))]
             (not (and (number? c-first) (number? u-first)
                       (>= c-first 10000000) (< u-first 10000)))))
      :else true)))

(defn tag->version
  "Extract a normalized version string from a git tag.
  When prefix is non-nil, the tag must start with that exact prefix.
  When prefix is nil, common prefixes (v, release-, pkg-v, pkg/v) are stripped."
  ([tag] (tag->version tag nil))
  ([tag prefix]
   (let [s (str/trim (str tag))]
     (when (seq s)
       (if (some? prefix)
         (when (str/starts-with? s prefix)
           (let [rest-str (subs s (count prefix))]
             (when (re-matches #"\d+(?:[._-]\d+)*(?:-[0-9A-Za-z._-]+)?" rest-str)
               (str/replace rest-str #"_" "."))))
         (when-let [[_ ver]
                    (re-matches
                     #"(?i)(?:v|version[-_]|release[-_]|[a-z0-9_.-]+[/-]v?)?(\d+(?:[._-]\d+)*(?:-[0-9A-Za-z._-]+)?)"
                     s)]
           (str/replace ver #"_" ".")))))))
