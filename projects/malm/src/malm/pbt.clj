;; Hybrid PBT engine: auto-derives boundary-weighted generators directly from
;; Malm's type definitions (primitives, defstruct, defarray), tests contracts
;; (:requires / :ensures / :invariant / trap-freedom), and invokes malm.smt
;; (Z3) to solve any :reach predicate that random trials miss.
(ns malm.pbt
  (:require [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.check :as c]
            [malm.interp :as interp]
            [malm.smt :as smt]))

(def ^:dynamic *slice-max*
  "Maximum length of generated slice inputs (matches malm.smt :slice-max)."
  8)

(defn int-menu [t]
  (let [[lo hi] (c/int-range t)]
    (vec (distinct (filter #(c/fits? t %)
                           [0 1 2 -1 -2 3 -7 7 10 -100
                            lo (inc' lo) hi (dec' hi)
                            (quot hi 2) (inc' (quot hi 2))
                            255 256 65535 65536 2147483647 2147483648])))))

(defn extract-field-bounds
  "Extracts per-field [lo hi] integer bounds from a struct's :invariant AST so
  auto-derived generators sample inside valid ranges instead of failing such-that."
  [sd]
  (let [base (into {} (for [[_ fz fty] (:fields sd) :when (c/int-type? fty)]
                        [fz (c/int-range fty)]))]
    (reduce
     (fn [bnds inv]
       (if (and (= :prim (:op inv)) (#{"<" "<=" ">" ">="} (:f inv)))
         (let [[a b] (:args inv)
               op (:f inv)]
           (cond
             (and (= :local (:op a)) (= :lit (:op b)) (contains? bnds (:z a)))
             (let [[lo hi] (bnds (:z a)) v (:v b)]
               (case op
                 ">=" (assoc bnds (:z a) [(max lo v) hi])
                 ">"  (assoc bnds (:z a) [(max lo (inc' v)) hi])
                 "<=" (assoc bnds (:z a) [lo (min hi v)])
                 "<"  (assoc bnds (:z a) [lo (min hi (dec' v))])))
             (and (= :lit (:op a)) (= :local (:op b)) (contains? bnds (:z b)))
             (let [[lo hi] (bnds (:z b)) v (:v a)]
               (case op
                 "<=" (assoc bnds (:z b) [(max lo v) hi])
                 "<"  (assoc bnds (:z b) [(max lo (inc' v)) hi])
                 ">=" (assoc bnds (:z b) [lo (min hi v)])
                 ">"  (assoc bnds (:z b) [lo (min hi (dec' v))])))
             :else bnds))
         bnds))
     base (:invariant sd))))

(def float-menu-32
  [0.0 -0.0 1.0 -1.0 0.5 -0.5 2.0 -2.0 100.5 -100.5 16777216.0 -16777216.0
   3.4028234663852886E38 -3.4028234663852886E38 1.1754943508222875E-38 1.401298464324817E-45
   Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY Double/NaN])

(def float-menu-64
  (into float-menu-32 [0.1 -0.1 1.7976931348623157E308 -1.7976931348623157E308 4.9E-324]))

(defn gen-int-range [t lo hi]
  (let [[lo hi] (if (> lo hi) (c/int-range t) [lo hi])
        menu (vec (distinct (filter #(and (<= lo %) (<= % hi))
                                    [lo (inc' lo) hi (dec' hi) 0 1 -1 2 -2
                                     (quot (+' lo hi) 2) 10 100 255 256])))]
    (cond (= lo hi) (gen/return lo)
          (and (>= lo Long/MIN_VALUE) (<= hi Long/MAX_VALUE))
          (gen/frequency [[3 (gen/elements menu)]
                          [2 (gen/choose (long lo) (long hi))]])
          :else
          (let [span (inc' (-' hi lo))]
            (gen/frequency [[3 (gen/elements menu)]
                            [2 (gen/fmap #(let [v (+' lo (mod % span))]
                                            (if (c/fits? :i64 v) (long v) v))
                                         gen/large-integer)]])))))

(defn gen-for-type
  "Automatically derives a boundary-aware shrinking generator for any Malm type."
  [checked t]
  (cond
    (= t :bool) gen/boolean
    (c/float-type? t)
    (let [round (if (= t :f32) c/f32-round double)]
      (gen/frequency [[3 (gen/elements (mapv round [0.0 -0.0 0.25 0.5 0.75 1.0 -1.0 2.0 -2.0 10.0 -10.0 100.0]))]
                      [2 (gen/fmap #(round (/ (double %) 100.0)) (gen/choose -10000 10000))]]))
    (c/int-type? t)
    (gen/frequency [[4 (gen/elements (int-menu t))]
                    [1 (gen/fmap #(interp/wrap t %) gen/large-integer)]])
    (c/float-type? t)
    (let [menu (if (= t :f32) float-menu-32 float-menu-64)
          rnd (gen/fmap #(if (= t :f32) (c/f32-round %) (double %))
                        (gen/double* {:infinite? true :NaN? true}))]
      (gen/frequency [[3 (gen/elements menu)] [2 rnd]]))
    (contains? (:struct-map checked) t)
    (let [sd (get (:struct-map checked) t)
          prog (interp/prepare checked)
          bnds (extract-field-bounds sd)
          fzs (mapv second (:fields sd))
          fgens (mapv (fn [[_ fz fty]]
                        (if-let [[lo hi] (get bnds fz)]
                          (gen-int-range fty lo hi)
                          (gen-for-type checked fty)))
                      (:fields sd))
          base (if (empty? fgens)
                 (gen/return {})
                 (gen/fmap #(zipmap fzs %) (apply gen/tuple fgens)))]
      (if (seq (:invariant sd))
        (gen/such-that (fn [s]
                         (try (interp/check-struct-inv prog {} t s) true
                              (catch clojure.lang.ExceptionInfo _ false)))
                       base 200)
        base))
    (contains? (:array-map checked) t)
    (let [ai (get (:array-map checked) t)]
      (gen/vector (gen-for-type checked (:elem ai)) (:len ai)))
    (contains? (:enum-map checked) t) (gen/elements (:variants (get (:enum-map checked) t)))
    ;; nil a quarter of the time
    (c/opt? t) (gen/frequency [[1 (gen/return nil)] [3 (gen-for-type checked (second t))]])
    (c/slice? t) (gen/vector (gen-for-type checked (second t)) 0 *slice-max*)
    ;; as malm.interp has them: [variant payload], {::ok v} or {::err e}
    (contains? (:union-map checked) t)
    (let [un (get (:union-map checked) t)]
      (gen/one-of (mapv (fn [v] (if-let [pt (get (:payload un) v)]
                                  (gen/fmap #(vector v %) (gen-for-type checked pt))
                                  (gen/return [v nil])))
                        (:variants un))))
    (c/err-union? t)
    (gen/one-of [(if (= :void (second t))
                   (gen/return {:malm.interp/ok nil})
                   (gen/fmap #(hash-map :malm.interp/ok %) (gen-for-type checked (second t))))
                 (gen/fmap #(hash-map :malm.interp/err %) (gen-for-type checked (nth t 2)))])
    :else (throw (ex-info (str "cannot derive generator for " t) {:type t}))))

(defn test-fn
  "Auto-derived PBT for one Malm function, with optional Z3 reach solving."
  ([checked fn-name] (test-fn checked fn-name {}))
  ([checked fn-name {:keys [trials solve-reach? seed slice-max] :or {trials 100 solve-reach? true slice-max 8}}]
   (binding [*slice-max* slice-max]
     (let [f (first (filter #(= fn-name (:name %)) (:fns checked)))
           _ (assert f (str "unknown function " fn-name))
           n-reach (count (:reach f))
           hits (atom #{})
           tested (atom 0)
           pgen (if (seq (:params f))
                  (apply gen/tuple (map #(gen-for-type checked (second %)) (:params f)))
                  (gen/return []))
           p (prop/for-all [args pgen]
               (binding [interp/*observe-reach*
                         (fn [nm idx hit?]
                           (when (and (= nm fn-name) hit?) (swap! hits conj idx)))]
                 (let [r (interp/call-fn checked fn-name args)]
                   (if (= :precondition (:trap r))
                     true
                     (do (swap! tested inc)
                         (contains? r :value))))))
           res (apply tc/quick-check trials p (when seed [:seed seed]))
           smt-witnesses (atom {})
           unreachable (atom [])
           smt-fail (atom nil)]
      (when (and (:pass? res) solve-reach? (pos? n-reach))
        (doseq [idx (range n-reach) :when (not (contains? @hits idx))]
          (let [w (smt/solve-reach checked fn-name idx)]
            (case (:status w)
              :sat (let [r (interp/call-fn checked fn-name (:args w))]
                     (swap! smt-witnesses assoc idx (:arg-map w))
                     (swap! hits conj idx)
                     (when-not (contains? r :value)
                       (reset! smt-fail {:reach-idx idx :args (:arg-map w) :result r})))
              :unsat (swap! unreachable conj idx)
              nil))))
      (let [vacuous? (and (:pass? res) (pos? trials) (zero? @tested))]
        {:fn fn-name
         :pass? (and (:pass? res) (not vacuous?) (nil? @smt-fail))
         :seed (:seed res)
         :trials (:num-tests res)
         :tested @tested
         :reached (count @hits)
         :total-reach n-reach
         :smt-witnesses @smt-witnesses
         :unreachable @unreachable
         :fail (or @smt-fail
                   (when vacuous? {:vacuous "all trials failed :requires precondition"})
                   (when-not (:pass? res) (get-in res [:shrunk :smallest] (:fail res))))})))))
