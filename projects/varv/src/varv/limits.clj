(ns varv.limits
  "What a failed model request means: a usage limit, with when it resets if
  the text says, or a transient failure worth retrying. Pure: the clock and
  the time zone are arguments."
  (:require [clojure.string :as str])
  (:import (java.time DayOfWeek Instant LocalDate LocalTime ZoneId ZonedDateTime)
           (java.time.temporal TemporalAdjusters)))

(def ^:private limit-re
  "Text that names a subscription usage limit, as Claude Code and Codex word it."
  #"(?i)(you'?ve (hit|reached) your|usage limit|(5|five)[- ]hour limit|session limit|weekly limit|opus limit|sonnet limit|limit reached|limit will reset|out of extra usage)")

(def ^:private transient-re
  "Text of a failure that goes away by itself: rate limiting, overload, a server error or a dropped connection."
  #"(?i)(\b429\b|\b529\b|\b50[0234]\b|overloaded|rate[ _-]?limit|too many requests|internal server error|service unavailable|bad gateway|gateway timeout|request timed out|connection (error|reset|refused)|econnreset|socket hang up)")

(defn- window
  [text]
  (cond (re-find #"(?i)opus" text) "Opus"
        (re-find #"(?i)sonnet" text) "Sonnet"
        (re-find #"(?i)weekly|7[- ]day|seven[- ]day" text) "weekly"
        (re-find #"(?i)(5|five)[- ]hour|session limit" text) "5-hour"))

(def ^:private months
  (zipmap ["jan" "feb" "mar" "apr" "may" "jun" "jul" "aug" "sep" "oct" "nov" "dec"] (range 1 13)))

(def ^:private weekdays
  (zipmap ["mon" "tue" "wed" "thu" "fri" "sat" "sun"] (DayOfWeek/values)))

(def ^:private month-re-part
  "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)")

(def ^:private weekday-re
  #"(?i)\b(mon(?:day)?|tue(?:s(?:day)?)?|wed(?:nesday)?|thu(?:rs(?:day)?)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)\b")

(defn- zone-of
  [text default]
  (or (some (fn [[_ z]] (try (ZoneId/of z) (catch Exception _ nil)))
            (re-seq #"\(\s*([A-Za-z]+(?:/[A-Za-z0-9_+-]+)*|UTC|GMT|Z)\s*\)" text))
      default))

(defn- clock-time
  [s]
  (when-let [[_ h m ap] (or (re-find #"(?i)\b(\d{1,2})(?::(\d{2}))?\s*([ap])\.?\s?m\b\.?" s)
                            (re-find #"\b(\d{1,2}):(\d{2})()\b" s))]
    (let [h (parse-long h) m (if (str/blank? m) 0 (parse-long m))
          ap (some-> ap str/lower-case not-empty)]
      (when (and (if ap (<= 1 h 12) (<= 0 h 23)) (<= 0 m 59))
        (let [h (cond (nil? ap) h (= 12 h) (if (= "a" ap) 0 12) (= "p" ap) (+ h 12) :else h)]
          (LocalTime/of h m))))))

(def ^:private month-day-re
  (re-pattern (str "(?i)\\b(" month-re-part ")\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b(?!\\s*(?:d|days?|h|hrs?|hours?|m|mins?|minutes?|s|secs?|seconds?)\\b|:)(?:,?\\s*(\\d{4})\\b)?")))

(def ^:private day-month-re
  (re-pattern (str "(?i)\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+(" month-re-part ")\\.?(?:,?\\s*(\\d{4})\\b)?")))

(defn- month-day
  [s]
  (or (when-let [[_ y mo d] (re-find #"\b(\d{4})-(\d{2})-(\d{2})\b" s)] [(parse-long mo) (parse-long d) (parse-long y)])
      (when-let [[_ mo d y] (re-find month-day-re s)]
        [(months (subs (str/lower-case mo) 0 3)) (parse-long d) (some-> y parse-long)])
      (when-let [[_ d mo y] (re-find day-month-re s)]
        [(months (subs (str/lower-case mo) 0 3)) (parse-long d) (some-> y parse-long)])))

(defn- relative-ms
  [s]
  (when-let [[_ body] (re-find #"(?i)\bin\s+((?:\d+\s*(?:d|days?|h|hours?|hrs?|m|min|mins|minutes?)\b[\s,and]*)+)" s)]
    (reduce (fn [acc [_ n unit]]
              (when acc
                (when-let [v (parse-long n)]
                  (try (+ acc (* v ({"d" 86400000 "h" 3600000 "m" 60000} (str/lower-case unit))))
                       (catch ArithmeticException _ nil)))))
            0
            (re-seq #"(?i)(\d+)\s*(d|h|m)" body))))

(defn- reset-clause
  [text]
  (some-> (re-find #"(?i)\b(?:resets?|try again|available again|back)\b(?:\s+(?:at|on))?\s+(.*)" text)
          second
          (str/replace #"(?i)\b(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec|mon|tue|tues|wed|thu|thurs|fri|sat|sun)\.\s+" "$1 ")
          (str/split #"\s+·\s+|\.\s|\n")
          first))

(defn- ->ms [^ZonedDateTime t] (.toEpochMilli (.toInstant t)))

(defn reset-at
  "When the limit TEXT describes resets, as epoch ms, read against NOW (epoch
  ms) in ZONE (a ZoneId, used unless TEXT names one), or nil when it says
  nothing that parses. A time alone is its next occurrence, a weekday the next
  such day, a date without a year this year's unless that is long past."
  [text now zone]
  (let [text (str text)]
    (if-let [[_ epoch] (re-find #"\|\s*(\d{10,13})\b" text)]
      (let [n (parse-long epoch)] (if (< n 100000000000) (* 1000 n) n))
      (when-let [clause (reset-clause text)]
        (let [zone (zone-of text zone)
              here (ZonedDateTime/ofInstant (Instant/ofEpochMilli now) zone)
              today (.toLocalDate here)
              time (clock-time clause)
              date (month-day clause)
              wd (when-let [[_ w] (re-find weekday-re clause)]
                   (weekdays (subs (str/lower-case w) 0 3)))
              tomorrow? (re-find #"(?i)\btomorrow\b" clause)
              ;; In a fall-back overlap the wall clock happens twice: take the
              ;; second time once the first has passed.
              at (fn [^LocalDate d]
                   (let [t (ZonedDateTime/of d (or time LocalTime/MIDNIGHT) zone)]
                     (let [t2 (.plusHours t 1)]
                       (if (and (not (.isAfter t here)) (= (.toLocalDateTime t) (.toLocalDateTime t2))) t2 t))))]
          (cond
            date (let [[mo d y] date
                       mk #(try (at (LocalDate/of (int %) (int mo) (int d))) (catch Exception _ nil))
                       t (mk (or y (.getYear today)))]
                   (some-> (if (and t (nil? y) (.isBefore t (.minusDays here 2))) (mk (inc (.getYear today))) t) ->ms))
            wd (let [d (.with today (TemporalAdjusters/nextOrSame wd))
                     t (at d)]
                 (->ms (if (.isAfter t here) t (at (.plusWeeks d 1)))))
            tomorrow? (->ms (at (.plusDays today 1)))
            time (let [t (at today)]
                   (->ms (if (.isAfter t here) t (at (.plusDays today 1)))))
            :else (when-let [ms (relative-ms clause)]
                    (try (+ now ms) (catch ArithmeticException _ nil)))))))))

(defn- window-reset
  [windows]
  (some->> (vals windows)
           (filter #(and (number? (:utilization %)) (>= (:utilization %) 1.0) (number? (:resetsAt %))))
           (map #(let [r (long (:resetsAt %))] (if (< r 100000000000) (* 1000 r) r)))
           seq (apply max)))

(def max-pause-ms
  "The furthest a reset may lie ahead to be believed: a weekly limit and a day."
  (* 8 86400000))

(defn classify
  "What the failure TEXT means at NOW (epoch ms) in ZONE: {:kind :limit
  :window :until} for a usage limit, :until nil when no reset time parses
  from TEXT or the used-up window in WINDOWS; {:kind :transient} for one to
  retry; nil otherwise."
  [text & {:keys [now zone windows] :or {zone (ZoneId/systemDefault)}}]
  (let [text (str text) now (or now (System/currentTimeMillis))]
    (cond (re-find limit-re text)
          (let [until (or (reset-at text now zone) (window-reset windows))]
            {:kind :limit :window (window text)
             :until (when (and until (< (- now 300000) until (+ now max-pause-ms))) until)})
          (re-find transient-re text) {:kind :transient})))

(defn clock
  "MS as the person reads it in ZONE: 15:20 today, else Fri 28 Nov 15:20."
  ([ms] (clock ms (ZoneId/systemDefault) (System/currentTimeMillis)))
  ([ms zone now]
   (let [t (ZonedDateTime/ofInstant (Instant/ofEpochMilli ms) zone)
         today (.toLocalDate (ZonedDateTime/ofInstant (Instant/ofEpochMilli now) zone))]
     (.format t (java.time.format.DateTimeFormatter/ofPattern (if (= today (.toLocalDate t)) "HH:mm" "EEE d MMM HH:mm")
                                                              java.util.Locale/ENGLISH)))))

(defn label
  "The limit WINDOW as words: 5-hour limit, weekly limit, Opus limit, usage limit."
  [window]
  (let [w (cond (keyword? window) (name window)
                (string? window) window
                :else nil)
        w (case (some-> w str/lower-case)
            "five-hour" "5-hour"
            "5h" "5-hour"
            w)]
    (str (or (not-empty w) "usage") " limit")))

(defn model-family
  "Provider family keyword for MODEL string (:claude, :agy, :codex, :openrouter, :other)."
  [model]
  (let [s (str/lower-case (str model))]
    (cond
      (str/starts-with? s "claude/") :claude
      (or (str/starts-with? s "agy/") (str/includes? s "gemini")) :agy
      (str/starts-with? s "codex/") :codex
      (str/starts-with? s "openrouter/") :openrouter
      :else :other)))

(def ^:private default-failover-pool
  ["claude/claude-opus-5-6" "agy/gemini-4-neon-high" "agy/gemini-4-neon-medium" "claude/claude-sonnet-5-5"])

(defn failover-model
  "Pick the first healthy alternate-family model from POLICY's :worker-models
  (or default pool) when CURRENT-MODEL hits a provider usage limit, avoiding
  same-family and fable models. Returns nil when no alternate family is available."
  [current-model policy]
  (let [cur-fam (model-family current-model)
        pool (or (not-empty (:worker-models policy)) default-failover-pool)]
    (first
     (for [m pool
           :let [fam (model-family m)]
           :when (and (not= fam :other)
                      (not= fam cur-fam)
                      (not (str/includes? (str/lower-case (str m)) "fable")))]
       m))))
