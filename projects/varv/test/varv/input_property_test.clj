(ns varv.input-property-test
  "Random tiny inputs where text from voice, the phone and agents' REPLs
  becomes a command: a thread handle at the start of what was said or typed,
  and a super-* helper call in any of the shapes it accepts (T120)."
  (:require [varv.props :as props]
            [varv.super.model :as model]
            [varv.super.verbs :as verbs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private units
  ["zero" "one" "two" "three" "four" "five" "six" "seven" "eight" "nine" "ten" "eleven" "twelve"
   "thirteen" "fourteen" "fifteen" "sixteen" "seventeen" "eighteen" "nineteen"])

(def ^:private tens {2 "twenty" 3 "thirty" 4 "forty" 5 "fifty" 6 "sixty" 7 "seventy" 8 "eighty" 9 "ninety"})

(defn- below-100 [n]
  (cond (< n 20) [(units n)]
        (zero? (mod n 10)) [(tens (quot n 10))]
        :else [(tens (quot n 10)) (units (mod n 10))]))

(defn- spoken-forms
  "The ways a person or dictation says thread number N, as words: 170, 1 7 0,
  one hundred seventy, one hundred and seventy, one seventy."
  [n]
  (let [h (quot n 100) r (mod n 100)]
    (cond-> [[(str n)] (mapv str (str n))]
      (< n 100) (conj (below-100 n))
      (pos? h) (conj (into [(units h) "hundred"] (when (pos? r) (below-100 r))))
      (and (pos? h) (pos? r)) (conj (into [(units h) "hundred" "and"] (below-100 r)))
      (and (pos? h) (>= r 10)) (conj (into [(units h)] (below-100 r))))))

(def ^:private message
  "A message after a handle, with numbers and number words that must not join the handle."
  (gen/fmap #(str/join " " %)
            (gen/vector (gen/elements ["go" "on" "3" "files" "two" "options" "hundred" "and" "use" "plan" "B"
                                       "twenty" "T12" "send" "Ünïcode" "a,b"])
                        0 5)))

(deftest property-a-spoken-handle-names-its-thread-and-leaves-the-message
  (props/check "spoken handle" 300
               (prop/for-all [n (gen/frequency [[1 (gen/choose 1 99)] [1 (gen/choose 100 999)]])
                              form-i gen/nat
                              prefix (gen/elements ["tee" "tea" "Tee" "T" "t"])
                              hyphen? gen/boolean
                              sep (gen/elements [" " ", " ". " ": " " - " "," "-"])
                              msg message]
                 (let [forms (cond->> (spoken-forms n)
                               (#{"T" "t"} prefix) (remove #(and (next %) (every? (fn [w] (re-matches #"\d" w)) %))))
                       form (nth forms (mod form-i (count forms)))
                       ;; Hyphenate compound tens+units (e.g. "twenty-two") when hyphen? is true
                       joined (if (and hyphen? (= 2 (count form)) (some #{(first form)} (vals tens)))
                                (str (first form) "-" (second form))
                                (str/join " " form))
                       ;; Space-only sep can merge trailing number words/digits from msg; only require non-number start there
                       safe-msg (if (and (#{" " "-"} sep)
                                         (re-find #"(?i)^(?:zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|and|\d)" msg))
                                  (str "go " msg)
                                  msg)]
                   (props/reached! :space-only-sep (= " " sep))
                   (props/reached! :hyphenated-sep (= "-" sep))
                   (props/reached! :hyphenated-word (and hyphen? (= 2 (count form)) (some #{(first form)} (vals tens))))
                   (props/reached! :hundreds (>= n 100))
                   (= [(str "T" n) (str/trim safe-msg)]
                      (model/parse-handle (str prefix " " joined sep safe-msg)))))
               :reach #{:space-only-sep :hyphenated-sep :hyphenated-word :hundreds}))

(deftest handles-people-have-said-or-typed
  (is (= ["T170" "go"] (model/parse-handle "tee one seventy, go")))
  (is (= ["T170" "go"] (model/parse-handle "tee one hundred and seventy: go")))
  (is (= ["T170" "go"] (model/parse-handle "tee 170, go")))
  (is (= ["T12" "3 files"] (model/parse-handle "tee twelve, 3 files")))
  (is (= ["T22" "go"] (model/parse-handle "tee twenty-two go")))
  (is (= ["T1" "two"] (model/parse-handle "tee one two")) "two single numbers are a handle and a word")
  (is (= ["T12" "use plan B"] (model/parse-handle "t12: use plan B")))
  (is (= ["T22" "go"] (model/parse-handle "Tee twenty two go")))
  (is (= ["T7" ""] (model/parse-handle "T seven")))
  (is (nil? (model/parse-handle "Make the page show cost per session")))
  (is (nil? (model/parse-handle "tea for two")) "a word that is not a number is not a handle")
  (is (nil? (model/parse-handle "tea time")))
  (is (nil? (model/parse-handle "t-shirt")))
  (is (nil? (model/parse-handle "T99999999999999999999"))))

(deftest property-a-typed-handle-names-its-thread
  (props/check "typed handle" 300
               (prop/for-all [n gen/nat
                              prefix (gen/elements ["T" "t" "T " "t "])
                              sep (gen/elements [" " ", " ": " " - " ". " "-" ""])
                              msg gen/string-alphanumeric]
                 (let [msg (if (and (= "" sep) (re-find #"^\d" msg)) (str "a" msg) msg)]
                   (props/reached! :lowercase-t (str/starts-with? prefix "t"))
                   (props/reached! :spaced-t (str/ends-with? prefix " "))
                   (props/reached! :hyphen-sep (= "-" sep))
                   (= [(str "T" n) (str/trim msg)]
                      (model/parse-handle (str prefix n sep (when (and (= "" sep) (seq msg)) " ") msg)))))
               :reach #{:lowercase-t :spaced-t :hyphen-sep}))

(deftest property-any-text-parses-safely
  (props/check "any text" 300
               (prop/for-all [s (gen/one-of [gen/string
                                             (gen/fmap #(str "tee " %) gen/string-ascii)
                                             (gen/let [n (gen/choose 1 999) tail gen/string-ascii] (str "T" n " " tail))
                                             (gen/fmap #(str "T" (apply str (repeat % "9"))) (gen/choose 19 30))
                                             (gen/fmap #(apply str %) (gen/vector (gen/elements ["t" "tee" " " "," "-" "1" "9" "one" "hundred" "and" "twenty" "." "ü"]) 0 12))])]
                 (let [r (model/parse-handle s)]
                   (props/reached! :parsed-handle (some? r))
                   (props/reached! :returned-nil (nil? r))
                   (props/reached! :overflow-digits-nil (and (re-matches #"T9{19,}" s) (nil? r)))
                   (or (nil? r) (and (re-matches #"T\d+" (first r)) (string? (second r))))))
               :reach #{:parsed-handle :returned-nil :overflow-digits-nil}))

(deftest property-non-handles-return-nil
  (props/check "non-handles" 200
               (prop/for-all [s (gen/one-of [(gen/elements ["tea time" "t-shirt" "tee shirt" "tea for two" "today 5" "total 12" "t.b.d." "T" "tee" "tea"])
                                             (gen/let [first-word (gen/elements ["tea" "tee" "t" "the" "today" "try" "hello" "make"])
                                                       sep (gen/elements [" " "-" ": " ", "])
                                                       second-word (gen/elements ["time" "shirt" "shop" "plan" "branch" "commit" "review" "test"])
                                                       tail gen/string-alphanumeric]
                                               (str first-word sep second-word " " tail))])]
                 (let [r (model/parse-handle s)]
                   (props/reached! :t-prefix (re-find #"(?i)^(?:t|tee|tea)\b" s))
                   (props/reached! :non-t-prefix (not (re-find #"(?i)^(?:t|tee|tea)\b" s)))
                   (nil? r)))
               :reach #{:t-prefix :non-t-prefix}))

(def ^:private verb-call
  "[table sym positional options form]: a verb, values for its arguments, a
  subset of its options with values, and how they are passed."
  (gen/bind (gen/elements (sort-by str (concat (for [s (keys verbs/router)] [:router s]) (for [s (keys verbs/worker)] [:worker s]))))
            (fn [[table sym]]
              (let [spec (get (if (= :router table) verbs/router verbs/worker) sym)
                    allowed (cond (set? (:map spec)) (vec (sort (:map spec)))
                                  (true? (:map spec)) [:kind :text :options :stopped :custom-key]
                                  (seq (:options spec)) (vec (sort (:options spec)))
                                  :else nil)]
                (gen/let [positional (gen/vector gen/string-alphanumeric (count (:args spec)))
                          options (if allowed
                                    (gen/fmap #(into {} %) (gen/vector (gen/tuple (gen/elements allowed) gen/string-alphanumeric) 0 (min 4 (count allowed))))
                                    (gen/return {}))
                          form (gen/elements [:pairs :map :nil])]
                  [table sym positional options form])))))

(defn- call
  "What SYM's verb in TABLE sends for ARGS, as [command args], or the error it refuses with."
  [table sym args]
  (let [sent (atom nil)
        f (get (verbs/bind (fn [command m] (reset! sent [command m]) :ok) (if (= :router table) verbs/router verbs/worker)) sym)]
    (try (apply f args) @sent
         (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))

(deftest property-each-helper-call-shape-sends-one-command
  (props/check "verb call shapes" 400
               (prop/for-all [[table sym positional options form] verb-call]
                 (let [spec (get (if (= :router table) verbs/router verbs/worker) sym)
                       pass (fn [opts] (case form
                                         :pairs (concat positional (apply concat opts))
                                         :map (concat positional [opts])
                                         :nil (concat positional (when (seq opts) [opts]))))
                       expected [(:command spec) (merge (:defaults spec) options (zipmap (:args spec) positional) (:fixed spec))]]
                   (if (:map spec)
                     (do
                       (props/reached! :map-verb-nonempty (seq options))
                       (props/reached! :map-verb-open (true? (:map spec)))
                       (props/reached! :map-verb-checked (set? (:map spec)))
                       (and (= [(:command spec) (merge (:defaults spec) options (:fixed spec))] (call table sym [options]))
                            (= [(:command spec) (merge (:defaults spec) (:fixed spec))] (call table sym []))
                            (= :invalid (call table sym [options options]))
                            (= :invalid (call table sym ["not-a-map"]))
                            (or (not (set? (:map spec)))
                                (= :invalid (call table sym [(assoc options :no-such-key "x")])))))
                     (do
                       (props/reached! :positional-with-options (and (seq (:options spec)) (seq options)))
                       (props/reached! :positional-optionless (empty? (:options spec)))
                       (and (= expected (call table sym (pass options)))
                            (= :invalid (call table sym (pass (assoc options :no-such-option "x"))))
                            (= :invalid (call table sym (concat positional [:odd-key-without-val])))
                            (or (seq (:options spec)) (= :invalid (call table sym (concat positional [{:any-opt "x"}]))))
                            (or (empty? positional) (= :invalid (call table sym (butlast positional)))))))))
               :reach #{:map-verb-nonempty :map-verb-open :map-verb-checked :positional-with-options :positional-optionless}))
