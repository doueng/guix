(ns voice-os
  "Pure routing, confirmation, speech normalization, chunking, and PipeWire
  volume-ducking helpers for the local Voice OS loop (eko + tala + varv + spejare)."
  (:require [clojure.string :as str]))

(def ^:private secret-patterns
  [#"(?i)\b(?:authorization\s*:\s*)?(?:bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}"
   #"(?i)\b(?:[\w-]*[-_])?(?:password|passwd|token|api[-_]?key|secret)\s*(?:=|:)\s*(?:\"[^\"]*\"|'[^']*'|[^\s,;]+)"
   #"\b(?:sk|pk|rk)-[A-Za-z0-9_-]{16,}"
   #"\bgh[pousr]_[A-Za-z0-9]{20,}"
   #"\bgithub_pat_[A-Za-z0-9_]{20,}"
   #"\bxox[a-z]-[A-Za-z0-9-]{10,}"
   #"\bAKIA[0-9A-Z]{16}\b"
   #"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+"])

(defn redact-spoken
  "Replace secret-looking values so they are never spoken aloud or stored in
  confirmation summaries."
  [s]
  (reduce #(str/replace %1 %2 "redacted secret") (str s) secret-patterns))

(defn spelled-out
  "Normalize text for Kokoro TTS (`tala`): strip fenced code blocks, markdown
  markup, raw URLs, control characters, and secrets; pronounce dotted versions
  naturally (e.g. 1.2.3 -> 1 point 2 point 3)."
  [s]
  (-> (str s)
      redact-spoken
      (str/replace #"(?s)```.*?```" " code block. ")
      (str/replace #"\[([^\]]+)\]\([^)]+\)" "$1")
      (str/replace #"https?://(?:www\.)?([^/\s]+)[^\s]*" "$1")
      (str/replace #"`([^`]*)`" "$1")
      (str/replace #"(?m)^\s*#{1,6}\s+" "")
      (str/replace #"(?m)^\s*[-*+]\s+" "")
      (str/replace #"[\*_~]+" "")
      (str/replace #"(?:(?<=\bv)|(?<![\p{L}\p{N}_]))\d+(?:\.\d+){2,}\b" #(str/replace % "." " point "))
      (str/replace #"\p{Cntrl}+" " ")
      (str/replace #"\s+" " ")
      str/trim))

(defn- split-long-piece
  [s limit]
  (loop [rem (str/trim s) acc []]
    (if (<= (count rem) limit)
      (if (str/blank? rem) acc (conj acc rem))
      (let [window (subs rem 0 limit)
            cut (or (some-> (str/last-index-of window ", ") (+ 1))
                    (some-> (str/last-index-of window "; ") (+ 1))
                    (str/last-index-of window " ")
                    limit)
            cut (if (pos? cut) cut limit)
            head (str/trim (subs rem 0 cut))
            tail (str/trim (subs rem cut))]
        (recur tail (if (str/blank? head) acc (conj acc head)))))))

(defn prose-chunks
  "Split text into ordered speech chunks for fast time-to-first-audio in `tala`
  and clean barge-in boundaries. First chunk is capped at FIRST-MAX (default 90),
  subsequent chunks at CHUNK-MAX (default 180)."
  ([text] (prose-chunks text 90 180))
  ([text first-max chunk-max]
   (let [clean (spelled-out text)]
     (if (str/blank? clean)
       []
       (let [sentences (->> (str/split clean #"(?<=[.!?])\s+")
                            (map str/trim)
                            (remove str/blank?))]
         (loop [[sent & more] sentences
                acc []
                cur ""]
           (let [cap (if (empty? acc) first-max chunk-max)]
             (cond
               (nil? sent)
               (if (str/blank? cur) acc (conj acc cur))

               (> (count sent) cap)
               (let [acc (if (str/blank? cur) acc (conj acc cur))
                     parts (split-long-piece sent (if (empty? acc) first-max chunk-max))]
                 (recur more (into acc parts) ""))

               (str/blank? cur)
               (recur more acc sent)

               (<= (+ (count cur) 1 (count sent)) cap)
               (recur more acc (str cur " " sent))

               :else
               (recur more (conj acc cur) sent)))))))))

(defn- normalize-cmd [s]
  (-> (str s)
      str/lower-case
      (str/replace #"[^\p{L}\p{N}\s'-]" " ")
      (str/replace #"\s+" " ")
      str/trim))

(def ^:private hush-phrases
  #{"stop" "quiet" "hush" "silence" "shut up" "be quiet" "never mind" "nevermind" "cancel" "cancel that" "stop talking"})

(def ^:private yes-phrases
  #{"yes" "yeah" "yep" "confirm" "confirmed" "go ahead" "proceed" "do it" "yes please" "yes do it" "approve"})

(def ^:private no-phrases
  #{"no" "nope" "nah" "abort" "cancel" "don't" "dont" "do not" "stop" "never mind" "nevermind"})

(def ^:private destructive-re
  #"(?i)(?:\brm\s+-[a-z]*[rf]|\b(?:delete|wipe|format|erase|purge|destroy|reboot|poweroff|power\s+off|shutdown|shut\s+down|drop\s+table|truncate|kill\s+all|force[\s-]+push|reset\s+--?hard)\b)")

(def ^:private annotate-re
  #"(?i)^(?:spejare\s+)?(?:annotate|circle|ring|highlight|outline|box|point\s+at|arrow\s+to)\b\s*(.*)$")

(def ^:private status-phrases
  #{"status" "system status" "voice status" "what's running" "whats running" "how is the system"})

(defn destructive?
  [text]
  (boolean (re-find destructive-re (str text))))

(defn confirmation-answer
  [text]
  (let [n (normalize-cmd text)]
    (cond
      (yes-phrases n) :yes
      (no-phrases n) :no
      :else nil)))

(def default-confirm-ttl-ms 30000)

(defn route-utterance
  "Pure router for a spoken utterance. Returns an action map:
    {:action :noop}
    {:action :hush :clear-pending true}
    {:action :confirmed :intent {...} :clear-pending true}
    {:action :cancelled :clear-pending true :reply \"Cancelled.\"}
    {:action :annotate :prompt str}
    {:action :status}
    {:action :confirm-needed :pending {...} :reply str}
    {:action :varv :text str}"
  [text {:keys [pending now-ms ttl-ms] :or {now-ms 0 ttl-ms default-confirm-ttl-ms}}]
  (let [raw (str/trim (str text))
        norm (normalize-cmd raw)
        pending-live (when (and (map? pending)
                                (:intent pending)
                                (number? (:at-ms pending))
                                (<= 0 (- now-ms (:at-ms pending)) ttl-ms))
                       pending)]
    (cond
      (str/blank? raw)
      {:action :noop}

      (and pending-live (= :yes (confirmation-answer raw)))
      {:action :confirmed :intent (:intent pending-live) :clear-pending true}

      (and pending-live (= :no (confirmation-answer raw)))
      {:action :cancelled :clear-pending true :reply "Cancelled."}

      (hush-phrases norm)
      {:action :hush :clear-pending true}

      (status-phrases norm)
      {:action :status}

      (re-matches annotate-re raw)
      {:action :annotate :prompt raw}

      (destructive? raw)
      (let [summary (spelled-out raw)]
        {:action :confirm-needed
         :pending {:intent {:action :varv :text raw}
                   :summary summary
                   :at-ms now-ms}
         :reply (str "Confirm: " summary ". Say yes to proceed, or no to cancel.")})

      :else
      {:action :varv :text raw})))

(defn parse-wpctl-volume
  "Parse `wpctl get-volume @DEFAULT_AUDIO_SINK@` stdout, e.g.
  `Volume: 0.45` or `Volume: 0.45 [MUTED]` -> {:volume 0.45 :muted false}."
  [out]
  (when-let [[_ v muted] (re-find #"Volume:\s*([0-9]+(?:\.[0-9]+)?)(?:\s+\[(MUTED)\])?" (str out))]
    {:volume (Double/parseDouble v)
     :muted (boolean muted)}))

(defn duck-target
  "Compute ducked linear volume from original volume (clamped into [0.05, vol])."
  ([vol] (duck-target vol 0.25))
  ([vol factor]
   (if (and (number? vol) (pos? vol))
     (let [v (double vol)
           f (double factor)]
       (min v (max 0.05 (* v f))))
     0.0)))
