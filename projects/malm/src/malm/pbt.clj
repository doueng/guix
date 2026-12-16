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

(defn int-menu [t]
  (let [[lo hi] (c/int-range t)]
    (vec (distinct (filter #(c/fits? t %)
                           [0 1 2 -1 -2 3 -7 7 10 -100
                            lo (inc' lo) hi (dec' hi)
                            (quot hi 2) (inc' (quot hi 2))
                            255 256 65535 65536 2147483647 2147483648])))))

(defn gen-for-type
  "Automatically derives a boundary-aware shrinking generator for any Malm type."
  [checked t]
  (cond
    (= t :bool) gen/boolean
    (c/int-type? t)
    (gen/frequency [[4 (gen/elements (int-menu t))]
                    [1 (gen/fmap #(interp/wrap t %) gen/large-integer)]])
    (contains? (:struct-map checked) t)
    (let [sd (get (:struct-map checked) t)
          prog (interp/prepare checked)
          fzs (mapv second (:fields sd))
          base (gen/fmap #(zipmap fzs %)
                         (apply gen/tuple (map #(gen-for-type checked (nth % 2)) (:fields sd))))]
      (if (seq (:invariant sd))
        (gen/such-that (fn [s]
                         (try (interp/check-struct-inv prog t s) true
                              (catch clojure.lang.ExceptionInfo _ false)))
                       base 200)
        base))
    (contains? (:array-map checked) t)
    (let [ai (get (:array-map checked) t)]
      (gen/vector (gen-for-type checked (:elem ai)) (:len ai)))
    :else (throw (ex-info (str "cannot derive generator for " t) {:type t}))))

(defn test-fn
  "Auto-derived PBT for one Malm function, with optional Z3 reach solving."
  ([checked fn-name] (test-fn checked fn-name {}))
  ([checked fn-name {:keys [trials solve-reach? seed] :or {trials 100 solve-reach? true}}]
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
     {:fn fn-name
      :pass? (and (:pass? res) (nil? @smt-fail))
      :trials (:num-tests res)
      :tested @tested
      :reached (count @hits)
      :total-reach n-reach
      :smt-witnesses @smt-witnesses
      :unreachable @unreachable
      :fail (or @smt-fail (when-not (:pass? res) (get-in res [:shrunk :smallest] (:fail res))))})))
