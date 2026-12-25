(ns spejare.local
  "The part that needs no model: what a prompt asks to be drawn or done, and
  which window it names. Deterministic, so it is also the fallback when no API
  key is set."
  (:require [clojure.string :as str]
            [spejare.keys :as keys]))

(defn words [s] (re-seq #"[\p{L}\p{N}]+" (str/lower-case (str s))))

(def filler
  "Words that say what to do with a thing, not which thing."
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

(defn window-at
  "The topmost element at X Y, or nil."
  [{:keys [elements]} [px py]]
  (last (filter (fn [{:keys [x y w h]}] (and (<= x px (+ x w -1)) (<= y py (+ y h -1)))) elements)))

(def ^:private quoted
  ;; An apostrophe inside a word is no quote; a quote left open runs to the end.
  #"\"[^\"]*(?:\"|$)|“[^”]*(?:”|$)|(?<![\p{L}\p{N}])'[^']*'(?![\p{L}\p{N}])")

(defn quotes
  "The quoted parts of S, quote marks included."
  [s]
  (re-seq quoted (str s)))

(defn pointed-at
  "What a prompt that only points (this, here, under the cursor, where I
  pointed) means on OBS: the topmost window under the cursor, with the cursor
  as :at, or the cursor's own place where no window is. Nil when the prompt
  names or counts something, or the cursor is unknown."
  [prompt {[cx cy] :cursor :as obs}]
  (let [ws (set (words prompt))
        pointer #{"cursor" "pointer" "mouse"}
        points? (or (some ws ["this" "here" "pointed" "pointing"])
                    (and (some ws ["under" "at"]) (some ws pointer)))
        extra (into pointer ["here" "pointed" "pointing" "under" "what" "thing" "one" "i" "m" "am"])]
    (when (and cx cy points?
               (empty? (quotes prompt))
               (not-any? ws ["every" "all" "each" "focused" "active" "current"])
               (every? #(or (filler %) (extra %)) ws))
      (if-let [w (window-at obs [cx cy])]
        (assoc w :at [cx cy])
        {:x cx :y cy}))))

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

(def ^:private separator #";|(?i),?\s+then\s+(?=(?:click|move|type|press)\b)")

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
      "type" (when-let [ks (keys/text arg)] {:do :type :keys ks :label (str "type " (pr-str arg))})
      "press" (when-let [k (keys/chord arg)]
                {:do :press :keys [k] :label (str "press " (str/lower-case arg))
                 :kind (if (keys/enter? k) :form-submit :key-chord)})
      nil)))

(defn steps
  "PROMPT as control steps, or nil when any part is not one."
  [prompt]
  (let [parts (->> (str/split (str prompt) separator) (map str/trim) (remove str/blank?))
        parsed (map step parts)]
    (when (and (seq parsed) (every? some? parsed))
      (vec parsed))))

(def ^:private leading-filler
  #"(?i)^\s*(?:hey[,.]?\s+spejare|okay|ok|um+|uh+)(?![\p{L}\p{N}_'-])[\s,.!…]*")

(def ^:private correction
  ;; The pause, heard as punctuation, tells \"X, actually Y\" from a name
  ;; that has the word in it.
  #"(?i)[,.…–—]\s*(?:actually|i\s+mean|no,?\s+wait)(?![\p{L}\p{N}_'-])(?:[\s,.…]+(?:actually|i\s+mean|no,?\s+wait)(?![\p{L}\p{N}_'-]))*[\s,.…]*")

(defn- after-correction
  "What follows the first correction outside quotes in S, or nil."
  [s]
  (let [masked (str/replace s quoted #(apply str (repeat (count %) "_")))
        [x y] (str/split masked correction 2)]
    (when-not (or (str/blank? x) (str/blank? y))
      (subs s (- (count s) (count y))))))

(def ^:private openings
  "How a step to do and a mark to draw begin."
  [#"(?i)^\s*(?:click|move|type|press)(?![\p{L}\p{N}_'-])"
   #"(?i)^\s*(?:draw\s+)?(?:an?\s+)?(?:circle|ring|box|outline|highlight|arrow|point|label|name|tag|mark)(?:\s+(?:around|at|to))?(?![\p{L}\p{N}_'-])"])

(defn- as-begun
  "The correction Y of X, begun as X was unless it says itself what to do. Only
  the same sort of opening counts, as `click budget, actually box office` is no
  box to draw."
  [x y]
  (let [[opening begun] (some #(when-let [m (re-find % x)] [% m]) openings)]
    (if (and opening (not (re-find opening y)))
      (str begun " " (str/triml y))
      y)))

(defn- unfilled [s]
  (let [t (str/replace-first s leading-filler "")]
    (if (or (= s t) (str/blank? t)) s (recur t))))

(defn- tidy [part]
  (loop [s (unfilled part)]
    (if-let [y (when-not (re-find #"(?i)^\s*type(?![\p{L}\p{N}])" s) (after-correction s))]
      (recur (as-begun s (unfilled y)))
      s)))

(defn spoken
  "S, as it was said, without the fillers that open a step and with `X,
  actually Y` as Y, begun as X was. A correction replaces its own step only. Quoted text and
  the text of a type step stay as they are."
  [s]
  (if (some #(re-find separator %) (quotes s))
    ;; `steps` splits inside quotes, so whose text this is cannot be told.
    s
    (let [parts (map tidy (str/split s separator -1))]
      (apply str (interleave parts (concat (re-seq separator s) [""]))))))
