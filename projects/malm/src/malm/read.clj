;; The Malm reader: text to nodes that remember where they came from.
;; A node is a map {:k kind, :span [start end] ...}; kinds are :list :vec :map
;; :sym :kw :int :bool. ^T before a form sets the form's :tag, ^:flag adds to
;; its :flags (^:alloc ^u8 f is both). Integers may
;; carry a type suffix (42u32, -7i16). The design doc's dot-chain sugar
;; (a.b.c) is rejected: a dot inside a symbol is error E101 (see the report).
(ns malm.read
  (:require [clojure.string :as str]))

(def int-types ["u8" "u16" "u32" "u64" "usize" "i8" "i16" "i32" "i64"])

(def int-re
  #"([-+]?)(0x[0-9a-fA-F]+|0b[01]+|[0-9]+)(u8|u16|u32|u64|usize|i8|i16|i32|i64)?")

(defn fail [code msg span]
  (throw (ex-info msg {:malm/error code :span span})))

(defn digits->int
  "Exact value of digits in radix; the sum grows past a long into a BigInt."
  [s radix]
  (reduce (fn [acc c] (+' (*' acc radix) (Character/digit (char c) (int radix)))) 0 s))

(defn parse-int
  "An integer token's value and suffix, or nil when tok is no integer."
  [tok]
  (when-let [[_ sign body suffix] (re-matches int-re tok)]
    (let [[digits radix] (cond (str/starts-with? body "0x") [(subs body 2) 16]
                               (str/starts-with? body "0b") [(subs body 2) 2]
                               :else [body 10])
          n (digits->int digits radix)]
      {:v (if (= sign "-") (-' n) n) :ty (some-> suffix keyword)})))

(def float-re
  #"([-+]?[0-9]+\.[0-9]+(?:[eE][-+]?[0-9]+)?)(f32|f64)?")

(defn parse-float
  "A float token's value (a double), text and suffix, or nil. 1.5, -0.25,
  2.0e3, 1.5f32: digits on both sides of the point."
  [tok]
  (when-let [[_ body suffix] (re-matches float-re tok)]
    {:v (Double/parseDouble body) :text body :ty (some-> suffix keyword)}))

(def delims #{\( \) \[ \] \{ \} \^ \; \" \@ \` \~ \\ \#})

(defn ws? [c] (or (= c \space) (= c \tab) (= c \newline) (= c \return) (= c \,)))

(defn skip-ws [^String s i]
  (loop [i i]
    (cond (>= i (count s)) i
          (ws? (.charAt s i)) (recur (inc i))
          (= (.charAt s i) \;) (recur (loop [j i] (if (or (>= j (count s)) (= (.charAt s j) \newline)) j (recur (inc j)))))
          :else i)))

(defn token-end [^String s i]
  (loop [j i]
    (if (or (>= j (count s)) (ws? (.charAt s j)) (delims (.charAt s j))) j (recur (inc j)))))

(defn atom-node [tok span]
  (cond
    (= tok "true") {:k :bool :v true :span span}
    (= tok "false") {:k :bool :v false :span span}
    (str/starts-with? tok ":")
    (let [n (subs tok 1)]
      (when (or (= n "") (str/includes? n ":")) (fail :E102 (str "bad keyword " tok) span))
      {:k :kw :v n :span span})
    :else
    (if-let [{:keys [v ty]} (parse-int tok)]
      (cond-> {:k :int :v v :span span} ty (assoc :ty ty))
      (cond
        (parse-float tok)
        (let [{:keys [v text ty]} (parse-float tok)]
          (cond-> {:k :float :v v :text text :span span} ty (assoc :ty ty)))
        (re-matches #"[-+]?[0-9].*" tok) (fail :E103 (str "unsupported number " tok) span)
        ;; a namespace name (seg.input.router) reads, for ns and :require;
        ;; malm.expand refuses it anywhere else (E101)
        (re-matches #"[a-z][a-z0-9_-]*(\.[a-z][a-z0-9_-]*)+(/[a-zA-Z0-9_!?-]+)?" tok)
        {:k :sym :v tok :span span :ns-name true}
        (re-matches #"\.[xyzw]{1,4}|\.[rgba]{1,4}" tok)
        {:k :sym :v tok :span span}
        (and (str/includes? tok ".") (not= tok "."))
        (fail :E101 (str "dot inside symbol " tok ": write (. x :field), no dot-chain sugar") span)
        :else {:k :sym :v tok :span span}))))

(declare read-form)

(defn type-text
  "A tag's text: a type name, or a compound type such as (&mut Boxes),
  (slice (? Box)) or (Ring u32 4 64), lists of names and unsuffixed
  integers; nil for anything else."
  [n]
  (letfn [(item [x] (if (and (= :int (:k x)) (nil? (:ty x)) (not (neg? (:v x)))) (str (:v x)) (type-text x)))]
    (cond (= :sym (:k n)) (:v n)
          (and (= :list (:k n)) (seq (:items n)))
          (let [ts (map item (:items n))]
            (when (every? some? ts) (str "(" (str/join " " ts) ")"))))))

(defn read-seq [s i close kind start]
  (loop [i i items []]
    (let [i (skip-ws s i)]
      (cond (>= i (count s)) (fail :E104 (str "unclosed " (name kind)) [start i])
            (= (.charAt s i) close)
            (do (when (and (= kind :map) (odd? (count items)))
                  (fail :E104 "map wants an even number of forms" [start (inc i)]))
                [{:k kind :items items :span [start (inc i)]} (inc i)])
            :else (let [[n j] (read-form s i)] (recur j (conj items n)))))))

(defn read-str [^String s i]
  (let [n (count s)
        sb (StringBuilder.)]
    (loop [j (inc i)]
      (when (>= j n) (fail :E104 "unclosed string" [i j]))
      (let [c (.charAt s j)]
        (cond
          (= c \") [{:k :str :v (.toString sb) :span [i (inc j)]} (inc j)]
          (= c \\)
          (do (when (>= (inc j) n) (fail :E104 "unclosed string" [i (inc j)]))
              (let [e (.charAt s (inc j))]
                (case e
                  \\ (.append sb \\)
                  \" (.append sb \")
                  \n (.append sb \newline)
                  \r (.append sb \return)
                  \t (.append sb \tab)
                  \0 (.append sb (char 0))
                  (fail :E107 (str "unsupported string escape \\" e) [j (+ j 2)]))
                (recur (+ j 2))))
          :else (do (.append sb c) (recur (inc j))))))))

(defn escape-str [^String s]
  (let [sb (StringBuilder.)]
    (.append sb \")
    (dotimes [i (count s)]
      (let [c (.charAt s i)]
        (case c
          \\ (.append sb "\\\\")
          \" (.append sb "\\\"")
          \newline (.append sb "\\n")
          \return (.append sb "\\r")
          \tab (.append sb "\\t")
          (if (= 0 (int c))
            (.append sb "\\0")
            (.append sb c)))))
    (.append sb \")
    (.toString sb)))

(defn read-form
  "Reads one form at or after i: [node next-index]."
  [^String s i]
  (let [i (skip-ws s i)]
    (when (>= i (count s)) (fail :E104 "unexpected end of input" [i i]))
    (let [c (.charAt s i)]
      (case c
        \( (read-seq s (inc i) \) :list i)
        \[ (read-seq s (inc i) \] :vec i)
        \{ (read-seq s (inc i) \} :map i)
        \" (read-str s i)
        (\) \] \}) (fail :E105 (str "unexpected " c) [i (inc i)])
        \' (let [[n j] (read-form s (inc i))]
             [{:k :list :items [{:k :sym :v "quote" :span [i (inc i)]} n] :span [i (second (:span n))]} j])
        ;; syntax-quote, unquote and unquote-splicing, for defmacro bodies
        ;; (malm.expand turns them into list-building code)
        \` (let [[n j] (read-form s (inc i))]
             [{:k :list :items [{:k :sym :v "syntax-quote" :span [i (inc i)]} n] :span [i (second (:span n))]} j])
        \~ (let [splice? (and (< (inc i) (count s)) (= \@ (.charAt s (inc i))))
                 k (if splice? (+ i 2) (inc i))
                 [n j] (read-form s k)]
             [{:k :list :items [{:k :sym :v (if splice? "unquote-splicing" "unquote") :span [i k]} n] :span [i (second (:span n))]} j])
        \^ (let [[tag j] (read-form s (inc i))]
             (if (= :kw (:k tag))
               ;; ^:flag (as ^:alloc on a defn name): a flag, beside any tag
               (let [[n k] (read-form s j)]
                 [(-> n (update :flags (fnil conj []) (:v tag)) (assoc :span [i (second (:span n))])) k])
               ;; a type name, or a compound type such as (&mut Boxes),
               ;; kept as its printed text
               (let [tv (or (type-text tag) (fail :E106 "^ wants a type name" (:span tag)))
                     [n k] (read-form s j)]
                 (when (:tag n) (fail :E106 (str "two type tags, ^" tv " and ^" (:tag n) ": give one") [i (second (:span n))]))
                 [(assoc n :tag tv :span [i (second (:span n))]) k])))
        (if (delims c)
          (fail :E107 (str "unsupported syntax " c " in this prototype") [i (inc i)])
          (let [j (token-end s i)
                n (atom-node (subs s i j) [i j])]
            ;; name# in a syntax-quote: a fresh symbol per expansion
            (if (and (= :sym (:k n)) (< j (count s)) (= \# (.charAt s j)))
              [(assoc n :v (str (:v n) "#") :span [i (inc j)]) (inc j)]
              [n j])))))))

(defn read-all
  "Every top-level form of the source text s."
  [s]
  (loop [i 0 out []]
    (let [i (skip-ws s i)]
      (if (>= i (count s)) out
          (let [[n j] (read-form s i)] (recur j (conj out n)))))))

(defn strip
  "The node without spans or provenance: what a form means, not where it is."
  [n]
  (cond-> (dissoc n :span :from)
    (:items n) (update :items #(mapv strip %))))

(defn print-node
  "Malm text that reads back to the same stripped node."
  [n]
  (str (apply str (map #(str "^:" % " ") (:flags n)))
       (when-let [t (:tag n)] (str "^" t " "))
       (case (:k n)
         :list (str "(" (str/join " " (map print-node (:items n))) ")")
         :vec (str "[" (str/join " " (map print-node (:items n))) "]")
         :map (str "{" (str/join " " (map print-node (:items n))) "}")
         :sym (:v n)
         :kw (str ":" (:v n))
         :bool (str (:v n))
         :int (str (:v n) (some-> (:ty n) name))
         :float (str (:text n) (some-> (:ty n) name))
         :str (escape-str (:v n)))))

(defn line-col
  "1-based line and column of offset i in s."
  [s i]
  (let [before (subs s 0 (min i (count s)))
        line (inc (count (filter #(= % \newline) before)))
        col (- (count before) (or (str/last-index-of before "\n") -1))]
    [line col]))
