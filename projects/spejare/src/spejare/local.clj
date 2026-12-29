(ns spejare.local
  (:require [clojure.string :as str]
            [spejare.keys :as keys]
            [spejare.risk :as risk]))

(defn words [s] (re-seq #"[\p{L}\p{N}]+" (str/lower-case (str s))))

(def filler
  (set (words "a an the this that and of on in at to my me please window windows app pane
               circle ring round box outline highlight show find point arrow label name tag mark
               click press where is it draw around every all each focused active current")))

(defn shape-of
  [prompt]
  (let [ws (set (words prompt))]
    (cond
      (some ws ["circle" "ring" "round"]) :ring
      (some ws ["arrow" "point"]) :arrow
      (some ws ["label" "name" "tag"]) :label
      :else :box)))

(defn literal-rect
  [prompt]
  (when-let [[_ x y w h] (re-find #"(?<![\w-])(\d{1,5}),\s?(\d{1,5})(?:\s+(\d{1,5})x(\d{1,5}))?(?!\w)" (str prompt))]
    (cond-> {:x (parse-long x) :y (parse-long y)}
      w (assoc :w (parse-long w) :h (parse-long h)))))

(defn window-at
  [{:keys [elements]} [px py]]
  (last (filter (fn [{:keys [x y w h]}] (and (<= x px (+ x w -1)) (<= y py (+ y h -1)))) elements)))

(def ^:private quoted
  #"\"[^\"]*(?:\"|$)|“[^”]*(?:”|$)|(?<![\p{L}\p{N}])'[^']*'(?![\p{L}\p{N}])")

(defn quotes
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

(defn named-window
  "The one window PROMPT asks for by name, when it says that it means a window
  (window, app, pane) and every other word it names is in that window's title
  or class. Such a prompt needs no model and no picture. Nil when it quotes
  text, names something no window holds, or fits several."
  [prompt elements]
  (let [asked (words prompt)
        named (distinct (remove filler asked))]
    (when (and (some #{"window" "windows" "app" "pane"} asked)
               (seq named)
               (empty? (quotes prompt))
               (not-any? #{"every" "all" "each"} asked))
      (let [holds? (fn [e] (every? (set (words (str (:label e) " " (:class e)))) named))
            [hit & more] (filter holds? elements)]
        (when (and hit (not more)) hit)))))

(def step-help
  "steps separated by ';' or 'then': click TARGET | move TARGET | type TEXT | press CHORD (TARGET is a window's name or X,Y)")

(def ^:private separator #";|(?i),?\s+then\s+(?=(?:click|move|type|press)\b)")

(defn- step [s]
  (let [[_ verb arg] (re-matches #"(?s)(?i)(click|move|type|press)\s+(.+)" s)
        verb (some-> verb str/lower-case)]
    (case verb
      "click" {:do :click :target arg :kind (risk/click-kind arg) :amount (risk/spoken-amount arg)}
      "move" {:do :move :target arg}
      "type" (when-let [ks (keys/text arg)] {:do :type :keys ks :label (str "type " (pr-str arg))})
      "press" (when-let [k (keys/chord arg)]
                {:do :press :keys [k] :label (str "press " (str/lower-case arg)) :kind (risk/key-kind k)})
      nil)))

(defn steps
  [prompt]
  (let [parts (->> (str/split (str prompt) separator) (map str/trim) (remove str/blank?))
        parsed (map step parts)]
    (when (and (seq parsed) (every? some? parsed))
      (vec parsed))))

(def ^:private leading-filler
  #"(?i)^\s*(?:hey[,.]?\s+spejare|okay|ok|um+|uh+)(?![\p{L}\p{N}_'-])[\s,.!…]*")

(def ^:private correction
  #"(?i)[,.…–—]\s*(?:actually|i\s+mean|no,?\s+wait)(?![\p{L}\p{N}_'-])(?:[\s,.…]+(?:actually|i\s+mean|no,?\s+wait)(?![\p{L}\p{N}_'-]))*[\s,.…]*")

(defn- after-correction
  [s]
  (let [masked (str/replace s quoted #(apply str (repeat (count %) "_")))
        [x y] (str/split masked correction 2)]
    (when-not (or (str/blank? x) (str/blank? y))
      (subs s (- (count s) (count y))))))

(def ^:private openings
  [#"(?i)^\s*(?:click|move|type|press)(?![\p{L}\p{N}_'-])"
   #"(?i)^\s*(?:draw\s+)?(?:an?\s+)?(?:circle|ring|box|outline|highlight|arrow|point|label|name|tag|mark)(?:\s+(?:around|at|to))?(?![\p{L}\p{N}_'-])"])

(defn- as-begun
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
    s
    (let [parts (map tidy (str/split s separator -1))]
      (apply str (interleave parts (concat (re-seq separator s) [""]))))))
