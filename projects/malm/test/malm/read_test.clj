;; Promises of the reader:
;; 1. Round trip: printing a form (including strings with escapes, floats,
;;    usize, maps, compound tags, multiple flags, auto-gensyms, and reader
;;    sugar ' ` ~ ~@) and reading it back gives the same stripped form.
;; 2. Honest spans: the text under any printed node's span reads back to that
;;    node, so an error message points at the code it is about.
;; 3. Total & well-typed error contract: any text either reads with valid spans
;;    or fails with a Malm error (E1xx) and valid span bounds, never a crash.
;; 4. Reject-direction: every malformed syntax class is rejected with E1xx and
;;    a valid span, never silently accepted.
;; 5. line-col: 1-based, monotonic, and matches exact newline/column counts.
;; 6. Scale probe: large and deeply nested forms read/print without SOE.
(ns malm.read-test
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.props :as props]
            [malm.read :as r]))

;; No symbol menu entry reads as a number, a boolean or a keyword.
(def sym-menu ["a" "foo-bar" "x?" "+" "-" "*" "->>" "<=" "q!" "é" "λx" "+%" "not=" "_" "x1" "x#" "tmp#"])
(def kw-menu ["a" "foo-bar" "x?" "alloc" "else" "let" "some" "k1"])
(def tag-menu ["u8" "i64" "usize" "bool" "T" "(&mut Boxes)" "(slice (? Box))" "(Ring u32 4 64)" "(! i32 Err)"])
(def flag-menu ["alloc" "cc/c" "a" "b"])
(def e1xx-codes #{:E101 :E102 :E103 :E104 :E105 :E106 :E107})

(def gen-int
  (gen/let [v (gen/frequency [[3 (gen/elements [0 1 -1 127 -128 255 256 9223372036854775807 18446744073709551615N -9223372036854775808])]
                              [1 gen/large-integer]])
            ty (gen/frequency [[1 (gen/return nil)]
                               [2 (gen/elements [:u8 :u16 :u32 :u64 :usize :i8 :i16 :i32 :i64])]])]
    (cond-> {:k :int :v v} ty (assoc :ty ty))))

(def float-texts
  ["0.0" "-0.0" "1.0" "-1.0" "0.5" "-0.25" "2.0e3" "1.5E-2" "3.14159" "100.75" "-8388607.5"])

(def gen-float
  (gen/let [text (gen/elements float-texts)
            ty (gen/frequency [[1 (gen/return nil)] [2 (gen/elements [:f32 :f64])]])]
    (let [{:keys [v]} (r/parse-float text)]
      (cond-> {:k :float :v v :text text} ty (assoc :ty ty)))))

(def gen-str
  (gen/let [parts (gen/vector (gen/elements ["a" "hello" " " "\\" "\"" "\n" "\r" "\t" "\u0000" "é" "λ" "0" "x"]) 0 8)]
    {:k :str :v (apply str parts)}))

(def gen-leaf
  (gen/frequency [[3 (gen/fmap (fn [s] {:k :sym :v s}) (gen/elements sym-menu))]
                  [2 (gen/fmap (fn [s] {:k :kw :v s}) (gen/elements kw-menu))]
                  [1 (gen/fmap (fn [b] {:k :bool :v b}) gen/boolean)]
                  [3 gen-int]
                  [2 gen-float]
                  [2 gen-str]]))

(defn gen-node [d]
  (gen/let [n (if (zero? d)
                gen-leaf
                (gen/frequency [[3 gen-leaf]
                                [2 (gen/let [k (gen/elements [:list :vec])
                                             items (gen/vector (gen-node (dec d)) 0 4)]
                                     {:k k :items items})]
                                [2 (gen/let [pairs (gen/vector (gen/tuple (gen-node (dec d)) (gen-node (dec d))) 0 3)]
                                     {:k :map :items (vec (mapcat identity pairs))})]
                                [2 (gen/let [op (gen/elements ["quote" "syntax-quote" "unquote" "unquote-splicing"])
                                             x (gen-node (dec d))]
                                     {:k :list :items [{:k :sym :v op} x]})]]))
            tag (gen/frequency [[4 (gen/return nil)] [1 (gen/elements tag-menu)]])
            flags (gen/frequency [[5 (gen/return nil)]
                                  [1 (gen/fmap vector (gen/elements flag-menu))]
                                  [1 (gen/vector (gen/elements flag-menu) 2 3)]])]
    (cond-> n
      tag (assoc :tag tag)
      flags (assoc :flags flags))))

(def gen-forms (gen/let [d (gen/choose 0 4) ns (gen/vector (gen-node d) 1 4)] ns))

(defn all-nodes [n] (cons n (mapcat all-nodes (:items n))))

(defn valid-span? [text span]
  (and (vector? span)
       (= 2 (count span))
       (let [[s e] span]
         (and (int? s) (int? e) (<= 0 s e (count text))))))

(def sugar-prefix {"quote" "'" "syntax-quote" "`" "unquote" "~" "unquote-splicing" "~@"})

(defn print-with-sugar
  "Prints n using reader sugar (' ` ~ ~@) for bare quote/syntax-quote/unquote lists."
  [n]
  (if (and (= :list (:k n))
           (= 2 (count (:items n)))
           (nil? (:tag n))
           (empty? (:flags n))
           (let [h (first (:items n))]
             (and (= :sym (:k h)) (nil? (:tag h)) (empty? (:flags h)) (sugar-prefix (:v h)))))
    (str (sugar-prefix (:v (first (:items n)))) (print-with-sugar (second (:items n))))
    (str (apply str (map #(str "^:" % " ") (:flags n)))
         (when-let [t (:tag n)] (str "^" t " "))
         (case (:k n)
           :list (str "(" (str/join " " (map print-with-sugar (:items n))) ")")
           :vec (str "[" (str/join " " (map print-with-sugar (:items n))) "]")
           :map (str "{" (str/join " " (map print-with-sugar (:items n))) "}")
           (r/print-node (dissoc n :tag :flags))))))

(def prop-round-trip
  (prop/for-all [forms gen-forms
                 use-sugar? gen/boolean]
    (let [printer (if use-sugar? print-with-sugar r/print-node)
          text (str/join " " (map printer forms))
          back (r/read-all text)
          ns (mapcat all-nodes forms)]
      (props/reached! :tagged (some :tag ns))
      (props/reached! :compound-tag (some #(and (:tag %) (str/starts-with? (:tag %) "(")) ns))
      (props/reached! :multi-flag (some #(>= (count (:flags %)) 2) ns))
      (props/reached! :map (some #(= :map (:k %)) ns))
      (props/reached! :str-escape (some #(and (= :str (:k %)) (re-find #"[\\\"\n\r\t\u0000]" (:v %))) ns))
      (props/reached! :float (some #(= :float (:k %)) ns))
      (props/reached! :usize (some #(and (= :int (:k %)) (= :usize (:ty %))) ns))
      (props/reached! :gensym-sym (some #(and (= :sym (:k %)) (str/ends-with? (:v %) "#")) ns))
      (props/reached! :sugar (and use-sugar? (some #(and (= :list (:k %)) (sugar-prefix (:v (first (:items %))))) ns)))
      (props/reached! :deep (some #(> (count (all-nodes %)) 12) forms))
      (= (mapv r/strip back) forms))))

(defn explain-round-trip [forms use-sugar?]
  (let [printer (if use-sugar? print-with-sugar r/print-node)
        text (str/join " " (map printer forms))
        back (try (r/read-all text) (catch Throwable t {:threw (str t)}))]
    {:text text :want forms :got (if (vector? back) (mapv r/strip back) back)}))

(def prop-spans
  (prop/for-all [forms gen-forms]
    (let [text (str/join " " (map r/print-node forms))
          back (r/read-all text)
          ns (mapcat all-nodes back)]
      (props/reached! :nested-span (some #(seq (:items %)) ns))
      (props/reached! :tagged-span (some :tag ns))
      (props/reached! :flagged-span (some #(seq (:flags %)) ns))
      (every? (fn [n]
                (and (valid-span? text (:span n))
                     (let [[s e] (:span n)
                           sub (subs text s e)
                           reread (r/read-all sub)]
                       (and (= 1 (count reread))
                            (= (r/strip n) (r/strip (first reread)))))))
              ns))))

(defn explain-spans [forms]
  (let [text (str/join " " (map r/print-node forms))
        back (r/read-all text)]
    {:text text
     :bad (first (for [n (mapcat all-nodes back)
                       :let [sp (:span n)
                             ok? (and (valid-span? text sp)
                                      (let [[s e] sp
                                            reread (try (r/read-all (subs text s e)) (catch Throwable _ nil))]
                                        (and (= 1 (count reread)) (= (r/strip n) (r/strip (first reread))))))]
                       :when (not ok?)]
                   {:node n :slice (when (valid-span? text sp) (subs text (first sp) (second sp)))}))}))

(def junk-tokens
  ["(" ")" "[" "]" "{" "}" "^" "'" "`" "~" "~@" "#" "\\" "@" "." " " "\t" "\n" "\r" ","
   "a" "1" "u8" "usize" "-" "+" ":" "::" ";" "\"" "\u0000" "0x" "0b" "e" "E" "é" "a.b" "1.5" "^:a" "^1" "\\x"])

(def gen-junk
  (gen/one-of
   [(gen/fmap str/join (gen/vector (gen/elements junk-tokens) 0 40))
    gen/string]))

(def prop-no-crash
  (prop/for-all [text gen-junk]
    (try
      (let [forms (r/read-all text)]
        (props/reached! :read)
        (every? #(valid-span? text (:span %)) (mapcat all-nodes forms)))
      (catch clojure.lang.ExceptionInfo x
        (let [{:keys [malm/error span]} (ex-data x)]
          (props/reached! :error error)
          (props/reached! :E101 (= error :E101))
          (and (contains? e1xx-codes error)
               (valid-span? text span))))
      (catch Exception _ false))))

(defn explain-no-crash [text]
  (try
    (let [forms (r/read-all text)]
      {:status :read :bad-span (first (remove #(valid-span? text (:span %)) (mapcat all-nodes forms)))})
    (catch clojure.lang.ExceptionInfo x
      {:status :error :data (ex-data x) :msg (ex-message x)})
    (catch Throwable t
      {:status :crash :error (str t)})))

(def gen-malformed
  "Guaranteed-invalid Malm syntax classes, each paired with its class label."
  (gen/one-of
   [(gen/let [open (gen/elements ["(" "[" "{"])
              inner (gen/elements ["" "a" "1 2" "(a b)"])]
      [:unclosed-container (str open inner)])
    (gen/let [body (gen/elements ["" "abc" "abc\\" "hello\\n"])]
      [:unclosed-string (str "\"" body)])
    (gen/let [pre (gen/elements ["" "a " "(x) "])
              close (gen/elements [")" "]" "}"])]
      [:unmatched-closer (str pre close)])
    (gen/let [body (gen/elements ["a" ":a 1 :b" "1 2 3"])]
      [:odd-map (str "{" body "}")])
    (gen/let [esc (gen/elements ["x" "a" "q" "1" "u" "z"])]
      [:bad-escape (str "\"abc\\" esc "def\"")])
    (gen/let [bad (gen/elements ["123abc" "0x" "0xZZ" "0b" "0b2" "1.2.3" "1e" "1.5e+" "99i99" "+0b"])]
      [:bad-number bad])
    (gen/let [t1 (gen/elements ["u8" "i32" "(? i32)"])
              t2 (gen/elements ["i64" "bool" "T"])]
      [:double-tag (str "^" t1 " ^" t2 " x")])
    (gen/let [bad (gen/elements [":" "::" "::a" ":a:b" ":foo:"])]
      [:bad-keyword bad])
    (gen/let [bad (gen/elements ["^123 x" "^\"s\" x" "^() x" "^[u8] x"])]
      [:bad-tag bad])
    (gen/let [bad (gen/elements ["@x" "#x" "\\x" "a@b"])]
      [:unsupported-delim bad])
    (gen/let [bad (gen/elements ["A.b" "foo.Bar" "a..b" ".foo" "foo."])]
      [:bad-dot bad])]))

(def prop-reject-malformed
  (prop/for-all [[cls text] gen-malformed]
    (try
      (r/read-all text)
      false
      (catch clojure.lang.ExceptionInfo x
        (let [{:keys [malm/error span]} (ex-data x)]
          (props/reached! cls)
          (props/reached! error)
          (and (contains? e1xx-codes error)
               (valid-span? text span))))
      (catch Exception _ false))))

(defn explain-reject-malformed [[cls text]]
  (try
    {:class cls :text text :unexpectedly-accepted (r/read-all text)}
    (catch clojure.lang.ExceptionInfo x
      {:class cls :text text :data (ex-data x) :msg (ex-message x)})
    (catch Throwable t
      {:class cls :text text :crash (str t)})))

(def prop-line-col
  (prop/for-all [lines (gen/vector (gen/elements ["" "a" "hello" "x y z" "éλ" "\t"]) 1 8)
                 extra (gen/choose 0 3)]
    (let [s (str/join "\n" lines)
          n (count s)
          coords (mapv #(r/line-col s %) (range (+ n extra 1)))]
      (props/reached! :multiline (> (count lines) 1))
      (props/reached! :empty-line (some empty? lines))
      (props/reached! :past-end (pos? extra))
      (and (= [1 1] (first coords))
           ;; stepping through characters matches exact line/col transitions
           (every? (fn [i]
                     (let [[l1 c1] (nth coords i)
                           [l2 c2] (nth coords (inc i))]
                       (if (= \newline (.charAt s i))
                         (and (= l2 (inc l1)) (= c2 1))
                         (and (= l2 l1) (= c2 (inc c1))))))
                   (range n))
           ;; offsets past end clamp to end
           (every? #(= (nth coords n) (nth coords %)) (range n (count coords)))
           ;; monotonic
           (every? (fn [[a b]] (<= (compare a b) 0)) (partition 2 1 coords))))))

(defn scale-probe-ok?
  "Reads, prints, and span-checks large and deeply nested forms without SOE."
  []
  (let [depth 180
        deep-src (str (apply str (repeat depth "(")) "x" (apply str (repeat depth ")")))
        wide-src (str "[" (str/join " " (map #(str % "i32") (range 800))) "]")
        deep-nodes (r/read-all deep-src)
        wide-nodes (r/read-all wide-src)
        deep-ok? (and (= 1 (count deep-nodes))
                      (= deep-src (r/print-node (first deep-nodes)))
                      (every? #(valid-span? deep-src (:span %)) (all-nodes (first deep-nodes))))
        wide-ok? (and (= 1 (count wide-nodes))
                      (= 800 (count (:items (first wide-nodes))))
                      (= wide-src (r/print-node (first wide-nodes)))
                      (every? #(valid-span? wide-src (:span %)) (all-nodes (first wide-nodes))))]
    (if (and deep-ok? wide-ok?)
      (do (println (str "ok   reader scale probe: depth " depth " + width 800")) true)
      (do (println "FAIL reader scale probe:" {:deep-ok? deep-ok? :wide-ok? wide-ok?}) false))))

(defn -main []
  (and (props/check "reader round trip" 1000 prop-round-trip
                    :explain explain-round-trip
                    :reach #{:tagged :compound-tag :multi-flag :map :str-escape :float :usize :gensym-sym :sugar :deep})
       (props/check "reader honest spans" 1000 prop-spans
                    :explain explain-spans
                    :reach #{:nested-span :tagged-span :flagged-span})
       (props/check "reader never crashes" 1000 prop-no-crash
                    :explain explain-no-crash
                    :reach #{:read :error :E101})
       (props/check "reader rejects malformed syntax" 500 prop-reject-malformed
                    :explain explain-reject-malformed
                    :reach #{:unclosed-container :unclosed-string :unmatched-closer :odd-map
                             :bad-escape :bad-number :double-tag :bad-keyword :bad-tag
                             :unsupported-delim :bad-dot
                             :E101 :E102 :E103 :E104 :E105 :E106 :E107})
       (props/check "reader line-col coordinates" 300 prop-line-col
                    :reach #{:multiline :empty-line :past-end})
       (scale-probe-ok?)))
