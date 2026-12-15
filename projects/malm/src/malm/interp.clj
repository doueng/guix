;; The reference interpreter: what a checked Malm program means, written
;; from the language rules and not from the Zig it lowers to. The
;; differential test holds every compiled program to it.
;; Values are exact integers and booleans. A trap is
;; {:trap :overflow|:div-zero|:cast}; a value is {:value v}.
(ns malm.interp
  (:require [malm.check :as c]))

(defn trap [kind] (throw (ex-info "trap" {::trap kind})))

(defn in-range [t v] (if (c/fits? t v) v (trap :overflow)))

(defn modulus [t] (reduce *' 1 (repeat (c/int-bits t) 2)))

(defn wrap
  "v reduced to type t's range, two's complement."
  [t v]
  (let [m (modulus t)
        u (mod v m)]
    (if (and (c/signed? t) (> u (second (c/int-range t)))) (-' u m) u)))

(def two-32 4294967296)

(defn mul-wrap
  "a*b reduced to t. snabb's BigInt stops at 128 bits, and a u64 product
  can need 128 unsigned, so b is split in 32-bit halves."
  [t a b]
  (if (= t :u64)
    (let [lo (mod b two-32) hi (quot b two-32)]
      (wrap t (+' (*' a lo) (*' (wrap t (*' a hi)) two-32))))
    (wrap t (*' a b))))

(defn mul-checked [t a b]
  (if (= t :u64)
    (if (or (zero? a) (<= b (quot (second (c/int-range t)) a))) (*' a b) (trap :overflow))
    (in-range t (*' a b))))

(defn arith [f t a b]
  (case f
    "+" (in-range t (+' a b))
    "-" (in-range t (-' a b))
    "*" (mul-checked t a b)
    "+%" (wrap t (+' a b))
    "-%" (wrap t (-' a b))
    "*%" (mul-wrap t a b)
    "quot" (if (zero? b) (trap :div-zero) (in-range t (quot a b)))
    ;; exact, so (rem MIN -1) is 0 and fits; emit's mrem keeps Zig to that (T500)
    "rem" (if (zero? b) (trap :div-zero) (rem a b))
    ;; bitwise on the two's complement pattern, read back in t
    "bit-and" (wrap t (bit-and (mod a (modulus t)) (mod b (modulus t))))
    "bit-or" (wrap t (bit-or (mod a (modulus t)) (mod b (modulus t))))
    "bit-xor" (wrap t (bit-xor (mod a (modulus t)) (mod b (modulus t))))))

(declare ev)

(def ^:dynamic *observe*
  "nil, or a function the tests give to see each arithmetic step, (f op type
  a b), and each cast, (f \"as\"|\"trunc\" to-type value from-type)."
  nil)

(defn recur-signal? [x] (and (map? x) (contains? x ::recur)))

(defn ev
  "e's value in env (zig name -> value). A tail recur returns a signal map."
  [fns env e]
  (case (:op e)
    :lit (:v e)
    :local (let [v (get env (:z e) ::none)] (assert (not= v ::none) (:z e)) v)
    :let (ev fns (reduce (fn [env [z _ init]] (assoc env z (ev fns env init))) env (:binds e)) (:body e))
    :if (if (ev fns env (:c e)) (ev fns env (:a e)) (ev fns env (:b e)))
    :do (do (doseq [s (:stmts e)] (ev fns env s)) (ev fns env (:ret e)))
    :loop (loop [env (reduce (fn [env [z _ init]] (assoc env z (ev fns env init))) env (:binds e))]
            (let [r (ev fns env (:body e))]
              (if (and (recur-signal? r) (= (:id e) (::recur r)))
                (recur (into env (map (fn [[z] v] [z v]) (:binds e) (::args r))))
                r)))
    :recur {::recur (:id e) ::args (mapv #(ev fns env %) (:args e))}
    :block (try (ev fns env (:body e))
                (catch clojure.lang.ExceptionInfo x
                  (if (= (:label e) (::break (ex-data x))) (::v (ex-data x)) (throw x))))
    :break (throw (ex-info "break" {::break (:label e) ::v (ev fns env (:v e))}))
    :as (let [v (ev fns env (:e e))]
          (when *observe* (*observe* "as" (:ty e) v (:ty (:e e))))
          (if (c/fits? (:ty e) v) v (trap :cast)))
    :trunc (let [v (ev fns env (:e e))]
             (when *observe* (*observe* "trunc" (:ty e) v (:ty (:e e))))
             (wrap (:ty e) v))
    :call (let [f (fns (:fn e))
                args (mapv #(ev fns env %) (:args e))]
            (ev fns (zipmap (map first (:params f)) args) (:body f)))
    :prim (let [f (:f e)]
            (case f
              "and" (and (ev fns env (first (:args e))) (ev fns env (second (:args e))))
              "or" (or (ev fns env (first (:args e))) (ev fns env (second (:args e))))
              "not" (not (ev fns env (first (:args e))))
              (let [[a b] (mapv #(ev fns env %) (:args e))]
                (case f
                  "<" (< a b) "<=" (<= a b) ">" (> a b) ">=" (>= a b)
                  "=" (= a b) "not=" (not= a b)
                  (do (when *observe* (*observe* f (:ty e) a b))
                      (arith f (:ty e) a b))))))))

(defn run
  "{:value v} or {:trap kind} for the checked program's main."
  [{:keys [fns]}]
  (let [by-z (into {} (map (juxt :z identity) fns))
        main (first (filter #(= "main" (:name %)) fns))]
    (try {:value (ev by-z {} (:body main))}
         (catch clojure.lang.ExceptionInfo x
           (if-let [k (::trap (ex-data x))] {:trap k} (throw x))))))
