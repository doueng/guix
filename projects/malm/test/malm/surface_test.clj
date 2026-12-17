;; Property tests for previously uncovered compiler surfaces and scale probes:
;; 1. malm.expand: node->data / data->node roundtrip, reject-direction on
;;    tagged non-IObj literals & duplicate map keys (E108), built-in sugar
;;    equivalence (cond, guard!, variadic +/-/*/and/or), and runaway macro E110.
;; 2. malm.pbt: gen-for-type across f32/f64/u64-large-bounds/empty-struct/
;;    contradictory-bounds/composites, deterministic :seed replay, and failing
;;    vacuous 0-tested runs.
;; 3. malm.core/expanded + source-str roundtrip (including u64 BigInts, flags,
;;    tags, strings with escapes, macros, and sugar).
;; 4. Scale probe: deep and wide forms through read -> expand -> check -> interp.
(ns malm.surface-test
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.check :as c]
            [malm.core :as m]
            [malm.expand :as x]
            [malm.interp :as interp]
            [malm.pbt :as pbt]
            [malm.props :as props]
            [malm.read :as r]))

;; --- 1. malm.expand ---

(def gen-iobj-node
  (let [syms ["a" "foo" "x1" "+" "bar#"]
        kws ["a" "b" "c" "k1" "else"]
        tags ["u8" "i64" "bool" "(&mut P)" "(slice u8)"]
        flags [["alloc"] ["a" "b"] ["alloc" "cc/c"]]
        leaf (gen/one-of
              [(gen/fmap #(hash-map :k :sym :v %) (gen/elements syms))
               (gen/fmap #(hash-map :k :kw :v %) (gen/elements kws))
               (gen/fmap #(hash-map :k :bool :v %) gen/boolean)
               (gen/let [v (gen/elements [0 1 -1 255 18446744073709551615N -9223372036854775808])
                         ty (gen/elements [nil :u8 :i32 :u64 :usize])]
                 (cond-> {:k :int :v v} ty (assoc :ty ty)))
               (gen/let [txt (gen/elements ["0.0" "1.5" "-2.25" "3.5"])
                         ty (gen/elements [nil :f32 :f64])]
                 (cond-> {:k :float :v (Double/parseDouble txt) :text txt} ty (assoc :ty ty)))
               (gen/fmap #(hash-map :k :str :v %) (gen/elements ["" "hi" "a\nb\tc\"\\" "z\u0000q"]))])]
    (letfn [(gn [d]
              (gen/let [n (if (zero? d)
                            leaf
                            (gen/frequency
                             [[3 leaf]
                              [2 (gen/let [k (gen/elements [:list :vec])
                                           xs (gen/vector (gn (dec d)) 0 4)]
                                   {:k k :items xs})]
                              ;; distinct keys (<= 5 entries so array-map keeps insertion order)
                              [2 (gen/let [ks (gen/fmap #(vec (distinct %)) (gen/vector (gen/elements kws) 0 5))
                                           vs (gen/vector (gn (dec d)) (count ks))]
                                   {:k :map :items (vec (mapcat (fn [k v] [{:k :kw :v k} v]) ks vs))})]]))
                        can-meta? (gen/return (or (#{:list :vec :map :sym} (:k n))
                                                  (and (#{:int :float} (:k n)) (some? (:ty n)))))
                        tag (if can-meta? (gen/frequency [[3 (gen/return nil)] [1 (gen/elements tags)]]) (gen/return nil))
                        fls (if can-meta? (gen/frequency [[4 (gen/return nil)] [1 (gen/elements flags)]]) (gen/return nil))]
                (cond-> n
                  tag (assoc :tag tag)
                  fls (assoc :flags fls))))]
      (gen/bind (gen/choose 0 3) gn))))

(def prop-node-data-roundtrip
  (prop/for-all [n gen-iobj-node]
    (let [d (x/node->data n)
          back (r/strip (x/data->node d [0 0] nil))]
      (props/reached! :map (= :map (:k n)))
      (props/reached! :tagged (some? (:tag n)))
      (props/reached! :multi-flag (>= (count (:flags n)) 2))
      (props/reached! :str (= :str (:k n)))
      (props/reached! :float (= :float (:k n)))
      (= (r/strip n) back))))

(defn explain-node-data [n]
  (let [d (x/node->data n)]
    {:node n :data d :back (r/strip (x/data->node d [0 0] nil))}))

(def gen-bad-node-data
  (gen/one-of
   [(gen/let [src (gen/elements ["^i32 5" "^:a 5" "^bool true" "^:a false" "^T :k" "^:a \"hi\"" "^f32 1.5" "^:a 1.5"])]
      [:tagged-non-iobj src])
    (gen/let [src (gen/elements ["{:a 1 :a 2}" "{:a 1 :b 2 :a 3}" "{\"x\" 1 \"x\" 2}" "{1 2 1 3}"])]
      [:dup-map-key src])]))

(def prop-node-data-rejects
  (prop/for-all [[cls src] gen-bad-node-data]
    (let [n (first (r/read-all src))]
      (try
        (x/node->data n)
        false
        (catch clojure.lang.ExceptionInfo ex
          (props/reached! cls)
          (and (= :E108 (:malm/error (ex-data ex)))
               (vector? (:span (ex-data ex)))))
        (catch Throwable _ false)))))

(defn explain-node-data-rejects [[cls src]]
  (let [n (first (r/read-all src))]
    (try {:class cls :src src :unexpectedly-returned (x/node->data n)}
         (catch Throwable t {:class cls :src src :threw (str t) :data (ex-data t)}))))

(def gen-sugar-pair
  "Generates [kind sugar-src core-src] pairs whose interpreter outcomes must match."
  (gen/one-of
   [;; cond with :let, :some, tests, and :else
    (gen/let [x (gen/elements [-5 0 1 3 7 12])
              has-opt? gen/boolean
              opt-v (gen/elements [-2 0 4 9])
              k1 (gen/elements [-3 0 5])
              k2 (gen/elements [1 2 4])]
      (let [opt-expr (if has-opt? (str "(some " opt-v "i32)") "(let [^(? i32) o nil] o)")]
        [:cond
         (str "(defn ^i32 main [] (let [x " x "i32 o " opt-expr "] "
              "(cond (< x " k1 "i32) -10i32 "
              ":let [y (+% x " k2 "i32)] "
              "(> y 8i32) y "
              ":some [v o] (+% v y) "
              ":else (+% x 100i32))))")
         (str "(defn ^i32 main [] (let [x " x "i32 o " opt-expr "] "
              "(if (< x " k1 "i32) -10i32 "
              "(let [y (+% x " k2 "i32)] "
              "(if (> y 8i32) y "
              "(if-some [v o] (+% v y) (+% x 100i32)))))))")]))
    ;; guard! with tests, :some, :let, and multi-form body
    (gen/let [x (gen/elements [-2 0 1 5 20])
              has-opt? gen/boolean
              opt-v (gen/elements [0 3 10])]
      (let [opt-expr (if has-opt? (str "(some " opt-v "i32)") "(let [^(? i32) o nil] o)")]
        [:guard
         (str "(defn ^i32 main [] (let [x " x "i32 o " opt-expr "] "
              "(guard! [(> x 0i32) -1i32 :some [v o] -2i32 :let [w (+% v x)] (< w 25i32) -3i32] "
              "(let-mut [r w] (set! r (+% r 10i32)) r))))")
         (str "(defn ^i32 main [] (let [x " x "i32 o " opt-expr "] "
              "(if (> x 0i32) "
              "(if-some [v o] "
              "(let [w (+% v x)] "
              "(if (< w 25i32) (let-mut [r w] (set! r (+% r 10i32)) r) -3i32)) -2i32) -1i32)))")]))
    ;; variadic +, -, * (left-associative, checked per step)
    (gen/let [op (gen/elements ["+" "-" "*"])
              xs (gen/vector (gen/elements [-100 -3 -1 0 1 2 5 100 2147483647 -2147483648]) 3 5)]
      (let [lits (map #(str % "i32") xs)
            desugared (reduce (fn [acc x] (str "(" op " " acc " " x ")")) (first lits) (rest lits))]
        [:variadic-arith
         (str "(defn ^i32 main [] (" op " " (str/join " " lits) "))")
         (str "(defn ^i32 main [] " desugared ")")]))
    ;; variadic and, or (right-nested short-circuiting with side effect!)
    (gen/let [op (gen/elements ["and" "or"])
              bs (gen/vector gen/boolean 3 5)]
      (let [terms (map-indexed (fn [i b] (str "(do (set! c (+ c " (inc i) "i32)) " b ")")) bs)
            desugared (reduce (fn [acc t] (str "(" op " " t " " acc ")")) (last terms) (reverse (butlast terms)))]
        [:variadic-logic
         (str "(defn ^i32 main [] (let-mut [c 0i32] (let [r (" op " " (str/join " " terms) ")] (if r (+ c 100i32) c))))")
         (str "(defn ^i32 main [] (let-mut [c 0i32] (let [r " desugared "] (if r (+ c 100i32) c))))")]))]))

(def prop-sugar-equivalence
  (prop/for-all [[kind sugar-src core-src] gen-sugar-pair]
    (props/reached! kind)
    (= (m/interpret sugar-src) (m/interpret core-src))))

(defn explain-sugar-eq [[kind sugar-src core-src]]
  {:kind kind :sugar (m/interpret sugar-src) :core (m/interpret core-src) :sugar-src sugar-src :core-src core-src})

(defn test-recursive-macros []
  (let [cases [["self-recursive" "(defmacro m [x] `(m ~x))\n(defn ^i32 main [] (m 1i32))"]
               ["mutual-recursive" "(defmacro a [x] `(b ~x))\n(defmacro b [x] `(a ~x))\n(defn ^i32 main [] (a 1i32))"]
               ["growing-recursive" "(defmacro g [x] `(g (+ ~x 1i32)))\n(defn ^i32 main [] (g 0i32))"]]
        bad (for [[nm src] cases
                  :let [res (try (m/checked src) :accepted
                                 (catch clojure.lang.ExceptionInfo ex (:malm/error (ex-data ex)))
                                 (catch Throwable t (str t)))]
                  :when (not= :E110 res)]
              [nm res])]
    (if (empty? bad)
      (do (println (str "ok   recursive macros hit E110 without SOE: " (count cases) " cases")) true)
      (do (println "FAIL recursive macros:" (vec bad)) false))))

;; --- 2. malm.pbt ---

(def pbt-test-src
  "(defenum E [:a :b :c])
(defunion U [:empty] [:num i32] [:flt f32])
(deferror Err [:Fail :Oob])
(defstruct Empty [])
(defstruct BigU64 [^u64 x] {:invariant [(>= x 10000000000000000000u64)]})
(defstruct Contra [^i32 x] {:invariant [(> x 10i32) (< x 5i32)]})
(defarray A3 3 f32)
(defn ^i32 ok-fn [^f32 a ^f64 b ^BigU64 u ^Empty e ^(slice i32) s ^U un ^(! i32 Err) er ^A3 arr]
  (let [_ a _ b _ u _ e _ s _ un _ er _ arr] 1i32))
(defn ^i8 buggy-fn [^i8 x] (+ x 100i8))
(defn ^i32 vacuous-fn [^i32 x] {:requires [(> x 10i32) (< x 5i32)]} x)
(defn ^i32 use-contra [^Contra c] (. c :x))
(defn ^i32 main [] 0i32)")

(def prop-pbt-gen-types
  (let [chk (m/checked pbt-test-src)]
    (prop/for-all [smax (gen/elements [1 3 6])
                   ty (gen/elements [:f32 :f64 :u64 :Empty :BigU64 :E :U [:opt :f32] [:slice :i32] [:err-union :i32 :Err] :A3])]
      (props/reached! (if (keyword? ty) ty (first ty)))
      (binding [pbt/*slice-max* smax]
        (let [xs (gen/sample (pbt/gen-for-type chk ty) 8)]
          (and (= 8 (count xs))
               (case ty
                 :f32 (every? double? xs)
                 :f64 (every? double? xs)
                 :u64 (every? #(and (integer? %) (c/fits? :u64 %)) xs)
                 :Empty (every? #(= {} %) xs)
                 :BigU64 (every? #(>= (get % "f_x") 10000000000000000000N) xs)
                 :E (every? #(#{"a" "b" "c"} %) xs)
                 :U (every? vector? xs)
                 :A3 (every? #(and (vector? %) (= 3 (count %))) xs)
                 (cond (c/slice? ty) (every? #(and (vector? %) (<= (count %) smax)) xs)
                       (c/opt? ty) (every? #(or (nil? %) (double? %)) xs)
                       (c/err-union? ty) (every? #(or (contains? % :malm.interp/ok) (contains? % :malm.interp/err)) xs)
                       :else true))))))))

(defn test-pbt-engine []
  (let [chk (m/checked pbt-test-src)
        ok-r (pbt/test-fn chk "ok-fn" {:trials 25 :solve-reach? false :slice-max 4})
        bug1 (pbt/test-fn chk "buggy-fn" {:trials 100 :solve-reach? false})
        bug2 (pbt/test-fn chk "buggy-fn" {:trials 100 :solve-reach? false :seed (:seed bug1)})
        vac (pbt/test-fn chk "vacuous-fn" {:trials 20 :solve-reach? false})
        ;; contradictory struct bounds must NOT crash gen-for-type construction with AssertionError
        contra-gen (pbt/gen-for-type chk :Contra)
        contra-sample (try (doall (gen/sample contra-gen 1)) :sampled
                           (catch clojure.lang.ExceptionInfo _ :clean-such-that-fail)
                           (catch Throwable t [:bad-crash (str t)]))
        ok? (and (:pass? ok-r) (integer? (:seed ok-r)) (= 25 (:tested ok-r))
                 (not (:pass? bug1)) (integer? (:seed bug1))
                 (= (:fail bug1) (:fail bug2))
                 (not (:pass? vac)) (zero? (:tested vac)) (some? (:vacuous (:fail vac)))
                 (= :clean-such-that-fail contra-sample))]
    (if ok?
      (do (println "ok   malm.pbt engine: f32/f64/u64-large/Empty/Contra, deterministic :seed, vacuous check") true)
      (do (println "FAIL malm.pbt engine:" {:ok ok-r :bug1 bug1 :bug2 bug2 :vac vac :contra contra-sample}) false))))

;; --- 3. malm.core/expanded + source-str roundtrip ---

(def gen-expandable-program
  (gen/let [u64-v (gen/elements [0 1 9223372036854775807 9223372036854775808N 18446744073709551615N])
            x (gen/elements [-5 0 1 7 42])
            s-txt (gen/elements ["hi" "a\nb\tc" "quote\"slash\\" "nul\u0000end"])
            alloc? gen/boolean]
    (str "(defmacro add-twice [v] `(let [t# ~v] (+% t# t#)))\n"
         "(defn ^u64 big [] " u64-v ")\n"
         "(defn " (when alloc? "^:alloc ") "^u64 main []\n"
         "  (let [s " (r/escape-str s-txt) " n (len s)\n"
         "        v (cond (< " x "i32 0i32) (add-twice " x "i32) :else (+ " x "i32 1i32 2i32))]\n"
         "    (bit-xor (big) (as u64 (+% (as i64 n) (as i64 v))))))")))

(def prop-expanded-source-str
  (prop/for-all [src gen-expandable-program]
    (let [want (m/interpret src)
          forms (m/expanded src)
          printed (str/join "\n" (map m/source-str forms))
          got (m/interpret printed)]
      (props/reached! :u64-bigint (str/includes? src "18446744073709551615"))
      (props/reached! :alloc-flag (str/includes? src "^:alloc"))
      (props/reached! :str-nul (str/includes? src "\\0"))
      (and (not (re-find #"defmacro|add-twice|\(cond " printed))
           (not (re-find #"\dN\b" printed))
           (= want got)))))

(defn explain-expanded-source-str [src]
  (let [forms (m/expanded src)
        printed (str/join "\n" (map m/source-str forms))]
    {:src src :printed printed
     :want (m/interpret src)
     :got (try (m/interpret printed) (catch Throwable t (str t)))}))

;; --- 4. Scale probes ---

(defn scale-probe-ok?
  "Exercises deep nesting (depth 120) and wide flat forms (width 300) through
  read -> expand -> check -> interp without StackOverflowError."
  []
  (let [depth 120
        deep-body (reduce (fn [acc _] (str "(+% 1i32 " acc ")")) "0i32" (range depth))
        deep-src (str "(defn ^i32 main [] " deep-body ")")
        deep-res (m/interpret deep-src)
        width 300
        wide-lets (str/join " " (map #(str "x" % " " % "i32") (range width)))
        wide-src (str "(defn ^i32 main [] (let [" wide-lets "] (+ x0 x" (dec width) ")))")
        wide-res (m/interpret wide-src)
        ok? (and (= {:value depth} deep-res) (= {:value (dec width)} wide-res))]
    (if ok?
      (do (println (str "ok   pipeline scale probe: depth " depth " + width " width)) true)
      (do (println "FAIL pipeline scale probe:" {:deep deep-res :wide wide-res}) false))))

(defn -main []
  (and (props/check "expand node->data / data->node roundtrip" 500 prop-node-data-roundtrip
                    :explain explain-node-data
                    :reach #{:map :tagged :multi-flag :str :float})
       (props/check "expand node->data rejects tagged literals and duplicate map keys" 200 prop-node-data-rejects
                    :explain explain-node-data-rejects
                    :reach #{:tagged-non-iobj :dup-map-key})
       (props/check "expand built-in sugar matches desugared core" 200 prop-sugar-equivalence
                    :explain explain-sugar-eq
                    :reach #{:cond :guard :variadic-arith :variadic-logic})
       (test-recursive-macros)
       (props/check "malm.pbt gen-for-type covers floats, large u64, empty struct, composites" 150 prop-pbt-gen-types
                    :reach #{:f32 :f64 :u64 :Empty :BigU64 :E :U :opt :slice :err-union :A3})
       (test-pbt-engine)
       (props/check "core/expanded + source-str roundtrips cleanly (including u64 BigInt)" 100 prop-expanded-source-str
                    :explain explain-expanded-source-str
                    :reach #{:u64-bigint :alloc-flag :str-nul})
       (scale-probe-ok?)))
