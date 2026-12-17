(ns socratic.guide
  "Guides: subjects written by hand as text, compiled to the subject EDN.
  A guide file is lines:

    # Chapter title            a new chapter
    ## Section title           a new section
    A sentence of prose.       one numbered line, cited as chapter.section.line
    ? A question               a question line, the ladder the tutor climbs
    @figure                    the lines up to @end are one diagram line
    + kind [a b..c] Front => Back   a starter card, refs by anchor

  Blank lines and lines starting ;; are skipped. A numbered line may end in
  {#name}, an anchor that cards cite; [a b..c] is anchor a, and the range
  from anchor b to anchor c. Cards name anchors, not numbers, so editing
  the text never breaks them."
  (:require [clojure.string :as str]
            [socratic.refs :as refs]
            [socratic.vocab :as vocab]))

(def ^:private anchor-re #"\s*\{#([a-z0-9-]+)\}\s*$")
(def ^:private figure-header-re #"\A@figure(?:\s+\{#([a-z0-9-]+)\})?\z")
(def ^:private guide-card-kinds (set (keys (:card-kinds (vocab/of {:kind :guide})))))

(defn- card-id [subject-id front]
  (let [k (-> front str/lower-case (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-|-$" ""))]
    (str subject-id ":" (subs k 0 (min 60 (count k))))))

(defn- fail [n msg] (throw (ex-info (str "line " n ": " msg) {:line n})))

(defn parse
  "The text, parts, units, anchors and raw cards of guide TEXT:
  {:parts [{:n :title}] :units [...] :lines [...] :anchors {name ref} :cards [...]}."
  [text]
  (loop [[[n l] & more] (map-indexed (fn [i l] [(inc i) l]) (str/split-lines text))
         st {:part 0 :unit 0 :line 0 :parts [] :units [] :lines [] :anchors {} :cards []}]
    (if (nil? l)
      (dissoc st :part :unit :line)
      (let [t (str/trim l)
            add-line (fn add-line
                       ([st kind text] (add-line st kind text nil))
                       ([st kind text explicit-anchor]
                        (when (zero? (:unit st)) (fail n "a line before the first section"))
                        (let [[_ found-anchor] (when-not explicit-anchor (re-find anchor-re text))
                              anchor (or explicit-anchor found-anchor)
                              text (str/trim (if found-anchor (str/replace text anchor-re "") text))
                              i (inc (:line st))
                              ref (str (:part st) "." (:unit st) "." i)]
                          (when (str/blank? text) (fail n "an empty line"))
                          (when (and anchor (get-in st [:anchors anchor])) (fail n (str "anchor #" anchor " twice")))
                          (cond-> (-> st
                                      (assoc :line i)
                                      (update :lines conj {:ref ref :act (:part st) :scene (:unit st) :n i
                                                           :speaker nil :kind kind :text text}))
                            anchor (assoc-in [:anchors anchor] ref)))))]
        (cond
          (or (str/blank? t) (str/starts-with? t ";;")) (recur more st)

          (or (= t "##") (str/starts-with? t "## "))
          (let [title (str/trim (subs t (min 3 (count t))))
                u (inc (:unit st))]
            (when (zero? (:part st)) (fail n "a section before the first chapter"))
            (when (str/blank? title) (fail n "a section needs a title"))
            (recur more (-> st (assoc :unit u :line 0)
                            (update :units conj {:act (:part st) :scene u :title title}))))

          (or (= t "#") (str/starts-with? t "# "))
          (let [title (str/trim (subs t (min 2 (count t))))
                p (inc (:part st))]
            (when (str/blank? title) (fail n "a chapter needs a title"))
            (recur more (-> st (assoc :part p :unit 0 :line 0) (update :parts conj {:n p :title title}))))

          (or (= t "?") (str/starts-with? t "? "))
          (recur more (add-line st :question (subs t (min 2 (count t)))))

          (or (= t "@figure") (str/starts-with? t "@figure "))
          (let [[_ fig-anchor] (or (re-matches figure-header-re t)
                                   (fail n "invalid @figure header"))
                [body after] (split-with (fn [[_ x]] (not= "@end" (str/trim x))) more)]
            (when (empty? after) (fail n "@figure without @end"))
            (let [lines (map second body)
                  indent (apply min 1000 (for [x lines :when (seq (str/trim x))] (count (re-find #"^ *" x))))
                  fig (str/join "\n" (map #(str/trimr (subs % (min indent (count %)))) lines))]
              (recur (rest after) (add-line st :figure fig fig-anchor))))

          (or (= t "+") (str/starts-with? t "+ "))
          (let [[_ kind refs front back] (or (re-matches #"\+ ([a-z]+) \[([^\]]*)\] (.+?) => (.+)" t)
                                             (fail n "a card is + kind [anchors] front => back"))
                front (str/trim front)
                back (str/trim back)]
            (when-not (contains? guide-card-kinds kind)
              (fail n (str "unknown card kind: " kind)))
            (when (or (str/blank? front) (str/blank? back))
              (fail n "a card needs front and back"))
            (recur more (update st :cards conj {:line n :kind kind :refs (str/split (str/trim refs) #"\s+")
                                                :front front :back back})))

          :else (recur more (add-line st :prose t)))))))

(defn- resolve-ref [anchors idx n a]
  (let [parts (str/split a #"\.\." -1)
        r #(or (anchors %) (fail n (str "no anchor #" %)))]
    (case (count parts)
      1 (r (first parts))
      2 (let [[from to] parts]
          (when (or (str/blank? from) (str/blank? to))
            (fail n (str "invalid anchor range: " a)))
          (let [f (r from)
                t (r to)
                norm (refs/normalise (if (= f t) f (str f "-" t)))]
            (when-not (refs/valid? idx norm)
              (fail n (str "invalid or too-long anchor range " a " (" norm ")")))
            norm))
      (fail n (str "invalid anchor range: " a)))))

(defn compile-guide
  "The subject map for guide TEXT and META, the .meta.edn's map ({:id :title
  :author :source :themes}). Units get their first and last refs and line
  counts, as the play importer gives them; cards get stable ids."
  [text meta]
  (let [{:keys [parts units lines anchors cards]} (parse text)
        idx (refs/index lines)
        units (vec (for [u units
                         :let [ls (filter #(and (= (:act u) (:act %)) (= (:scene u) (:scene %))) lines)]]
                     (assoc u :first (:ref (first ls)) :last (:ref (last ls)) :lines (count ls))))]
    (when-let [u (first (filter #(zero? (:lines %)) units))]
      (throw (ex-info (str "section " (:act u) "." (:scene u) " has no lines") u)))
    (assoc meta
           :kind :guide
           :parts parts
           :units units
           :lines lines
           :cards (vec (for [{:keys [line kind refs front back]} cards]
                         {:id (card-id (:id meta) front) :kind kind :front front :back back
                          :refs (if (= [""] refs) [] (mapv #(resolve-ref anchors idx line %) refs))})))))
