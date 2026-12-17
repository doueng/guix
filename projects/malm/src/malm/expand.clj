;; Phase 1: macros. A top-level (defmacro name [args] body...) is Clojure,
;; compiled by snabb's eval into a function on plain data. A call to it gets
;; its arguments as data (lists, vectors, symbols, keywords, integers; a
;; suffixed integer such as 42u32 arrives as the symbol 42u32) and returns data,
;; which becomes nodes again. Each node the macro made keeps the call site's
;; span and names the macro in :from, so errors point at both.
(ns malm.expand
  (:require [clojure.string :as str]
            [malm.read :as r]))

(declare compile-sq-inner)

(def max-expansions
  "Expansions per top-level form, a bound on runaway macros."
  1000)

(defn node->data [n]
  (let [d (case (:k n)
            :list (apply list (map node->data (:items n)))
            :vec (mapv node->data (:items n))
            :map (reduce (fn [m [kn vn]]
                           (let [k (node->data kn)]
                             (when (contains? m k)
                               (r/fail :E108 (str "duplicate key " (pr-str k) " in map") (or (:span kn) [0 0])))
                             (assoc m k (node->data vn))))
                         (array-map)
                         (partition 2 (:items n)))
            :sym (symbol (:v n))
            :kw (keyword (:v n))
            :bool (:v n)
            :int (if (:ty n) (symbol (str (:v n) (name (:ty n)))) (:v n))
            :float (if (:ty n) (symbol (str (:text n) (name (:ty n)))) (:v n))
            :str (:v n))
        m (cond-> {}
            (:tag n) (assoc :tag (symbol (:tag n)))
            (seq (:flags n)) (assoc :malm/flags (:flags n)))]
    (cond (empty? m) d
          (instance? clojure.lang.IObj d) (with-meta d m)
          :else (r/fail :E108 (str "cannot attach metadata to literal " (pr-str d)) (or (:span n) [0 0])))))

(defn data->node [d span from]
  (let [base {:span span :from from}
        n (cond
            (or (seq? d) (list? d)) (assoc base :k :list :items (mapv #(data->node % span from) d))
            (vector? d) (assoc base :k :vec :items (mapv #(data->node % span from) d))
            (map? d) (assoc base :k :map :items (vec (mapcat (fn [[k v]] [(data->node k span from) (data->node v span from)]) d)))
            (boolean? d) (assoc base :k :bool :v d)
            (integer? d) (assoc base :k :int :v d)
            (string? d) (assoc base :k :str :v d)
            ;; a double a macro computed: its shortest printed form, which
            ;; reads back to the same double
            (and (double? d) (r/parse-float (str d))) (assoc base :k :float :v d :text (str d))
            ;; symbols and keywords a macro builds pass the reader's checks
            ;; (E101 dots, E102 bad keywords, E103 numbers), so a macro can
            ;; produce nothing the reader would refuse (T500)
            (or (keyword? d) (symbol? d))
            (let [tok (if (keyword? d) (str ":" (subs (str d) 1)) (str d))
                  end (r/token-end tok 0)
                  gensym? (and (symbol? d) (> (count tok) 1) (= end (dec (count tok))) (= \# (.charAt tok end)))]
              (when-not (and (seq tok) (or (= (count tok) end) gensym?))
                (r/fail :E108 (str "macro returned " (pr-str d) ", which Malm cannot read back") span))
              (let [an (try (r/atom-node (if gensym? (subs tok 0 end) tok) span)
                            (catch clojure.lang.ExceptionInfo x
                              (throw (ex-info (ex-message x) (assoc (ex-data x) :from from)))))]
                (when (and gensym? (not= :sym (:k an)))
                  (r/fail :E108 (str "macro returned " (pr-str d) ", which Malm cannot read back") span))
                (merge (if gensym? (assoc an :v tok) an) base)))
            :else (r/fail :E108 (str "macro returned " (pr-str d) ", which Malm cannot express") span))
        m (meta d)
        t (some-> m :tag str)
        kw-fls (keep (fn [[k v]]
                       (when (and (true? v) (keyword? k) (not= k :tag) (not= k :malm/flags))
                         (subs (str k) 1)))
                     m)
        fls (vec (distinct (concat (:malm/flags m) kw-fls)))]
    (cond-> n
      t (assoc :tag t)
      (seq fls) (assoc :flags fls))))

(defn- sq-form?
  [d op]
  (and (seq? d) (= op (first d)) (= 2 (count d))))

(defn syntax-quote
  "Clojure code that builds form d, a syntax-quote's body: unquote ~x is x,
  ~@xs splices xs into the list or vector around it, name# is a fresh symbol
  (one per name in this syntax-quote, each time the code runs), and any other
  symbol stands for itself, unqualified, since Malm has no namespaces. A
  tag such as ^i32 on a symbol or list stays on it."
  [d]
  (let [gens (atom {})
        walk (fn walk [d]
               (let [code (cond
                            (sq-form? d 'unquote) (second d)
                            (sq-form? d 'unquote-splicing)
                            (throw (ex-info "~@ splices only inside a list or vector" {}))
                            (sq-form? d 'syntax-quote)
                            (throw (ex-info "a syntax-quote inside a syntax-quote is not supported" {}))
                            (and (symbol? d) (str/ends-with? (name d) "#"))
                            (or (@gens d)
                                (let [g (gensym "sqg")]
                                  (swap! gens assoc d g)
                                  g))
                            (symbol? d) (list 'quote d)
                            (or (seq? d) (vector? d) (map? d))
                            (let [items (if (map? d) (mapcat identity d) d)
                                  parts (mapv (fn [x] (if (sq-form? x 'unquote-splicing)
                                                       (second x)
                                                       (list 'list (walk x))))
                                             items)
                                  cat (cons 'concat parts)]
                              (cond (seq? d) (list 'apply 'list cat)
                                    (vector? d) (list 'vec cat)
                                    :else (list 'apply 'array-map cat)))
                            :else d)
                     m (dissoc (meta d) :line :column :end-line :end-column)]
                 (cond (empty? m) code
                       ;; ^i32 ~name: the tag goes on the name's value
                       (sq-form? d 'unquote) (list 'vary-meta code 'merge (list 'quote m))
                       :else (list 'with-meta code (list 'quote m)))))
        body (walk d)]
    (if (seq @gens)
      (list 'let (vec (mapcat (fn [[s g]] [g (list 'symbol (list 'str (subs (name s) 0 (dec (count (name s))))
                                                                  "__" (list 'swap! 'malm.expand/gensym-counter 'inc)))])
                              @gens))
            body)
      body)))

(def gensym-counter
  "Fresh numbers for name# symbols (and gensym), counted per process: no
  two expansions share one."
  (atom 0))

(defn compile-sq
  "Macro body data d with each syntax-quote replaced by the code that builds it."
  [d]
  (cond
    (sq-form? d 'syntax-quote) (syntax-quote (compile-sq-inner (second d)))
    (or (sq-form? d 'unquote) (sq-form? d 'unquote-splicing))
    (throw (ex-info "~ and ~@ stand only inside a syntax-quote `" {}))
    (seq? d) (with-meta (apply list (map compile-sq d)) (meta d))
    (vector? d) (with-meta (mapv compile-sq d) (meta d))
    (map? d) (with-meta (into {} (map (fn [[k v]] [(compile-sq k) (compile-sq v)]) d)) (meta d))
    :else d))

(defn compile-sq-inner
  "A syntax-quote's body with the syntax-quotes inside its unquotes compiled."
  [d]
  (cond
    (or (sq-form? d 'unquote) (sq-form? d 'unquote-splicing))
    (with-meta (list (first d) (compile-sq (second d))) (meta d))
    (seq? d) (with-meta (apply list (map compile-sq-inner d)) (meta d))
    (vector? d) (with-meta (mapv compile-sq-inner d) (meta d))
    (map? d) (with-meta (into {} (map (fn [[k v]] [(compile-sq-inner k) (compile-sq-inner v)]) d)) (meta d))
    :else d))

(defn head [n]
  (when (and (= :list (:k n)) (= :sym (:k (first (:items n)))))
    (:v (first (:items n)))))

(defn define-macro
  "The function a defmacro node defines."
  [n]
  (let [[_ nm args & body] (:items n)]
    (when-not (and (= :sym (:k nm)) (= :vec (:k args)))
      (r/fail :E109 "defmacro wants a name and an argument vector" (:span n)))
    {:name (:v nm)
     :span (:span n)
     ;; a body the host cannot compile is the macro's error, at its span (T500)
     :f (try (eval (list* 'fn (node->data args) (map (comp compile-sq node->data) body)))
             (catch clojure.lang.ExceptionInfo e
               (if (:malm/error (ex-data e))
                 (throw e)
                 (r/fail :E109 (str "defmacro " (:v nm) " does not compile: " (ex-message e)) (:span n))))
             (catch Exception e
               (r/fail :E109 (str "defmacro " (:v nm) " does not compile: " (ex-message e)) (:span n))))}))

(defn- mk
  "A list node of items at n's span, as if the person had written it there."
  [n items]
  (cond-> {:k :list :items (vec items) :span (:span n)} (:from n) (assoc :from (:from n))))

(defn- sym-node [n s] (cond-> {:k :sym :v s :span (:span n)} (:from n) (assoc :from (:from n))))

(defn- kw? [n v] (and (= :kw (:k n)) (= v (:v n))))

(defn- binding-vec
  "The [name expr] vector of a :some or :let clause, or E112."
  [what clause-kw b]
  (when-not (and (= :vec (:k b)) (= 2 (count (:items b))) (= :sym (:k (first (:items b)))))
    (r/fail :E112 (str what " :" clause-kw " wants [name expr]") (:span b)))
  b)

(defn- clauses
  "The clauses of cond's or guard!'s items: {:test n :then n} | {:some vec
  :then n} | {:let vec} | {:else n}; E112 for a malformed one."
  [what items]
  (loop [xs items out []]
    (if-let [[a & more] (seq xs)]
      (cond
        (kw? a "let") (let [[b & more] more] (recur more (conj out {:let (binding-vec what "let" (or b a))})))
        (kw? a "some") (let [[b t & more] more]
                          (when-not t (r/fail :E112 (str what " :some wants [name expr] and a value") (:span a)))
                          (recur more (conj out {:some (binding-vec what "some" b) :then t})))
        (kw? a "else") (let [[t & more] more]
                          (when-not t (r/fail :E112 (str what " :else wants a value") (:span a)))
                          (when (seq more) (r/fail :E112 (str what " :else must be the last clause") (:span (first more))))
                          (recur more (conj out {:else t})))
        :else (let [[t & more] more]
                (when-not t (r/fail :E112 (str what " wants a test and a value") (:span a)))
                (recur more (conj out {:test a :then t}))))
      out)))

(defn- sugar-andor
  "(and a b c ...) as (and a (and b c ...)): Malm's and and or take two."
  [n]
  (let [[h & args] (:items n)]
    (when (> (count args) 2)
      (mk n [h (first args) (mk n (cons h (rest args)))]))))

(defn- sugar-cond
  "(cond test v ... :else d): nested ifs. A :some [x e] v clause is if-some,
  a :let [x e] clause binds x for the clauses after it. An :else comes last."
  [n]
  (let [cs (clauses "cond" (rest (:items n)))]
    (when-not (:else (last cs))
      (r/fail :E112 "cond wants an :else clause last (Malm's if has two branches)" (:span n)))
    (reduce (fn [acc c]
              (cond (:let c) (mk n [(sym-node n "let") (:let c) acc])
                    (:some c) (mk n [(sym-node n "if-some") (:some c) (:then c) acc])
                    (:test c) (mk n [(sym-node n "if") (:test c) (:then c) acc])
                    :else (r/fail :E112 "cond's :else must be the last clause" (:span n))))
            (:else (last cs))
            (reverse (butlast cs)))))

(defn- sugar-guard
  "(guard! [test else ...] body...): each test must hold, else the guard! is
  that clause's else value; a :some [x e] else clause binds x to e's value
  when e is some, and a :let [x e] clause binds x. Then the body, flat,
  instead of nested ifs and if-somes."
  [n]
  (let [[_ cv & body] (:items n)]
    (when-not (and cv (= :vec (:k cv)) (seq body))
      (r/fail :E112 "guard! wants a clause vector and a body" (:span n)))
    (let [cs (clauses "guard!" (:items cv))
          tail (if (= 1 (count body)) (first body) (mk n (cons (sym-node n "do") body)))]
      (reduce (fn [acc c]
                (cond (:let c) (mk n [(sym-node n "let") (:let c) acc])
                      (:some c) (mk n [(sym-node n "if-some") (:some c) acc (:then c)])
                      (:test c) (mk n [(sym-node n "if") (:test c) acc (:then c)])
                      :else (r/fail :E112 "guard! has no :else clause: each test has its own else value" (:span n))))
              tail
              (reverse cs)))))

(defn- sugar-arith
  "(+ a b c ...) as (+ (+ a b) c) ...: the operations run left to right, each
  checked for overflow at its own type, as two-operand calls would."
  [n]
  (let [[h & args] (:items n)]
    (when (> (count args) 2)
      (mk n [h (mk n (cons h (butlast args))) (last args)]))))

(def sugar
  "Built-in forms that rewrite to core forms before the checker: a node, or
  nil when the form is core already. A defmacro of the same name wins."
  {"and" sugar-andor "or" sugar-andor "cond" sugar-cond "guard!" sugar-guard
   "+" sugar-arith "-" sugar-arith "*" sugar-arith})

(defn expand
  "n with every macro call expanded, outermost first."
  [macros n budget]
  (let [h (head n)]
    (cond
      (and h (macros h))
      (do (when (<= @budget 0) (r/fail :E110 (str "more than " max-expansions " expansions") (:span n)))
          (swap! budget dec)
          (let [{:keys [f span]} (macros h)
                arg-data (mapv node->data (rest (:items n)))
                out (try (apply f arg-data)
                         (catch Exception e
                           (r/fail :E111 (str "macro " h " threw: " (ex-message e)) (:span n))))]
            (recur macros (data->node out (:span n) {:macro h :span span}) budget)))
      (and h (sugar h) ((sugar h) n))
      (do (when (<= @budget 0) (r/fail :E110 (str "more than " max-expansions " expansions") (:span n)))
          (swap! budget dec)
          (recur macros ((sugar h) n) budget))
      (#{:list :vec :map} (:k n)) (update n :items (fn [xs] (mapv #(expand macros % budget) xs)))
      :else n)))

(defn splice-do [n]
  (if (= "do" (head n))
    (mapcat splice-do (rest (:items n)))
    [n]))

(defn no-dotted!
  "A dotted name (a.b) names a namespace: in an ns form only (E101)."
  [n]
  (doseq [x (tree-seq #(#{:list :vec :map} (:k %)) :items n)
          :when (and (= :sym (:k x)) (str/includes? (:v x) ".") (not= "." (:v x))
                     (not (re-matches #"\.[xyzw]{1,4}|\.[rgba]{1,4}" (:v x))))]
    (r/fail :E101 (str "dot inside symbol " (:v x) ": write (. x :field), no dot-chain sugar") (:span x))))

(defn expand-all
  "The program's forms without its defmacros, every macro call expanded.
  A top-level (do ...) produced by a macro splices into top-level forms.
  Only an ns form may hold a dotted (namespace) name."
  [forms]
  (doseq [f forms :when (not (#{"ns" "defmacro" "defnative"} (head f)))] (no-dotted! f))
  (loop [forms forms macros {} out []]
    (if-let [[f & more] (seq forms)]
      (if (= "defmacro" (head f))
        (let [m (define-macro f)] (recur more (assoc macros (:name m) m) out))
        (let [e (expand macros f (atom max-expansions))]
          (if (= "do" (head e))
            (recur (concat (splice-do e) more) macros out)
            (recur more macros (conj out e)))))
      (do (doseq [f out :when (not (#{"ns" "defnative"} (head f)))] (no-dotted! f))
          out))))
