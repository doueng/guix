(ns varv.limits-property-test
  "varv.limits/classify over generated failure texts. A usage-limit message
  is a limit whose window and reset come back as written: the same wall
  clock in the zone it names, else the session's, at its next occurrence;
  an epoch or a relative wait exactly. A transient failure is never a limit,
  and no text throws or yields a reset outside the window varv believes."
  (:require [varv.gens.limits :as gens]
            [varv.limits :as limits]
            [varv.props :as props]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop])
  (:import (java.time Instant ZoneId ZonedDateTime)))

(defn- wall-clock [ms zone]
  (str (.toLocalDateTime (ZonedDateTime/ofInstant (Instant/ofEpochMilli ms) (ZoneId/of zone)))))

(defn- limit-problem
  "What classify gets wrong about generated limit message C, or nil."
  [{:keys [text now zone real-zone window style want want-ms]}]
  (let [{:keys [kind until] w :window} (limits/classify text :now now :zone (ZoneId/of zone))]
    (props/reached! style)
    (props/reached! (keyword (str "window-" (or window "nil"))))
    (cond (not= :limit kind) [:not-a-limit kind]
          (not= window w) [:window w]
          (nil? until) [:no-reset]
          (not (< (- now 300000) until (+ now limits/max-pause-ms))) [:until-out-of-bounds until]
          want-ms (when (not= want-ms until) [:reset-ms until])
          (not= want (wall-clock until (or real-zone zone))) [:reset (wall-clock until (or real-zone zone))]
          (<= until now) [:reset-not-ahead until])))

(deftest property-a-limit-message-names-its-window-and-reset
  (props/check "limit messages" 400 (prop/for-all [c gens/gen-limit] (nil? (limit-problem c)))
               :explain limit-problem
               :reach #{:twelve :twenty-four :month-day :abbrev-period-month-day :ordinal-month-day
                        :day-month :weekday :iso :relative :epoch :epoch-ms :tomorrow
                        :window-5-hour :window-weekly :window-Opus :window-Sonnet :window-nil}))

(deftest property-a-transient-failure-is-retried-not-paused
  (props/check "transient failures" 200
               (prop/for-all [t gens/gen-transient]
                 (let [r (limits/classify t)]
                   (props/reached! :status-code (boolean (re-find #"\b(?:429|529|50[0234])\b" t)))
                   (props/reached! :text-phrase (not (re-find #"\b(?:429|529|50[0234])\b" t)))
                   (= {:kind :transient} r)))
               :reach #{:status-code :text-phrase}))

(deftest property-other-failures-classify-as-nil
  (props/check "other failures" 200
               (prop/for-all [t gens/gen-other
                              now (gen/large-integer* {:min 1767225600000 :max 1893456000000})]
                 (let [r (limits/classify t :now now)]
                   (props/reached! :classified-nil (nil? r))
                   (nil? r)))
               :reach #{:classified-nil}))

(deftest property-adversarial-and-boundary-limits-never-throw-and-keep-bounds
  (props/check "adversarial and boundary limits" 300
               (prop/for-all [t (gen/one-of [gens/gen-adversarial-limit gen/string])
                              now (gen/large-integer* {:min 1767225600000 :max 1893456000000})
                              offset (gen/elements [-300001 -300000 -299999 0 1 (- limits/max-pause-ms 1) limits/max-pause-ms (+ limits/max-pause-ms 1)])
                              use-window? gen/boolean]
                 (let [target (+ now offset)
                       windows (when use-window? {:w {:utilization 1.0 :resetsAt target}})
                       {:keys [kind until]} (limits/classify t :now now :zone (ZoneId/of "UTC") :windows windows)
                       in-window? (< (- now 300000) target (+ now limits/max-pause-ms))]
                   (props/reached! :got-limit (= :limit kind))
                   (props/reached! :got-nil-until (and (= :limit kind) (nil? until)))
                   (props/reached! :got-valid-until (and (= :limit kind) (some? until)))
                   (props/reached! :window-in-bounds (and use-window? (= :limit kind) in-window? (some? until)))
                   (props/reached! :window-out-of-bounds (and use-window? (= :limit kind) (not in-window?) (nil? until)))
                   (and (or (nil? until) (< (- now 300000) until (+ now limits/max-pause-ms)))
                        ;; Adversarial false positives must NOT parse a reset time
                        (if (some #(str/includes? t %) ["99999999999999999999" "month" "monitor" "friendly" "satisfied" "may 15 minutes" "0pm" "0am" "15am" "25:99" "Feb 30"])
                          (nil? (limits/reset-at t now (ZoneId/of "UTC")))
                          true)
                        ;; Nov. 28 MUST parse a reset time
                        (if (str/includes? t "Nov. 28")
                          (some? (limits/reset-at t now (ZoneId/of "UTC")))
                          true))))
               :reach #{:got-limit :got-nil-until :got-valid-until :window-in-bounds :window-out-of-bounds}))

(deftest property-clock-and-label-format-cleanly
  (props/check "clock and label" 200
               (prop/for-all [now (gen/large-integer* {:min 1767225600000 :max 1893456000000})
                              delta (gen/one-of [(gen/choose 0 3600000) (gen/choose 86400000 (* 7 86400000))])
                              zone (gen/elements gens/zones)
                              w (gen/elements [nil "5-hour" "weekly" "Opus" "Sonnet"])]
                 (let [z (ZoneId/of zone)
                       ms (+ now delta)
                       s (limits/clock ms z now)
                       same-day? (= (.toLocalDate (ZonedDateTime/ofInstant (Instant/ofEpochMilli now) z))
                                    (.toLocalDate (ZonedDateTime/ofInstant (Instant/ofEpochMilli ms) z)))
                       lbl (limits/label w)]
                   (props/reached! :clock-same-day same-day?)
                   (props/reached! :clock-other-day (not same-day?))
                   (props/reached! :label-nil (nil? w))
                   (and (if same-day?
                          (boolean (re-matches #"\d{2}:\d{2}" s))
                          (boolean (re-matches #"[A-Z][a-z]{2} \d{1,2} [A-Z][a-z]{2} \d{2}:\d{2}" s)))
                        (= lbl (str (or w "usage") " limit")))))
               :reach #{:clock-same-day :clock-other-day :label-nil}))

(deftest the-messages-the-person-sees
  ;; 12:00 UTC on Wednesday 25 November 2026.
  (let [now (.toEpochMilli (Instant/parse "2026-11-25T12:00:00Z"))
        at (fn [text] (some-> (:until (limits/classify text :now now :zone (ZoneId/of "UTC"))) Instant/ofEpochMilli str))]
    (is (= "2026-11-25T15:20:00Z" (at "Claude Code: You've hit your 5-hour limit · resets 3:20pm (Europe/London)")))
    (is (= "2026-11-28T14:00:00Z" (at "You've hit your weekly limit · resets Nov 28, 9am (America/New_York)")))
    (is (= "2026-11-30T09:00:00Z" (at "You've hit your Opus limit · resets Monday 9am (Europe/London)")))
    (is (= "2026-11-26T11:00:00Z" (at "You've hit your limit · resets 11am (Europe/London)")) "a past time today is tomorrow's")
    (is (nil? (at "You've hit your limit")) "no reset: the controller probes")
    (is (= "5-hour" (:window (limits/classify "You've hit your 5-hour limit · resets 3:20pm (Europe/London)"))))
    (is (= (+ now 3600000)
           (:until (limits/classify "You've hit your limit" :now now
                                    :windows {:five_hour {:utilization 1.0 :resetsAt (quot (+ now 3600000) 1000)}
                                              :seven_day {:utilization 0.4 :resetsAt (quot (+ now 86400000) 1000)}})))
        "without a reset in the text, the used-up rate-limit window's")))
