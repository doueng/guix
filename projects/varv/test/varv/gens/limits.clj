(ns varv.gens.limits
  "Generators for varv.limits-property-test: usage-limit messages as Claude
  Code and Codex word them, each with the reset it names, and transient
  failures. Agents may rewrite this file to explore more of varv.limits; the
  properties stay in the test file."
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen])
  (:import (java.time Instant ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)
           (java.util Locale)))

(def zones ["Europe/London" "America/New_York" "Asia/Tokyo" "UTC" "Australia/Sydney" "America/Los_Angeles" "Asia/Kolkata"])

(def windows
  "[how the message names the window, the window classify should read]"
  [["You've hit your 5-hour limit" "5-hour"]
   ["You've hit your five-hour limit" "5-hour"]
   ["You've hit your session limit" "5-hour"]
   ["You've hit your weekly limit" "weekly"]
   ["You've hit your 7-day usage limit" "weekly"]
   ["You've hit your Opus limit" "Opus"]
   ["You've hit your Sonnet limit" "Sonnet"]
   ["You've hit your limit" nil]
   ["5-hour limit reached" "5-hour"]
   ["Claude usage limit reached" nil]
   ["You've reached your weekly limit" "weekly"]
   ["Out of extra usage" nil]])

(defn- fmt [^ZonedDateTime t pattern] (.format t (DateTimeFormatter/ofPattern pattern Locale/ENGLISH)))

(defn- twelve [^ZonedDateTime t]
  (str (fmt t (if (zero? (.getMinute t)) "h" "h:mm")) (str/lower-case (fmt t "a"))))

(defn- ordinal [d]
  (str d (cond (#{11 12 13} (mod d 100)) "th"
               (= 1 (mod d 10)) "st"
               (= 2 (mod d 10)) "nd"
               (= 3 (mod d 10)) "rd"
               :else "th")))

(def renders
  "How a reset at T is written, by the furthest ahead it can be and stay
  unambiguous (even across a 23-hour DST spring-forward day)."
  {:twelve {:max-min 1379 :f twelve}
   :twelve-upper {:max-min 1379 :f #(str (fmt % (if (zero? (.getMinute %)) "h" "h:mm")) " " (fmt % "a"))}
   :twenty-four {:max-min 1379 :f #(fmt % "HH:mm")}
   :month-day {:max-min (* 7 1439) :f #(str (fmt % "MMM d") ", " (twelve %))}
   :abbrev-period-month-day {:max-min (* 7 1439) :f #(str (fmt % "MMM") ". " (.getDayOfMonth %) ", " (twelve %))}
   :ordinal-month-day {:max-min (* 7 1439) :f #(str (fmt % "MMMM") " " (ordinal (.getDayOfMonth %)) " at " (twelve %))}
   :day-month {:max-min (* 7 1439) :f #(str (fmt % "d MMM") " at " (fmt % "HH:mm"))}
   :weekday {:max-min 8579 :f #(str (fmt % "EEEE") " " (twelve %))}
   :iso {:max-min (* 7 1439) :f #(str (fmt % "yyyy-MM-dd") " " (fmt % "HH:mm"))}})

(def ^:private boundary-nows
  "Interesting anchor timestamps: normal range, year-end rollover, and DST transitions."
  [(.toEpochMilli (Instant/parse "2026-12-30T22:00:00Z"))
   (.toEpochMilli (Instant/parse "2026-12-31T23:30:00Z"))
   (.toEpochMilli (Instant/parse "2026-03-29T00:30:00Z"))
   (.toEpochMilli (Instant/parse "2026-10-25T00:30:00Z"))])

(def gen-limit
  "{:text :now :zone :window :style :want}: a limit message that names WANT, the wall
  clock of its reset in ZONE as a LocalDateTime string, or :epoch / :epoch-ms / :relative
  ms in WANT-MS."
  (gen/let [now (gen/frequency [[3 (gen/large-integer* {:min 1767225600000 :max 1893456000000})]
                                [1 (gen/elements boundary-nows)]])
            zone (gen/elements zones)
            [prefix window] (gen/elements windows)
            style (gen/elements (concat (keys renders) [:relative :epoch :epoch-ms :tomorrow]))
            named-zone? gen/boolean
            sep (gen/elements [" · resets " " · resets at " ". Your limit resets " " | resets "])
            minutes (gen/choose 1 (get-in renders [style :max-min] 4000))]
    (let [z (ZoneId/of zone)
          here (.truncatedTo (ZonedDateTime/ofInstant (Instant/ofEpochMilli now) z) ChronoUnit/MINUTES)
          t (if (= :tomorrow style)
              (let [d (.plusDays (.toLocalDate here) 1)]
                (ZonedDateTime/of d (.toLocalTime (.plusMinutes here (mod minutes 1440))) z))
              (.plusMinutes here minutes))
          want-ms (.toEpochMilli (.toInstant t))]
      (case style
        :relative {:text (str prefix ". Try again in " (quot minutes 60) "h " (mod minutes 60) "m.")
                   :now now :zone zone :window window :style style :want-ms (+ now (* 60000 minutes))}
        :epoch {:text (str "Claude AI usage limit reached|" (quot want-ms 1000))
                :now now :zone zone :window nil :style style :want-ms (* 1000 (quot want-ms 1000))}
        :epoch-ms {:text (str "Claude AI usage limit reached|" want-ms)
                   :now now :zone zone :window nil :style style :want-ms want-ms}
        :tomorrow {:text (str prefix sep "tomorrow at " (twelve t) (when named-zone? (str " (" zone ")")))
                   :now now :zone (if named-zone? "UTC" zone) :real-zone zone :window window :style style
                   :want (str (.toLocalDateTime t))}
        {:text (str prefix sep ((get-in renders [style :f]) t) (when named-zone? (str " (" zone ")")))
         :now now :zone (if named-zone? "UTC" zone) :real-zone zone :window window :style style
         :want (str (.toLocalDateTime t))}))))

(def ^:private transient-prefixes
  ["Claude Code: " "API Error: " "HTTP " "Codex error: " "upstream: " ""])

(def ^:private transient-cores
  ["429" "529" "500" "502" "503" "504" "overloaded" "Overloaded" "rate_limit" "rate-limit" "rate limit"
   "too many requests" "Internal server error" "Service Unavailable" "Bad Gateway" "Gateway Timeout"
   "Request timed out" "Connection error" "connection reset" "connection refused" "ECONNRESET" "socket hang up"])

(def ^:private transient-suffixes
  ["" "." " — retrying" " {\"type\":\"overloaded_error\"}" " (temporary)" " after 30s"])

(def gen-transient
  "Compositional transient failure texts with nothing about a usage limit."
  (gen/let [pre (gen/elements transient-prefixes)
            core (gen/elements transient-cores)
            suf (gen/elements transient-suffixes)]
    (str pre core suf)))

(def gen-adversarial-limit
  "Limit messages with tricky/malformed reset clauses that must never throw or misparse."
  (gen/let [[prefix _] (gen/elements windows)
            tail (gen/elements ["resets in 99999999999999999999m"
                                "resets in 99999999999999999999d"
                                "resets month"
                                "resets monitor"
                                "resets friendly"
                                "resets satisfied"
                                "resets in may 15 minutes"
                                "resets at 0pm"
                                "resets at 0am"
                                "resets at 15am"
                                "resets at 25:99"
                                "resets Feb 30 at 3pm"
                                "resets Nov. 28 at 3pm"
                                "resets soon"
                                ""])]
    (str prefix (when (seq tail) (str " · " tail)))))

(def gen-other
  "Failures that are neither usage limit nor transient."
  (gen/one-of [(gen/elements ["Claude Code: prompt is too long" "Claude Code exited with code 1" "Unknown command /x"
                              "The reply hit the model's output limit" "context window exceeded"
                              "Syntax error reading source at (core.clj:12:3)" "Permission denied"])
               (gen/fmap #(str "error: " %) (gen/vector-distinct (gen/elements ["alpha" "beta" "gamma" "delta" "ok" "fail" "nil"]) {:min-elements 1 :max-elements 4}))]))
