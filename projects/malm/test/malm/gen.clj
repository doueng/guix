;; Random Malm programs for the differential test. Each case first draws a
;; policy (swarm testing): which forms are on, which integer types appear,
;; how deep expressions go, how many helper functions there are, and how
;; often a literal is made ill-typed on purpose. Literals come from a
;; boundary menu of each type (0, 1, -1, min, max and their neighbours).
;; Loops are always bounded: the counter is unique, every recur adds 1 to it,
;; and the exit branch cannot recur, so every generated program terminates.
(ns malm.gen
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [malm.check :as c]
            [malm.expand :as x]
            [malm.interp :as i]
            [malm.read :as r]))

(def int-types [:i8 :i16 :i32 :i64 :u8 :u16 :u32 :u64])
(def forms [:lit :local :cast :arith :if :let :loop :block :call :do :let-mut :set])
(def arith-ops ["+" "-" "*" "+%" "-%" "*%" "quot" "rem" "bit-and" "bit-or" "bit-xor"])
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
      (list 'let [(with-meta s {:tag (symbol (name t))}) (suffixed a t)] (list (symbol op) s (suffixed b t)))
      (list (symbol op) (suffixed a t) (suffixed b t)))))


(defn gen-lit
  "A literal of type t; unsuffixed only where the checker knows the type.
  With the policy's :bad rate it is a literal of another type instead."
  [p t known?]
  (gen/let [bad (gen/frequency [[(- 1000 (:bad p)) (gen/return false)] [(max 1 (:bad p)) (gen/return true)]])
            other (gen/elements (remove #{t} int-types))
            v (lit-value t)
            v2 (lit-value other)
            plain gen/boolean]
    (cond bad (suffixed v2 other)
          (and known? plain) v
          :else (suffixed v t))))

(defn fresh [st prefix] (symbol (str prefix (swap! st inc))))

(declare gx gbool)

(defn plain-leaf [p env t known?]
  (let [locals (for [[s ty] (:locals env) :when (= ty t)] s)]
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

(defn leaf
  "A literal or local, or with the policy's arith weight an operation on two,
  so arithmetic is dense even where the depth budget has run out."
  [p env t known?]
  (if (and (contains? (:on p) :arith) (not= t :bool))
    (gen/frequency
     (cond-> [[3 (plain-leaf p env t known?)]
              [(get (:weights p) :arith 1)
               (gen/let [op (gen/elements (:arith p)) a (plain-leaf p env t known?) b (later-operand p env t)]
                 (list (symbol op) a b))]]
             (pos? (:edge p)) (conj [(:edge p) (edge-arith p t)])))
    (plain-leaf p env t known?)))

(defn tail-jumps
  "recur and break forms allowed at this tail position for type t."
  [p env t]
  (let [lp (get-in env [:tail :loop])
        blocks (get-in env [:tail :blocks])]
    (concat
     (when lp
       [(gen/let [vs (apply gen/tuple (gen/return 0) (for [[_ ty] (:vars lp)] (gx p (dissoc env :tail) ty 1 true)))]
          (apply list 'recur (list '+ (:counter lp) 1) (rest vs)))])
     (for [[lbl bt] blocks]
       (gen/fmap #(list 'break lbl %) (gx p (dissoc env :tail) bt 1 true))))))

(defn bind-local
  "env with s bound to type t. A let or loop binding shadows a let-mut one of
  that name, so s is no longer a place set! may write."
  [env s t]
  (-> env
      (update :locals #(conj (vec (remove (fn [[s2]] (= s2 s)) %)) [s t]))
      (update :muts disj s)))

(defn bind-mut [env s t] (-> (bind-local env s t) (update :muts (fnil conj #{}) s)))

(defn compound
  "[weight generator] pairs of the compound forms of type t that the policy
  has on, weighted by the policy."
  [p env t d known?]
  (let [on (:on p)
        sub (fn [ty k?] (gx p (dissoc env :tail) ty (dec d) k?))
        same (fn [env2] (gx p env2 t (dec d) known?))
        w (fn [form g] [(get (:weights p) form 1) g])]
    (cond-> []
      (and (on :arith) (not= t :bool))
      (conj (w :arith (gen/let [op (gen/elements (:arith p)) a (sub t known?) b (sub t known?)] (list (symbol op) a b))))
      (on :if)
      (conj (w :if (gen/let [cnd (gbool p (dissoc env :tail) (dec d)) a (same env) b (same env)] (list 'if cnd a b))))
      (and (on :cast) (not= t :bool))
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
      (conj (w :let (gen/let [s (gen/elements pool) ty (gen/elements (conj (:types p) :bool)) tag? gen/boolean
                              init (if (= ty :bool) (gbool p (dissoc env :tail) (dec d)) (sub ty tag?))
                              body (same (bind-local env s ty))]
                     (list 'let [(if tag? (with-meta s {:tag (symbol (name ty))}) s) init] body))))
      (on :let-mut)
      (conj (w :let-mut (gen/let [s (gen/elements pool) ty (gen/elements (:types p)) tag? gen/boolean
                                  init (sub ty tag?)
                                  body (same (bind-mut env s ty))]
                          (list 'let-mut [(if tag? (with-meta s {:tag (symbol (name ty))}) s) init] body))))
      ;; (set! s e) is an expression: its value is e's. It lands anywhere an
      ;; operand can, so a write often happens between reads of s
      (and (on :set) (not= t :bool))
      (into (for [[s ty] (:locals env) :when (and (= ty t) (contains? (:muts env) s))]
              (w :set (gen/fmap #(list 'set! s %) (sub t true)))))
      (on :do)
      (conj (w :do (gen/let [ty (gen/elements (:types p)) s (sub ty false) e (same env)] (list 'do s e))))
      (on :block)
      (conj (w :block (gen/let [lbl (gen/fmap (fn [_] (keyword (str "b" (swap! (:st p) inc)))) (gen/return 0))
                                body (gx p (update-in env [:tail :blocks] (fnil conj []) [lbl t]) t (dec d) known?)]
                       (list 'block lbl body))))
      (on :call)
      (into (for [f (:fns env) :when (= t (:ret f))]
              (w :call (gen/fmap #(apply list (:name f) (rest %)) (apply gen/tuple (gen/return nil) (for [pt (:params f)] (if (= pt :bool) (gbool p (dissoc env :tail) (dec d)) (sub pt true))))))))
      (on :loop)
      (conj (w :loop (gen/let [ctype (gen/elements [:i32 :u8 :i64 :u16])
                               n (gen/elements [0 1 2 5 17])
                      ;; distinct loop names: a repeated name would be one variable
                               vars (gen/fmap #(vec (vals (into {} (map (fn [[s ty]] [s [s ty]]) %))))
                                              (gen/vector (gen/tuple (gen/elements pool) (gen/elements (:types p))) 0 2))]
                      (let [i (symbol (str "i" (swap! (:st p) inc)))
                            env2 (reduce (fn [e [s ty]] (bind-local e s ty)) (bind-local env i ctype) vars)]
                        (gen/let [inits (apply gen/tuple (gen/return nil) (for [[_ ty] vars] (sub ty true)))
                                  body (gx p (assoc-in env2 [:tail :loop] {:counter i :vars vars}) t (dec d) known?)
                                  exit (gx p (update env2 :tail dissoc :loop) t (dec d) known?)]
                          (list 'loop (into [i (suffixed 0 ctype)] (mapcat (fn [[s ty] init] [(with-meta s {:tag (symbol (name ty))}) init]) vars (rest inits)))
                                (list 'if (list '< i (suffixed n ctype)) body exit))))))))))

(defn gbool [p env d]
  (let [ints (fn [] (gen/let [t (gen/elements (:types p))
                               op (gen/elements ['< '<= '> '>= '= 'not=])
                               a (gx p env t (dec d) false) b (gx p env t (dec d) true)]
                      (list op a b)))]
    (if (<= d 0)
      (gen/one-of (cons (gen/elements [true false])
                        (for [[s ty] (:locals env) :when (= ty :bool)] (gen/return s))))
      (gen/frequency [[1 (gen/elements [true false])]
                      [4 (ints)]
                      [1 (gen/let [op (gen/elements ['and 'or]) a (gbool p env (dec d)) b (gbool p env (dec d))] (list op a b))]
                      [1 (gen/fmap #(list 'not %) (gbool p env (dec d)))]]))))

(defn gx
  "A form of type t at depth budget d."
  [p env t d known?]
  (if (= t :bool)
    (let [jumps (tail-jumps p env :bool)]
      (if (seq jumps) (gen/frequency [[3 (gbool p env d)] [1 (gen/one-of jumps)]]) (gbool p env d)))
    (let [jumps (tail-jumps p env t)
          cs (when (pos? d) (compound p env t d known?))]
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
    {:on (cond-> on aim (conj :arith) aim-mut (into [:let-mut :set :loop :arith])
           aim-cast (conj :cast) aim-break (into [:loop :block]))
     :weights (cond-> weights aim-mut (assoc :set 10 :let-mut 5) aim-cast (assoc :cast 6) aim-break (assoc :loop 5 :block 5))
     :types (cond-> types (or aim aim-cast) (conj signed) aim-u64 (conj :u64) true (-> distinct vec))
     :arith (if aim (vec (distinct (into arith ["rem" "quot"]))) arith) :depth depth :nfns nfns :bad bad
     :edge (cond aim-cast (max edge 4) aim (max edge 2) :else edge) :aim-u64 aim-u64 :aim-div aim :st (atom 0)}))

(defn gen-fn [p fns nm max-params ret]
  ;; distinct parameter names: a repeated one is E219, and drawn freely from
  ;; the pool it rejected 30% of the programs meant to be valid (T507); :bad
  ;; is where invalid programs come from
  (gen/let [ret ret
            params (gen/fmap #(vec (vals (into {} (map (fn [[s ty]] [s [s ty]]) %))))
                             (gen/vector (gen/tuple (gen/elements pool) (gen/elements (conj (:types p) :bool))) 0 max-params))
            body (gx p (reduce (fn [e [s t]] (bind-local e s t)) {:fns fns :locals []} params) ret (:depth p) true)]
    {:name nm :params (mapv second params) :ret ret
     :form (list 'defn (with-meta nm {:tag (symbol (name ret))})
                 (mapv (fn [[s t]] (with-meta s {:tag (symbol (name t))})) params) body)}))

(defn data->text [d] (r/print-node (x/data->node d nil nil)))

(def gen-program
  "Malm source text of one program, ending in main."
  (gen/bind gen-policy
            (fn [p]
              (gen/let [fns (reduce (fn [g k] (gen/bind g (fn [fns] (gen/fmap #(conj fns %) (gen-fn p fns (symbol (str "f" k)) 3 (gen/elements (:types p)))))))
                                    (gen/return []) (range (:nfns p)))
                        main (gen-fn p fns 'main 0 (if (:aim-u64 p) (gen/return :u64) (gen/elements (:types p))))]
                (str/join "\n" (map (comp data->text :form) (conj fns main)))))))
