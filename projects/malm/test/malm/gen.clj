;; Random Malm programs for the differential test. Each case first draws a
;; policy (swarm testing): which forms are on, which integer types appear,
;; how deep expressions go, how many helper functions there are, and how
;; often a literal is made ill-typed on purpose. Literals come from a
;; boundary menu of each type (0, 1, -1, min, max and their neighbours).
;; Loops are always bounded: the counter is unique, every recur adds 1 to it,
;; and the exit branch cannot recur, so every generated program terminates
;; (a fold over a slice ends at its length).
;; M3 forms: each program declares an enum E and an array type A; match,
;; optionals (some, nil, or-else, if-some) and slices of array parameters
;; (subslice, len, aget) are policy forms like the rest. Half the policies
;; aim at them: every helper takes an A and each function first calls the
;; one before it, so slice code runs and slices reach slice parameters.
;; Generics and allocation (T518): a third of the policies declare a
;; (defgeneric G [T ^usize n ^K k]) holding a (buf T) and an ^:alloc helper
;; hbuf, and main, ^:alloc, calls G/make, G/put, G/at, G/score and
;; G/release at an instance drawn per case (gen-generic, gen-alloc-main).
(ns malm.gen
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [malm.check :as c]
            [malm.expand :as x]
            [malm.interp :as i]
            [malm.read :as r]))

(def int-types [:i8 :i16 :i32 :i64 :u8 :u16 :u32 :u64 :usize])
(def forms [:lit :local :cast :arith :if :let :loop :block :escape :call :do :let-mut :set :match :opt :slice])
(def variant-names [:a :b :c :d])

;; Types the generator draws: an integer keyword or :bool; :E, the policy's
;; enum; :A, its array (a parameter type only, so every array a subslice
;; takes is a parameter, as E227 wants); [:opt T]; [:slice T].
(defn int-t? [t] (boolean (some #{t} int-types)))
(defn opt-t? [t] (and (vector? t) (= :opt (first t))))
(defn slice-t? [t] (and (vector? t) (= :slice (first t))))

(defn tag
  "The Malm type tag of t: i32, E, (? i32), (slice u8)."
  [t]
  (cond (keyword? t) (symbol (name t))
        (opt-t? t) (list '? (tag (second t)))
        :else (list 'slice (tag (second t)))))

(defn tagged [s t] (with-meta s {:tag (tag t)}))
(def arith-ops ["+" "-" "*" "+%" "-%" "*%" "quot" "rem" "bit-and" "bit-or" "bit-xor" "shl" "shr" "min" "max"])
(def pool '[a b c d])

(defn menu
  "The boundary values of type t."
  [t]
  (let [[lo hi] (c/int-range t)]
    (vec (distinct (filter #(c/fits? t %) [0 1 2 -1 -2 3 -7 7 10 -100 lo (inc' lo) hi (dec' hi) (quot hi 2) (inc' (quot hi 2)) 255 256 65535 65536 2147483647 2147483648])))))

(defn extremes
  "The values where a type's arithmetic changes behaviour: MIN, MAX, -1, 0, 1."
  [t]
  (let [[lo hi] (c/int-range t)] (vec (distinct (filter #(c/fits? t %) [lo hi -1 0 1])))))

(defn lit-value [t]
  (gen/frequency [[2 (gen/elements (extremes t))]
                  [4 (gen/elements (menu t))]
                  [1 (gen/fmap #(i/wrap t %) gen/large-integer)]]))

(defn suffixed [v t] (symbol (str v (name t))))

(defn edge-pairs
  "Operand pairs at the boundaries of t, so (rem MIN -1), (quot MIN -1),
  (* MIN -1), (+ MAX 1) and friends are drawn on purpose, not by luck: two
  independent menu draws pair MIN with -1 about once in 300 (T500)."
  [t]
  (let [[lo hi] (c/int-range t)]
    (vec (distinct (filter (fn [[a b]] (and (c/fits? t a) (c/fits? t b)))
                           [[lo -1] [lo 1] [lo 2] [lo lo] [lo hi] [hi lo] [hi 1] [hi -1] [hi 2] [hi hi]
                            [-1 lo] [-1 -1] [0 hi] [0 lo] [1 hi] [-1 hi]])))))

(defn op-edges
  "The boundary pair where op itself breaks in t: MIN by -1 for division and
  multiplication, MAX + 1, MIN - 1, and the extremes for bit operations."
  [op t]
  (let [[lo hi] (c/int-range t)
        s? (c/signed? t)]
    (case op
      ;; MIN by 3 and MAX by -2 leave remainders of mixed sign (:rem-mixed-signs)
      ("quot" "rem") (if s? [[lo -1] [lo -1] [lo -1] [lo 3] [hi -2]] [[hi 1] [0 hi] [hi 2]])
      ("*" "*%") (if s? [[lo -1] [-1 lo]] [[hi 2] [hi hi]])
      ("+" "+%") [[hi 1] [1 hi]]
      ("-" "-%") [[lo 1]]
      ("shl" "shr") (let [b (c/int-bits t)]
                      (cond-> [[lo 0] [hi 1] [lo (dec b)] [hi (dec b)] [lo b] [hi b]]
                        s? (conj [lo -1])))
      ("min" "max") [[lo hi] [hi lo] [lo lo] [hi hi]]
      [[lo hi] [hi hi] [lo lo]])))

(defn edge-arith
  "(op a b) with a boundary pair of t as typed literals, or with a bound
  through let so the value reaches the operation through a variable. Three
  in four pairs are op's own edge (op-edges), the rest any boundary pair."
  [p t]
  ;; with :aim-div, half the ops are rem or quot: MIN by -1 is their edge
  (gen/let [op (if (:aim-div p)
                (gen/one-of [(gen/elements (:arith p)) (gen/elements ["rem" "quot"])])
                (gen/elements (:arith p)))
            [a b] (gen/frequency [[3 (gen/elements (op-edges op t))] [1 (gen/elements (edge-pairs t))]])
            via-let gen/boolean
            s (gen/elements pool)]
    (if via-let
      (list 'let [(tagged s t) (suffixed a t)] (list (symbol op) s (suffixed b t)))
      (list (symbol op) (suffixed a t) (suffixed b t)))))


(defn gen-lit
  "A literal of type t; unsuffixed only where the checker knows the type.
  With the policy's :bad rate it is a literal of another type instead;
  when :bad is 0, never generates an intentionally ill-typed literal."
  [p t known?]
  (gen/let [bad (if (zero? (:bad p))
                  (gen/return false)
                  (gen/frequency [[(- 1000 (:bad p)) (gen/return false)] [(:bad p) (gen/return true)]]))
            other (gen/elements (remove #{t} int-types))
            v (lit-value t)
            v2 (lit-value other)
            plain gen/boolean]
    (cond bad (suffixed v2 other)
          (and known? plain) v
          :else (suffixed v t))))

(defn fresh [st prefix] (symbol (str prefix (swap! st inc))))

(declare gx gbool gcall leaf)

(defn locals-of [env t] (for [[s ty] (:locals env) :when (= ty t)] s))

(defn plain-leaf [p env t known?]
  (let [locals (locals-of env t)]
    (if (and (seq locals) (contains? (:on p) :local))
      (gen/one-of [(gen-lit p t known?) (gen/elements locals)])
      (gen-lit p t known?))))

(defn later-operand
  "A literal or local, or now and then (set! s v) for a let-mut s of type t:
  a write after a read of s in the same operation (reach :set-in-later-operand,
  the case emit/hoist exists for, came from compound forms alone in about 3%
  of programs, T507)."
  [p env t]
  (let [muts (for [[s ty] (:locals env) :when (and (= ty t) (contains? (:muts env) s))] s)]
    (if (and (seq muts) (contains? (:on p) :set))
      (gen/frequency [[2 (plain-leaf p env t true)]
                      [1 (gen/let [s (gen/elements muts) v (plain-leaf p env t true)] (list 'set! s v))]])
      (plain-leaf p env t true))))

(defn sources
  "[s n] for each local a slice of u can be taken of: an array parameter
  (n its length) or a slice (n not known here)."
  [p env u]
  (for [[s ty] (:locals env)
        :when (or (and (= ty :A) (contains? (:params env) s) (= u (get-in p [:array :elem])))
                  (= ty [:slice u]))]
    [s (when (= ty :A) (get-in p [:array :len]))]))

(defn slice-elems
  "The element types of the slices that can be taken in env."
  [p env]
  (distinct (keep (fn [[s ty]]
                    (cond (and (= ty :A) (contains? (:params env) s)) (get-in p [:array :elem])
                          (slice-t? ty) (second ty)))
                  (:locals env))))

(defn can-gen? [p env t] (or (not (slice-t? t)) (boolean (seq (sources p env (second t))))))

(defn gbound
  "subslice bounds [lo hi] for a source of n elements (nil when not known):
  mostly in range and not empty (an empty slice has nothing to read), now
  and then empty, just past the end, reversed, or an expression that may be
  negative (reach :subslice-bounds-trap)."
  [p env d n]
  (let [m (or n 2)]
    (gen/frequency
     [[(if (pos? m) 6 0) (gen/let [hi (gen/choose 1 (max 1 m)) lo (gen/choose 0 (dec hi))] [lo hi])]
      [1 (gen/let [lo (gen/choose 0 m)] [lo lo])]
      [1 (gen/elements [[0 (inc m)] [m (inc m)] [(inc m) (inc m)] [1 0]])]
      [1 (gen/let [t (gen/elements (:types p)) lo (gx p env t (min d 1) false) hi (gen/choose 0 m)] [lo hi])]])))

(defn gslice
  "[form n]: a slice of u and its length n when known: a slice local, a
  subslice of a source, or with depth left a subslice of a subslice."
  [p env u d]
  (let [env (dissoc env :tail)
        sub (fn [[f n] [lo hi]]
              [(list 'subslice f lo hi) (when (and n (integer? lo) (<= 0 lo hi n)) (- hi lo))])]
    (if (pos? d)
      (gen/frequency
       [[3 (gslice p env u 0)]
        [1 (gen/let [[f n] (gslice p env u (dec d)) b (gbound p env d n)] (sub [f n] b))]])
      (gen/let [[s n] (gen/elements (sources p env u))
                b (gbound p env d n)
                whole gen/boolean]
        (if (and (nil? n) whole) [s nil] (sub [s n] b))))))

(defn gindex
  "An index into slice f of length n (nil when not known): mostly in
  range, now and then n itself, (- (len f) 1) (an overflow when f is
  empty) or an expression of any integer type."
  [p env d f n]
  (let [m (or n 2)]
    (gen/frequency (cond-> [[1 (gen/return m)]
                            [1 (gen/return (list '- (list 'len f) 1))]
                            [1 (gen/let [t (gen/elements (:types p))] (gx p env t (min d 1) false))]]
                     (pos? m) (conj [5 (gen/choose 0 (dec m))])))))

(defn garray
  "A value of the policy's array type A: (array-repeat A v), now and then
  with one element set by aset (an index one past the end traps)."
  [p env]
  (let [{:keys [len elem]} (:array p)]
    (gen/let [v (leaf p env elem true) w (leaf p env elem true)
              i (gen/frequency [[5 (gen/choose 0 (dec len))] [1 (gen/return len)]])
              set? gen/boolean]
      (let [base (list 'array-repeat 'A v)] (if set? (list 'aset base i w) base)))))

(defn typed-leaf
  "A leaf of a type that is not an integer: a local, or a literal of it. A
  variant or nil only where the checker knows the type; elsewhere it goes
  through a tagged let."
  [p env t known?]
  (let [locals (locals-of env t)
        lit (cond
              (= t :bool) (gen/elements [true false])
              (= t :E) (let [g (gen/elements (:enum p))]
                         (if known? g (gen/fmap (fn [k] (list 'let [(tagged 'v :E) k] 'v)) g)))
              (opt-t? t) (gen/frequency [[1 (gen/return (if known? (symbol "nil") (list 'let [(tagged 'v t) (symbol "nil")] 'v)))]
                                         [2 (gen/fmap #(list 'some %) (leaf p env (second t) known?))]])
              (= t :S) (gen/let [x (leaf p env :i32 true) f (gbool p env 0)] (list 'S x f))
              (= t :A) (garray p env)
              (slice-t? t) (gen/fmap first (gslice p env (second t) 1)))]
    (if (and (seq locals) (not (slice-t? t))) (gen/one-of [lit (gen/elements locals)]) lit)))

(defn leaf
  "A literal or local, or with the policy's arith weight an operation on two,
  so arithmetic is dense even where the depth budget has run out."
  [p env t known?]
  (cond
    (not (int-t? t)) (typed-leaf p env t known?)
    (contains? (:on p) :arith)
    (gen/frequency
     (cond-> [[3 (plain-leaf p env t known?)]
              [(get (:weights p) :arith 1)
               (gen/let [op (gen/elements (:arith p)) a (plain-leaf p env t known?) b (later-operand p env t)]
                 (list (symbol op) a b))]]
             (pos? (:edge p)) (conj [(:edge p) (edge-arith p t)])))
    :else (plain-leaf p env t known?)))

(defn tail-jumps
  "recur and break forms allowed at this tail position for type t."
  [p env t]
  (let [lp (get-in env [:tail :loop])
        blocks (get-in env [:tail :blocks])]
    (concat
     (when lp
       [(gen/let [vs (apply gen/tuple (gen/return 0) (for [[_ ty] (:vars lp)] (gx p (dissoc env :tail) ty 1 true)))]
          (apply list 'recur (list '+ (:counter lp) 1) (rest vs)))])
     (for [[lbl bt bk?] blocks]
       (gen/fmap #(list 'break lbl %) (gx p (dissoc env :tail) bt 1 bk?))))))

(defn bind-local
  "env with s bound to type t. A let or loop binding shadows a let-mut or
  parameter of that name, so s is no longer a place set! may write or an
  array parameter subslice may borrow."
  [env s t]
  (-> env
      (update :locals #(conj (vec (remove (fn [[s2]] (= s2 s)) %)) [s t]))
      (update :muts (fnil disj #{}) s)
      (update :params (fnil disj #{}) s)))

(defn bind-mut [env s t] (-> (bind-local env s t) (update :muts (fnil conj #{}) s)))

(defn gescape
  "A break out of an expression: (if c (break :b v) x) of type t, to any
  enclosing block (:escapes outlives the tail), so anywhere an operand, a
  binding or a statement stands (reach :break-in-expression,
  :break-across-block). The break arm is now and then a do or let that ends
  in one: a branch with no value of its own (emit gives it no Zig label).
  Half take the break for sure, so it runs."
  [p env t d known?]
  (let [env- (dissoc env :tail)
        sub (fn [ty k?] (gx p env- ty (dec d) k?))]
    (gen/let [[lbl bt bk?] (gen/elements (:escapes env))
              cnd (gbool p env- (dec d))
              sure gen/boolean
              v (gx p env- bt 1 bk?)
              x (sub t known?)
              ty (gen/elements (:types p))
              s (sub ty false)
              arm (gen/elements [:bare :bare :do :let])
              flip gen/boolean]
      (let [brk (list 'break lbl v)
            brk (case arm
                  :bare brk
                  :do (list 'do s brk)
                  :let (list 'let [(tagged 'e ty) s] brk))
            cnd (if sure (not flip) cnd)]
        (if flip (list 'if cnd x brk) (list 'if cnd brk x))))))

(defn compound
  "[weight generator] pairs of the compound forms of type t that the policy
  has on, weighted by the policy."
  [p env t d known?]
  (let [on (:on p)
        sub (fn [ty k?] (gx p (dissoc env :tail) ty (dec d) k?))
        same (fn [env2] (gx p env2 t (dec d) known?))
        w (fn [form g] [(get (:weights p) form 1) g])
        env- (dissoc env :tail)
        payload? (or (int-t? t) (= t :E))]
    (cond-> []
      (and (on :arith) (int-t? t))
      (conj (w :arith (gen/let [op (gen/elements (:arith p)) a (sub t known?) b (sub t known?)] (list (symbol op) a b))))
      (on :if)
      (conj (w :if (gen/let [cnd (gbool p (dissoc env :tail) (dec d)) a (same env) b (same env)] (list 'if cnd a b))))
      (and (on :cast) (int-t? t))
      (conj (w :cast (gen/let [from (gen/elements (:types p)) op (gen/elements ['as 'trunc])
                             ;; with the edge policy, often MIN or MAX of the source
                             ;; type: the values a narrowing or sign change breaks
                               e (if (pos? (:edge p))
                                   (let [misfits (vec (remove #(c/fits? t %) (extremes from)))]
                                     (gen/frequency (cond-> [[2 (sub from false)] [1 (gen/fmap #(suffixed % from) (gen/elements (extremes from)))]]
                                                      (seq misfits) (conj [2 (gen/fmap #(suffixed % from) (gen/elements misfits))]))))
                                   (sub from false))]
                      (if (and (= op 'trunc) (<= (c/int-bits t) (c/int-bits from))) (list 'trunc (symbol (name t)) e) (list 'as (symbol (name t)) e)))))
      (on :let)
      (conj (w :let (gen/let [s (gen/elements pool) ty (gen/elements (into [:bool] (concat (:vtypes p) (filter #(can-gen? p env %) (:stypes p))))) tag? gen/boolean
                              init (if (= ty :bool) (gbool p (dissoc env :tail) (dec d)) (sub ty tag?))
                              body (same (bind-local env s ty))]
                     (list 'let [(if tag? (tagged s ty) s) init] body))))
      (on :let-mut)
      (conj (w :let-mut (gen/let [s (gen/elements pool)
                                  ty (gen/elements (into [:bool :S :A] (:types p)))
                                  tag? gen/boolean
                                  init (if (= ty :bool) (gbool p env- (dec d)) (sub ty tag?))
                                  body (same (bind-mut env s ty))]
                          (list 'let-mut [(if tag? (tagged s ty) s) init] body))))
      ;; (set! s e) is an expression: its value is e's. It lands anywhere an
      ;; operand can, so a write often happens between reads of s
      (and (on :set) (not (slice-t? t)))
      (into (concat
             (for [[s ty] (:locals env) :when (and (= ty t) (contains? (:muts env) s))]
               (w :set (gen/fmap #(list 'set! s %) (sub t true))))
             (when (= t :i32)
               (for [[s ty] (:locals env) :when (and (= ty :S) (contains? (:muts env) s))]
                 (w :set (gen/fmap #(list 'set! (list '. s :sx) %) (sub :i32 true)))))
             (when (= t (get-in p [:array :elem]))
               (for [[s ty] (:locals env) :when (and (= ty :A) (contains? (:muts env) s))]
                 (w :set (gen/let [i (gen/choose 0 (dec (get-in p [:array :len])))
                                   v (sub t true)]
                           (list 'set! (list 'aget s i) v)))))))
      (on :do)
      (conj (w :do (gen/let [ty (gen/elements (:types p)) s (sub ty false) e (same env)] (list 'do s e))))
      ;; a block of unknown type would need its breaks typed: an enum
      ;; variant or nil there is E202
      (and (on :block) (or known? (int-t? t)))
      ;; with :escape on, half the blocks open with a statement that may
      ;; break out of it (reach :break-in-expression)
      (conj (w :block (gen/bind (gen/fmap (fn [_] (keyword (str "b" (swap! (:st p) inc)))) (gen/return 0))
                                (fn [lbl]
                                  (let [env2 (-> env
                                                 (update-in [:tail :blocks] (fnil conj []) [lbl t known?])
                                                 (update :escapes (fnil conj []) [lbl t known?]))]
                                    (gen/let [pre (if (on :escape)
                                                    (gen/one-of [(gen/return nil)
                                                                 (gen/bind (gen/elements (:types p)) #(gescape p (dissoc env2 :tail) % (dec d) false))])
                                                    (gen/return nil))
                                              body (gx p env2 t (dec d) known?)]
                                      (list 'block lbl (if pre (list 'do pre body) body))))))))
      (and (on :escape) (seq (:escapes env)))
      (conj (w :escape (gescape p env t d known?)))
      (on :call)
      (into (for [f (:fns env) :when (and (= t (:ret f)) (every? #(can-gen? p env %) (:params f)))]
              (w :call (gcall p env f d))))
      (on :loop)
      (conj (w :loop (gen/let [ctype (gen/elements (:types p))
                               n (gen/elements [0 1 2 5 17])
                      ;; distinct loop names: a repeated name would be one variable
                               vars (gen/fmap #(vec (vals (into {} (map (fn [[s ty]] [s [s ty]]) %))))
                                              (gen/vector (gen/tuple (gen/elements pool) (gen/elements (:vtypes p))) 0 2))]
                      (let [i (symbol (str "i" (swap! (:st p) inc)))
                            env1 (bind-local env i ctype)
                            env2 (reduce (fn [e [s ty]] (bind-local e s ty)) env1 vars)]
                        (gen/let [inits (second (reduce (fn [[e g] [s ty]]
                                                          [(bind-local e s ty)
                                                           (gen/bind g (fn [acc] (gen/fmap #(conj acc %) (gx p (dissoc e :tail) ty (dec d) true))))])
                                                        [env1 (gen/return [])]
                                                        vars))
                                  body (gx p (assoc-in env2 [:tail :loop] {:counter i :vars vars}) t (dec d) known?)
                                  exit (gx p (update env2 :tail dissoc :loop) t (dec d) known?)]
                          (list 'loop (into [i (suffixed 0 ctype)] (mapcat (fn [[s ty] init] [(tagged s ty) init]) vars inits))
                                (list 'if (list '< i (suffixed n ctype)) body exit)))))))
      ;; match arms keep the tail, so a recur or break can stand in one
      ;; (reach :match-in-tail)
      (on :match)
      (conj (w :match (gen/let [e (gx p env- :E (dec d) false)
                                arms (apply gen/tuple (for [_ (:enum p)] (same env)))]
                        (apply list 'match e (interleave (:enum p) arms)))))
      (and (on :opt) payload?)
      (conj (w :opt (gen/let [o (gx p env- [:opt t] (dec d) false) fb (sub t true)] (list 'or-else o fb))))
      (on :opt)
      (conj (w :opt (gen/let [u (gen/elements (:payloads p)) x (gen/elements pool)
                              o (gx p env- [:opt u] (dec d) false)
                              a (gx p (bind-local env x u) t (dec d) known?)
                              b (same env)]
                      (list 'if-some [x o] a b))))
      (and (on :slice) (int-t? t) (seq (sources p env t)))
      (conj (w :slice (gen/let [[f n] (gslice p env- t (min 2 (dec d))) i (gindex p env- (dec d) f n)] (list 'aget f i))))
      ;; a fold over every element, as segel's slice loops are: each read in
      ;; bounds (reach :slice-read), mostly with wrapping operations
      (and (on :slice) (int-t? t) (seq (sources p env t)))
      (conj (w :slice (gen/let [[f _] (gslice p env- t (min 2 (dec d)))
                                op (gen/elements ["+%" "-%" "*%" "bit-xor" "+" "bit-or"])
                                init (sub t true)]
                        (list 'loop [(tagged 'j :usize) 0 (tagged 'acc t) init]
                              (list 'if (list '< 'j (list 'len f))
                                    (list 'recur (list '+ 'j 1) (list (symbol op) 'acc (list 'aget f 'j)))
                                    'acc)))))
      ;; an element of another type, converted (may trap :cast)
      (and (on :slice) (int-t? t) (seq (remove #{t} (slice-elems p env))))
      (conj [1 (gen/let [u (gen/elements (remove #{t} (slice-elems p env)))
                         [f n] (gslice p env- u (min 2 (dec d))) i (gindex p env- (dec d) f n)]
                 (list 'as (tag t) (list 'aget f i)))])
      (and (on :slice) (int-t? t) (seq (slice-elems p env)))
      (conj (w :slice (gen/let [u (gen/elements (slice-elems p env)) [f _] (gslice p env- u (min 2 (dec d)))]
                        (list 'as (tag t) (list 'len f))))))))

(defn gcall
  "(f args) with an argument of each parameter type; a slice parameter
  needs a source in env (can-gen?)."
  [p env f d]
  (let [env (dissoc env :tail)]
    (gen/fmap #(apply list (:name f) (rest %))
              (apply gen/tuple (gen/return nil)
                     (for [pt (:params f)] (if (= pt :bool) (gbool p env (dec d)) (gx p env pt (dec d) true)))))))

(defn gbool [p env d]
  (let [ints (fn [] (gen/let [t (gen/elements (:types p))
                               op (gen/elements ['< '<= '> '>= '= 'not=])
                               a (gx p env t (dec d) false) b (gx p env t (dec d) true)]
                      (list op a b)))]
    (if (<= d 0)
      (gen/one-of (cons (gen/elements [true false])
                        (for [[s ty] (:locals env) :when (= ty :bool)] (gen/return s))))
      (gen/frequency (cond-> [[1 (gen/elements [true false])]
                              [4 (ints)]
                              [(if (contains? (:on p) :match) 1 0)
                               (gen/let [op (gen/elements ['= 'not=]) a (gx p env :E (dec d) false) b (gx p env :E (dec d) true)] (list op a b))]
                              [1 (gen/let [op (gen/elements ['and 'or]) a (gbool p env (dec d)) b (gbool p env (dec d))] (list op a b))]
                              [1 (gen/fmap #(list 'not %) (gbool p env (dec d)))]]
                       (and (contains? (:on p) :set)
                            (some (fn [[s ty]] (and (= ty :bool) (contains? (:muts env) s))) (:locals env)))
                       (conj [2 (gen/let [s (gen/elements (for [[s ty] (:locals env) :when (and (= ty :bool) (contains? (:muts env) s))] s))
                                          v (gbool p env (dec d))]
                                  (list 'set! s v))])
                       (and (contains? (:on p) :set)
                            (some (fn [[s ty]] (and (= ty :S) (contains? (:muts env) s))) (:locals env)))
                       (conj [2 (gen/let [s (gen/elements (for [[s ty] (:locals env) :when (and (= ty :S) (contains? (:muts env) s))] s))
                                          v (gbool p env (dec d))]
                                  (list 'set! (list '. s :sf) v))]))))))

(defn gx
  "A form of type t at depth budget d."
  [p env t d known?]
  (if (= t :bool)
    (let [jumps (tail-jumps p env :bool)]
      (if (seq jumps) (gen/frequency [[3 (gbool p env d)] [1 (gen/one-of jumps)]]) (gbool p env d)))
    (let [jumps (tail-jumps p env t)
          ;; a slice or array is a leaf: a let around one could shadow its source
          cs (when (and (pos? d) (not (slice-t? t)) (not= t :A)) (compound p env t d known?))]
      (gen/frequency (cond-> [[2 (leaf p env t known?)]]
                       (seq cs) (conj [(* 2 (count cs)) (gen/frequency cs)])
                       (seq jumps) (conj [2 (gen/one-of jumps)]))))))

(def gen-policy
  (gen/let [on (gen/fmap set (gen/vector (gen/elements forms) 1 (count forms)))
            ;; Half the policies force a signed type and rem/quot in: mixed-sign
            ;; division is where truncating and flooring disagree (reach claim
            ;; :rem-mixed-signs), and uniform draws reached it too rarely.
            aim gen/boolean
            ;; half the policies force mutation, loops and arithmetic on
            ;; together: writes inside loops and in later operands (reach
            ;; :set-in-loop, :set-in-later-operand) need all three
            aim-mut gen/boolean
            ;; a third force casts with edge values from a signed type (reach
            ;; :cast-from-min), a third loops inside blocks (:break-out-of-loop),
            ;; a quarter a main that returns u64 (:beyond-i64): each was
            ;; under 2% of programs and missed in 12 trials about 1 run in 12 (T507)
            aim-cast (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])
            aim-break (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])
            aim-u64 (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
            ;; half force enums, optionals and slices (M3) on, with helper
            ;; functions, since only a helper takes an array parameter, and
            ;; casts, which they otherwise crowd out (a :cast trap fell from
            ;; 6% of programs to 2%)
            aim-m3 gen/boolean
            ;; a third declare a generic G with a buf, an ^:alloc helper, and
            ;; a main that calls G/f at an instance (reach :generic-call,
            ;; :buf-write, :alloc-nil-never, :free-empty)
            aim-gen (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])
            nvariants (gen/choose 1 4)
            arr-len (gen/elements [1 2 3 4])
            signed (gen/elements [:i8 :i16 :i32 :i64])
            types (gen/fmap #(vec (distinct %)) (gen/vector (gen/elements int-types) 1 4))
            arith (gen/fmap #(vec (distinct %)) (gen/vector (gen/elements arith-ops) 1 6))
            depth (gen/frequency [[2 (gen/choose 1 2)] [3 (gen/choose 3 4)] [1 (gen/return 6)]])
            weights (gen/fmap #(zipmap forms %) (gen/vector (gen/choose 1 6) (count forms)))
            nfns (gen/choose 0 3)
            bad (gen/frequency [[3 (gen/return 0)] [1 (gen/elements [5 30 150])]])
            ;; weight of boundary pairs in arithmetic leaves; 0 in some policies
            ;; so the plain menu keeps being explored too (about 1 in 12 once
            ;; aim and aim-cast raise it)
            edge (gen/elements [0 2 4 8])]
    (let [on (cond-> on aim (conj :arith) aim-mut (into [:let-mut :set :loop :arith])
               aim-cast (conj :cast) aim-break (into [:loop :block :escape]) aim-m3 (into [:match :opt :slice :call :cast]))
          types (cond-> types (or aim aim-cast) (conj signed) aim-u64 (conj :u64) true (-> distinct vec))
          elem (first types)
          payloads (cond-> (vec (take 2 types)) (on :match) (conj :E))
          ;; value types: what a let, a loop variable or a helper's result
          ;; may have; slices only where a source is in scope (:stypes)
          vtypes (cond-> types (on :match) (conj :E) (on :opt) (into (map #(vector :opt %) payloads)))
          stypes (if (on :slice) [[:slice elem]] [])]
      {:on on
       :weights (cond-> weights aim-mut (assoc :set 10 :let-mut 5) aim-cast (assoc :cast 6) aim-break (assoc :loop 5 :block 5 :escape 8)
                  aim-m3 (assoc :match 4 :opt 4 :slice 4 :call 4))
       :types types :vtypes vtypes :stypes stypes :payloads payloads
       :ptypes (cond-> (conj vtypes :bool) (on :slice) (into [:A :A [:slice elem]]))
       :enum (subvec variant-names 0 nvariants) :array {:len arr-len :elem elem}
       :arith (if aim (vec (distinct (into arith ["rem" "quot"]))) arith) :depth depth
       :nfns (if aim-m3 (max nfns 2) nfns) :bad bad
       :edge (cond aim-cast (max edge 4) aim (max edge 2) :else edge) :aim-u64 aim-u64 :aim-div aim :aim-m3 aim-m3 :aim-gen aim-gen :st (atom 0)})))

(defn gen-fn [p fns nm max-params ret & [first-param ptypes]]
  ;; distinct parameter names: a repeated one is E219, and drawn freely from
  ;; the pool it rejected 30% of the programs meant to be valid (T507); :bad
  ;; is where invalid programs come from
  (gen/let [ret ret
            params (gen/fmap #(vec (vals (into {} (map (fn [[s ty]] [s [s ty]]) %))))
                             (gen/fmap #(if first-param (cons first-param (remove (fn [[s]] (= s (first first-param))) %)) %)
                                       (gen/vector (gen/tuple (gen/elements pool) (gen/elements (or ptypes (:ptypes p)))) 0 max-params)))]
    (let [env (reduce (fn [e [s t]] (-> (bind-local e s t) (update :params (fnil conj #{}) s)))
                      {:fns fns :locals [] :params #{}} params)
          prev (peek fns)
          ;; with :aim-m3 each function first calls the one before it, so
          ;; every helper runs and a slice reaches a slice parameter
          chain? (and (:aim-m3 p) prev (every? #(can-gen? p env %) (:params prev)))]
      (gen/let [call (if chain? (gcall p env prev (:depth p)) (gen/return nil))
                body (gx p (cond-> env chain? (bind-local 'r (:ret prev))) ret (:depth p) true)]
        {:name nm :params (mapv second params) :ret ret
         :form (list 'defn (tagged nm ret) (mapv (fn [[s t]] (tagged s t)) params)
                     (if call (list 'let [(tagged 'r (:ret prev)) call] body) body))}))))

(defn helper
  "Helper fk. With :aim-m3 and slices on, it takes an array parameter and
  returns an integer three times in four, half of them the array's element
  type, which an aget of a slice of it gives: a slice is only taken of an array
  parameter, and code in a helper runs only when main can call it. The
  last helper takes no slice, since main has none to pass; the others
  often do (reach :slice-param)."
  [p fns k]
  (let [nm (symbol (str "f" k))]
    (if (and (:aim-m3 p) (contains? (:on p) :slice))
      (gen/bind (gen/elements pool)
                #(gen-fn p fns nm 2 (gen/frequency [[2 (gen/return (get-in p [:array :elem]))] [1 (gen/elements (:types p))] [1 (gen/elements (:vtypes p))]]) [% :A]
                          (if (= k (dec (:nfns p)))
                            (vec (remove slice-t? (:ptypes p)))
                            (into (:ptypes p) (repeat 3 [:slice (get-in p [:array :elem])])))))
      (gen-fn p fns nm 3 (gen/elements (:vtypes p))))))

(defn usize-lit [v] (suffixed v :usize))

(defn gen-generic
  "With :aim-gen, a (defgeneric G [T ^usize n ^K k]) whose struct holds a
  (buf T): make allocates n elements and writes its argument to each (an
  ^:alloc defn returning (? G)), at reads one, put writes one through a
  &mut G, score is a random K expression of the value parameters, the buf's
  length and its argument, and release frees the buf. The instance (G T nv
  kv) is drawn: T and K from the policy's types, nv from 0 to 4 (0 frees no
  elements, reach :free-empty) and kv from K's boundary menu (a type takes
  no negative literal). The :requires is drawn too, so an instance now and
  then breaks it (E231)."
  [p]
  (gen/let [t (gen/elements (:types p))
            k (gen/elements (:types p))
            nv (gen/frequency [[1 (gen/return 0)] [4 (gen/choose 1 3)] [1 (gen/return 4)]])
            kv (gen/elements (filter #(>= % 0) (menu k)))
            req (gen/elements [nil '(<= n 3) '(> n 0) (list 'not= 'k (suffixed 0 k))])
            score (gx p {:fns [] :locals [['n :usize] ['k k] ['m :usize] ['a k]]} k (min 3 (:depth p)) true)
            ;; half fold the buf's length into the result, so a wrong len shows
            with-m gen/boolean]
    {:t t :k k :n nv :kv kv
     :form (concat (list 'defgeneric 'G ['T (tagged 'n :usize) (tagged 'k k)])
                   (when req [{:requires [req]}])
                   [(list 'defstruct 'G [(with-meta 'items {:tag '(buf T)}) (with-meta 'seed {:tag 'T})])
                    (list 'defn (with-meta 'make {:alloc true :tag '(? G)}) [(with-meta 'x {:tag 'T})]
                          (list 'if-some ['b '(alloc T n)]
                                (list 'let-mut ['items 'b]
                                      (list 'loop [(tagged 'i :usize) 0] {:bound '(- n i)}
                                            '(if (< i n) (do (set! (aget items i) x) (recur (+ i 1))) true))
                                      '(some (G items x)))
                                (symbol "nil")))
                    (list 'defn (with-meta 'at {:tag 'T}) [(with-meta 'g {:tag 'G}) (tagged 'i :usize)] '(aget (. g :items) i))
                    (list 'defn (with-meta 'put {:tag 'void}) [(with-meta 'g {:tag '(&mut G)}) (tagged 'i :usize) (with-meta 'v {:tag 'T})]
                          '(set! (aget (. g :items) i) v))
                    (list 'defn (tagged 'score k) [(with-meta 'g {:tag 'G}) (tagged 'a k)]
                          (list 'let [(tagged 'm :usize) '(len (. g :items))]
                                (if with-m (list 'bit-xor (list 'trunc (tag k) 'm) score) score)))
                    (list 'defn (with-meta 'release {:alloc true :tag 'void}) [(with-meta 'g {:tag '(&mut G)})] '(free! (. g :items)))])}))

(defn gen-hbuf
  "An ^:alloc helper outside any generic, (hbuf m v) of type u: alloc m
  elements, write a random u expression of v and i to each, read one at a
  drawn index (0, m - 1, which overflows when m is 0, or m, past the end),
  free! the buf and return the element; v when alloc gives nil."
  [p]
  (gen/let [u (gen/elements (:types p))
            w (gx p {:fns [] :locals [['v u] ['i :usize]]} u (min 2 (:depth p)) true)
            j (gen/frequency [[3 (gen/return 0)] [3 (gen/return '(- m 1))] [1 (gen/return 'm)]])
            guard (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])]
    ;; j is 0 or m - 1 mostly; with m 0 (main draws it now and then) both
    ;; trap, as m always does, unless the read is guarded by (< j (len x)),
    ;; so the buf of no elements gets to free! (reach :free-empty)
    {:u u
     :form (list 'defn (with-meta 'hbuf {:alloc true :tag (tag u)}) [(tagged 'm :usize) (tagged 'v u)]
                 (list 'if-some ['b (list 'alloc (tag u) 'm)]
                       (list 'let-mut ['x 'b]
                             (list 'loop [(tagged 'i :usize) 0] {:bound '(- m i)}
                                   (list 'if '(< i m) (list 'do (list 'set! '(aget x i) w) '(recur (+ i 1))) true))
                             (list 'let [(tagged 'r u) (if guard (list 'if (list '< j '(len x)) (list 'aget 'x j) 'v) (list 'aget 'x j))]
                                   '(free! x) 'r))
                       'v))}))

(defn gen-alloc-main
  "main for an :aim-gen policy, ^:alloc: (G/make x) at an expected type that
  names the instance, then on a buf 0 to 2 puts and an at at indices around
  its length nv, a score, a call of hbuf, release at the end (or never, or
  before the reads: a read after free! is not compared), and a body of the
  policy's kind with r1, r2 and r3 in scope."
  [p fns g h]
  (let [{:keys [t k n kv]} g
        u (:u h)
        ;; mostly in range, so most runs get as far as release; now and
        ;; then n or n + 1, past the end
        idx (gen/fmap usize-lit (gen/frequency (cond-> [[1 (gen/elements [n (inc n)])]]
                                                 (pos? n) (conj [6 (gen/choose 0 (dec n))]))))
        env {:fns fns :locals []}]
    (gen/let [ret (if (:aim-u64 p) (gen/return :u64) (gen/elements (:types p)))
              x (leaf p env t false)
              ;; with n 0 every index is past the end: half have no put and
              ;; two in three read the seed, so release frees no elements
              puts (gen/frequency [[(if (zero? n) 3 0) (gen/return [])]
                                   [2 (gen/vector (gen/let [i idx v (leaf p env t false)] (list 'G/put 'g i v)) 0 2)]])
              i2 idx
              seed? (if (zero? n) (gen/frequency [[2 (gen/return true)] [1 (gen/return false)]]) (gen/return false))
              a (leaf p env k false)
              hm (gen/frequency [[1 (gen/return 0)] [1 (gen/elements [1 2 3 5])]])
              hv (leaf p env u false)
              free-at (gen/frequency [[6 (gen/return :end)] [2 (gen/return :never)] [1 (gen/return :early)]])
              body (gx p (-> env (bind-local 'r1 t) (bind-local 'r2 k) (bind-local 'r3 u)) ret (:depth p) true)
              fallback (gx p env ret 1 true)
              ;; half xor in r1, r2 and r3 where of main's type, so what G and
              ;; hbuf computed reaches the outcome
              mix gen/boolean]
      (let [rel (list 'G/release 'g)
            ;; hbuf first: its free! of no elements is not cut short by a trap in G
            inner (list 'let [(tagged 'r3 u) (list 'hbuf (usize-lit hm) hv)
                              (tagged 'r1 t) (if seed? '(. g :seed) (list 'G/at 'g i2)) (tagged 'r2 k) (list 'G/score 'g a)]
                        (let [rs (for [[r ty] [['r1 t] ['r2 k] ['r3 u]] :when (= ty ret)] r)
                              body (if (and mix (seq rs)) (reduce #(list 'bit-xor %1 %2) body rs) body)]
                          (if (= free-at :end) (list 'do rel body) body)))]
        {:name 'main :params [] :ret ret
         :form (list 'defn (with-meta 'main {:alloc true :tag (tag ret)}) []
                     (list 'let [(with-meta 'o {:tag (list '? (list 'G (tag t) n (symbol (str kv))))}) (list 'G/make x)]
                           (list 'if-some ['g0 'o]
                                 (concat (list 'let-mut ['g 'g0]) puts (when (= free-at :early) [rel]) [inner])
                                 fallback)))}))))

(defn flag-node
  "node n, which x/data->node made of d, with ^:alloc where d's metadata
  says so: a macro's data carries type tags only."
  [d n]
  (let [n (cond (or (seq? d) (vector? d)) (update n :items #(mapv flag-node d %))
                (map? d) (update n :items #(mapv flag-node (mapcat identity d) %))
                :else n)]
    (cond-> n (:alloc (meta d)) (assoc :flags ["alloc"]))))

(defn data->text [d] (r/print-node (flag-node d (x/data->node d nil nil))))

(defn programs
  "Malm source text of one program, ending in main; with alloc? false,
  never a generic or an alloc (malm verify encodes neither); with bad? false,
  forces :bad 0 so generated programs have no intentional type errors."
  ([alloc?] (programs alloc? true))
  ([alloc? bad?]
   (gen/bind gen-policy
             (fn [p]
               (gen/let [p (gen/return (cond-> p
                                         (not alloc?) (assoc :aim-gen false)
                                         (not bad?) (assoc :bad 0)))
                         gh (if (:aim-gen p) (gen/tuple (gen-generic p) (gen-hbuf p)) (gen/return nil))
                         fns (reduce (fn [g k] (gen/bind g (fn [fns] (gen/fmap #(conj fns %) (helper p fns k)))))
                                     (gen/return []) (range (:nfns p)))
                         ;; with :aim-m3, main returns what the last helper does
                         ;; (when an integer), so a call to it can stand anywhere
                         main (if gh
                                (gen-alloc-main p fns (first gh) (second gh))
                                (gen-fn p fns 'main 0 (cond (:aim-u64 p) (gen/return :u64)
                                                            (and (:aim-m3 p) (int-t? (:ret (peek fns)))) (gen/return (:ret (peek fns)))
                                                            :else (gen/elements (:types p)))))]
                 (str/join "\n" (map data->text (concat [(list 'defenum 'E (:enum p))
                                                         (list 'defarray 'A (get-in p [:array :len]) (tag (get-in p [:array :elem])))
                                                         (list 'defstruct 'S [(tagged 'sx :i32) (tagged 'sf :bool)])]
                                                        (map :form gh)
                                                        (map :form (conj fns main))))))))))

(def gen-program (programs true true))

(def gen-encodable-program
  "A program of forms malm verify encodes for Z3: no generic, buf or alloc."
  (programs false true))

(def gen-clean-encodable-program
  "A clean (well-typed, :bad 0) program of forms malm verify encodes for Z3."
  (programs false false))
