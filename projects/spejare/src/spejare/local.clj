(ns spejare.local
  "The part that needs no model: what a prompt asks to be drawn or done, and
  which window it names. Deterministic, so it is also the fallback when no API
  key is set."
  (:require [clojure.string :as str]
            [spejare.keys :as keys]))

(defn- words [s] (re-seq #"[\p{L}\p{N}]+" (str/lower-case (str s))))

(def ^:private filler
  (set (words "a an the this that and of on in at to my me please window windows app pane
               circle ring round box outline highlight show find point arrow label name tag mark
               click press where is it draw around every all each focused active current")))

(defn shape-of
  "The annotation a prompt asks for; a box when it does not say."
  [prompt]
  (let [ws (set (words prompt))]
    (cond
      (some ws ["circle" "ring" "round"]) :ring
      (some ws ["arrow" "point"]) :arrow
      (some ws ["label" "name" "tag"]) :label
      :else :box)))

(defn literal-rect
  "The place a prompt gives in numbers, `X,Y` or `X,Y WxH`, or nil."
  [prompt]
  (when-let [[_ x y w h] (re-find #"(?<![\w-])(\d{1,5}),\s?(\d{1,5})(?:\s+(\d{1,5})x(\d{1,5}))?(?!\w)" (str prompt))]
    (cond-> {:x (parse-long x) :y (parse-long y)}
      w (assoc :w (parse-long w) :h (parse-long h)))))

(defn match-elements
  "The ELEMENTS a prompt names: every one for all/every/each, the focused one
  for this/focused/active/current, else those sharing the most words with it."
  [prompt elements]
  (let [asked (words prompt)
        named (remove filler asked)]
    (cond
      (seq named) (let [score (fn [e] (count (filter (set (words (str (:label e) " " (:class e)))) (distinct named))))
                        best (reduce max 0 (map score elements))]
                    (if (pos? best) (filterv #(= best (score %)) elements) []))
      (some #{"every" "all" "each"} asked) (vec elements)
      (some #{"this" "focused" "active" "current"} asked) (filterv :focused elements)
      :else [])))

;; ---------------------------------------------------------------- control steps

(def step-help
  "steps separated by ';' or 'then': click TARGET | move TARGET | type TEXT | press CHORD (TARGET is a window's name or X,Y)")

(def ^:private submits #"(?i)\b(submit|send|publish|post|confirm|delete|sign|apply|accept)\b")
(def ^:private pays #"(?i)\b(pay|payment|buy|purchase|checkout|order|subscribe)\b")

(defn- step [s]
  (let [[_ verb arg] (re-matches #"(?s)(?i)(click|move|type|press)\s+(.+)" s)
        verb (some-> verb str/lower-case)]
    (case verb
      "click" {:do :click :target arg
               :kind (cond (re-find pays arg) :payment-confirm
                           (re-find submits arg) :form-submit
                           :else :pointer-click)
               :amount (re-find #"[$€£]?\d+(?:\.\d\d)?(?:\s?(?:usd|eur|sek|gbp))?" (str/lower-case (or (second (re-find #"(?i)\bfor\s+(.+)" arg)) "")))}
      "move" {:do :move :target arg}
      ;; A newline would be an Enter nobody approved; keys/text has none.
      "type" (when-let [ks (keys/text arg)] {:do :type :keys ks})
      "press" (when-let [k (keys/chord arg)]
                {:do :press :keys [k] :label (str "press " (str/lower-case arg))
                 :kind (if (keys/enter? k) :form-submit :key-chord)})
      nil)))

(defn steps
  "PROMPT as control steps, or nil when any part is not one."
  [prompt]
  (let [parts (->> (str/split (str prompt) #";|(?i),?\s+then\s+(?=(?:click|move|type|press)\b)") (map str/trim) (remove str/blank?))
        parsed (map step parts)]
    (when (and (seq parsed) (every? some? parsed))
      (vec parsed))))
