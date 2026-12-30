(ns malm.equiv
  "Z3 SMT-LIB2 translation validation & Alive2 refinement prover for Malm functions.

   Encodes two Malm functions (old-fn, new-fn) into a single QF_BV / QF_FPBV
   query sharing universal symbolic inputs and asks Z3 whether any input can:
     (a) violate new-fn's :requires where old-fn's :requires hold,
     (b) cause new-fn to trap where old-fn does not (or either to trap in :strict), or
     (c) produce a different return value or &mut post-state."
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.set :as set]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.core :as m]
            [malm.interp :as interp]
            [malm.smt :as smt]))

(defn parse-z3-stats
  "Extract Z3 -st statistics (:rlimit-count, :z3-mem-mb, :z3-total-s, SAT counters)."
  [text]
  (let [rlimit (some-> (re-find #":rlimit-count\s+(\d+)" text) second parse-long)
        mem    (some-> (re-find #":max-memory\s+([0-9.]+)" text) second parse-double)
        ttime  (some-> (re-find #":total-time\s+([0-9.]+)" text) second parse-double)
        confs  (some-> (re-find #":sat-conflicts\s+(\d+)" text) second parse-long)
        decs   (some-> (re-find #":sat-decisions\s+(\d+)" text) second parse-long)
        vars   (some-> (re-find #":sat-mk-var\s+(\d+)" text) second parse-long)]
    (cond-> {}
      rlimit (assoc :rlimit-count rlimit)
      mem    (assoc :z3-mem-mb mem)
      ttime  (assoc :z3-total-s ttime)
      confs  (assoc :sat-conflicts confs)
      decs   (assoc :sat-decisions decs)
      vars   (assoc :sat-vars vars))))

(defn run-z3-with-stats
  "Run Z3 on SMT-LIB2 script with -st statistics under deterministic rlimit."
  [script opts]
  (let [{:keys [rlimit timeout-ms]} (smt/z3-budget opts)
        t0 (System/nanoTime)
        {:keys [exit out err]} (sh/sh (smt/z3-bin)
                                      "-st"
                                      (str "rlimit=" rlimit)
                                      (str "-T:" (max 1 (quot timeout-ms 1000)))
                                      "-in"
                                      :in script)
        wall-ms (/ (- (System/nanoTime) t0) 1e6)
        combined (str out "\n" err)
        verdict (some-> (first (str/split-lines (or out ""))) str/trim)]
    ;; get-value after unknown/timeout exits non-zero even though line 1 holds the verdict
    (when (and (not= exit 0) (not (#{"sat" "unsat" "unknown" "timeout"} verdict)))
      (throw (ex-info (str "z3 error: " err " / " out) {:exit exit :err err :out out})))
    (merge {:verdict verdict
            :out out
            :err err
            :wall-ms wall-ms
            :rlimit-budget rlimit}
           (parse-z3-stats combined))))

(defn- types-compatible? [prog1 t1 prog2 t2]
  (cond
    (= t1 t2)
    (cond
      (contains? (:struct-map prog1) t1)
      (let [s1 (get (:struct-map prog1) t1)
            s2 (get (:struct-map prog2) t2)]
        (and s2
             (= (count (:fields s1)) (count (:fields s2)))
             (every? (fn [[[n1 _ ft1] [n2 _ ft2]]]
                       (and (= n1 n2) (types-compatible? prog1 ft1 prog2 ft2)))
                     (map vector (:fields s1) (:fields s2)))))

      (contains? (:array-map prog1) t1)
      (let [a1 (get (:array-map prog1) t1)
            a2 (get (:array-map prog2) t2)]
        (and a2
             (= (:len a1) (:len a2))
             (types-compatible? prog1 (:elem a1) prog2 (:elem a2))))

      (contains? (:enum-map prog1) t1)
      (= (:variants (get (:enum-map prog1) t1))
         (:variants (get (:enum-map prog2) t2)))

      (contains? (:union-map prog1) t1)
      (let [u1 (get (:union-map prog1) t1)
            u2 (get (:union-map prog2) t2)]
        (and u2
             (= (:variants u1) (:variants u2))
             (= (set (keys (:payload u1))) (set (keys (:payload u2))))
             (every? (fn [[v pt1]]
                       (types-compatible? prog1 pt1 prog2 (get (:payload u2) v)))
                     (:payload u1))))

      :else true)

    (and (c/slice? t1) (c/slice? t2))
    (types-compatible? prog1 (second t1) prog2 (second t2))

    (and (c/opt? t1) (c/opt? t2))
    (types-compatible? prog1 (second t1) prog2 (second t2))

    (and (c/err-union? t1) (c/err-union? t2))
    (and (types-compatible? prog1 (second t1) prog2 (second t2))
         (types-compatible? prog1 (nth t1 2) prog2 (nth t2 2)))

    (and (c/vec? t1) (c/vec? t2))
    (and (= (second t1) (second t2))
         (types-compatible? prog1 (nth t1 2) prog2 (nth t2 2)))

    :else false))

(defn- remap-sym-val
  "Remap symbolic struct field keys from prog1's fz to prog2's fz by field name."
  [prog1 prog2 t sym-val]
  (cond
    (contains? (:struct-map prog1) t)
    (let [s1 (get (:struct-map prog1) t)
          s2 (get (:struct-map prog2) t)
          by-name (into {} (for [[fnm fz _] (:fields s1)] [fnm (get sym-val fz)]))]
      (into {} (for [[fnm fz fty] (:fields s2)]
                 [fz (remap-sym-val prog1 prog2 fty (get by-name fnm))])))

    (c/opt? t)
    (update sym-val ::smt/v #(remap-sym-val prog1 prog2 (second t) %))

    (c/err-union? t)
    (cond-> sym-val
      (not= :void (second t))
      (update ::smt/v #(remap-sym-val prog1 prog2 (second t) %)))

    (contains? (:union-map prog1) t)
    (let [un (get (:union-map prog1) t)]
      (update sym-val ::smt/p
              (fn [pm]
                (into {} (for [[v pt] (:payload un)]
                           [v (remap-sym-val prog1 prog2 pt (get pm v))])))))

    (c/slice? t)
    (update sym-val ::smt/elems (fn [es] (mapv #(remap-sym-val prog1 prog2 (second t) %) es)))

    (c/vec? t)
    (mapv #(remap-sym-val prog1 prog2 (nth t 2) %) sym-val)

    (contains? (:array-map prog1) t)
    (let [et (:elem (get (:array-map prog1) t))]
      (mapv #(remap-sym-val prog1 prog2 et %) sym-val))

    :else sym-val))

(defn- remap-concrete-val
  "Remap interpreter runtime struct values from prog1's fz keys to prog2's fz keys.
   Separate files assign independent sequential fz suffixes to identical struct fields."
  [prog1 prog2 t val]
  (cond
    (nil? val) nil

    (contains? (:struct-map prog1) t)
    (let [s1 (get (:struct-map prog1) t)
          s2 (get (:struct-map prog2) t)
          by-name (into {} (for [[fnm fz _] (:fields s1)] [fnm (get val fz)]))]
      (into {} (for [[fnm fz fty] (:fields s2)]
                 [fz (remap-concrete-val prog1 prog2 fty (get by-name fnm))])))

    (c/opt? t)
    (remap-concrete-val prog1 prog2 (second t) val)

    (c/err-union? t)
    (if (and (map? val) (contains? val :malm.interp/ok) (not= :void (second t)))
      (update val :malm.interp/ok #(remap-concrete-val prog1 prog2 (second t) %))
      val)

    (contains? (:union-map prog1) t)
    (let [[v payload] val
          pt (get-in prog1 [:union-map t :payload v])]
      (if pt [v (remap-concrete-val prog1 prog2 pt payload)] val))

    (c/slice? t)
    (mapv #(remap-concrete-val prog1 prog2 (second t) %) val)

    (c/vec? t)
    (mapv #(remap-concrete-val prog1 prog2 (nth t 2) %) val)

    (contains? (:array-map prog1) t)
    (let [et (:elem (get (:array-map prog1) t))]
      (mapv #(remap-concrete-val prog1 prog2 et %) val))

    :else val))

(defn- smt-eq-equiv
  "Structural SMT-LIB2 equivalence for Malm values in prog's type system.
   Uses SMT-LIB2 `(= a b)` instead of `(fp.eq a b)` on floats so +0.0 != -0.0
   is caught while NaN == NaN remains provable."
  [prog t a b]
  (cond
    (and (string? a) (= a b))
    "true"

    (c/float-type? t)
    (str "(= " a " " b ")")

    (or (= t :bool) (c/int-type? t) (contains? (:enum-map prog) t))
    (str "(= " a " " b ")")

    (c/opt? t)
    (smt/smt-or [(smt/smt-and [(str "(not " (::smt/some a) ")") (str "(not " (::smt/some b) ")")])
                 (smt/smt-and [(::smt/some a) (::smt/some b) (smt-eq-equiv prog (second t) (::smt/v a) (::smt/v b))])])

    (c/err-union? t)
    (smt/smt-or [(smt/smt-and [(::smt/ok a) (::smt/ok b)
                               (if (= :void (second t))
                                 "true"
                                 (smt-eq-equiv prog (second t) (::smt/v a) (::smt/v b)))])
                 (smt/smt-and [(str "(not " (::smt/ok a) ")") (str "(not " (::smt/ok b) ")")
                               (str "(= " (::smt/e a) " " (::smt/e b) ")")])])

    (contains? (:union-map prog) t)
    (let [un (get (:union-map prog) t)]
      (smt/smt-and (cons (str "(= " (::smt/tag a) " " (::smt/tag b) ")")
                         (for [[v pt] (:payload un)]
                           (str "(=> (= " (::smt/tag a) " " (smt/bv-lit 8 (smt/union-idx prog t v)) ") "
                                (smt-eq-equiv prog pt (get (::smt/p a) v) (get (::smt/p b) v)) ")")))))

    (contains? (:struct-map prog) t)
    (let [sd (get (:struct-map prog) t)]
      (smt/smt-and (for [[_ fz fty] (:fields sd)]
                     (smt-eq-equiv prog fty (get a fz) (get b fz)))))

    (c/vec? t)
    (smt/smt-and (map #(smt-eq-equiv prog (nth t 2) %1 %2) a b))

    (contains? (:array-map prog) t)
    (let [elem (:elem (get (:array-map prog) t))]
      (smt/smt-and (map #(smt-eq-equiv prog elem %1 %2) a b)))

    :else
    (smt/smt-eq prog t a b)))

(defn- smt-eq-cross [prog1 prog2 t val1 val2]
  (smt-eq-equiv prog1 t val1 (remap-sym-val prog2 prog1 t val2)))

(defn- check-contract-preservation
  "Check whether new-fn dropped ^:opaque, ^:total, or any :ensures clause promised by old-fn."
  [chk-old f-old chk-new f-new]
  (let [old-contracts (get (smt/contracts chk-old) (:name f-old) {})
        new-contracts (get (smt/contracts chk-new) (:name f-new) {})
        old-ensures   (or (:ensures old-contracts) #{})
        new-ensures   (or (:ensures new-contracts) #{})
        missing-ens   (sort (set/difference old-ensures new-ensures))]
    (cond-> []
      (and (:opaque f-old) (not (:opaque f-new)))
      (conj {:kind :opaque-flag-dropped :fn (:name f-old)})

      (and (:total f-old) (not (:total f-new)))
      (conj {:kind :total-flag-dropped :fn (:name f-old)})

      (seq missing-ens)
      (into (map (fn [cl] {:kind :ensures-dropped :fn (:name f-old) :clause cl}) missing-ens)))))

(defn- clone-state
  "Create an isolated branch encoder state sharing :id, :decls, :fp, and :slices with base."
  [base]
  {:id (:id base)
   :decls (:decls base)
   :fp (:fp base)
   :slices (:slices base)
   :unroll (:unroll base)
   :slice-max (:slice-max base)
   :depth 0
   :traps (atom [])
   :left (atom [])
   :cells (atom [])
   :caps (atom [])
   :assumptions (atom [])
   :inductive (atom false)
   :ranges (atom @(:ranges base))})

(defn- find-fn [prog fn-name]
  (first (filter #(= fn-name (:name %)) (:fns prog))))

(defn- bit-space-summary [prog params slice-max]
  (let [bits-of (fn bits-of [t]
                  (cond
                    (= t :bool) 1
                    (c/int-type? t) (c/int-bits t)
                    (c/float-type? t) (if (= t :f32) 32 64)
                    (contains? (:enum-map prog) t) 8
                    (c/opt? t) (+ 1 (bits-of (second t)))
                    (c/slice? t) (* slice-max (bits-of (second t)))
                    (c/vec? t) (* (second t) (bits-of (nth t 2)))
                    (contains? (:struct-map prog) t)
                    (reduce + 0 (map #(bits-of (nth % 2)) (:fields (get (:struct-map prog) t))))
                    (contains? (:array-map prog) t)
                    (let [ai (get (:array-map prog) t)] (* (:len ai) (bits-of (:elem ai))))
                    :else 0))]
    (reduce + 0 (map (fn [[_ ty _]] (bits-of ty)) params))))

(defn vals-bit-equal?
  "Bit-exact structural value comparison matching SMT-LIB2 `=` on floats:
   distinguishes +0.0 from -0.0 and treats NaN == NaN."
  [a b]
  (cond
    (and (or (instance? Double a) (instance? Float a))
         (or (instance? Double b) (instance? Float b)))
    (let [da (double a)
          db (double b)]
      (or (and (Double/isNaN da) (Double/isNaN db))
          (= (Double/doubleToRawLongBits da) (Double/doubleToRawLongBits db))))

    (and (map? a) (map? b))
    (and (= (count a) (count b))
         (every? (fn [[k va]] (and (contains? b k) (vals-bit-equal? va (get b k)))) a))

    (and (sequential? a) (sequential? b))
    (and (= (count a) (count b))
         (every? true? (map vals-bit-equal? a b)))

    :else (= a b)))

(defn- safe-replay [chk fn-name args]
  (try
    (interp/call-fn-with-refs chk fn-name args)
    (catch Exception e
      {:trap :replay-exception :message (ex-message e)})))

(defn- align-replay
  "Remap struct keys in a replay result from prog-new to prog-old so value and
   &mut ref comparisons are invariant to declaration order."
  [prog-old prog-new f-old r-new]
  (if (contains? r-new :trap)
    r-new
    {:value (if (= :void (:ret f-old))
              (:value r-new)
              (remap-concrete-val prog-new prog-old (:ret f-old) (:value r-new)))
     :refs (into {} (for [[i v] (:refs r-new)
                          :let [[_ ty _] (nth (:params f-old) i)]]
                      [i (remap-concrete-val prog-new prog-old ty v)]))}))

(defn- replay-disagrees? [mode allow-drop? r-old r-new]
  (cond
    (and (not allow-drop?)
         (= :precondition (:trap r-new))
         (not= :precondition (:trap r-old)))
    :precondition-strengthened

    (and (= mode :strict) (contains? r-old :trap))
    :old-trap

    (contains? r-old :trap)
    false

    (contains? r-new :trap)
    (if (= :precondition (:trap r-new)) :precondition-strengthened :new-trap)

    (not (vals-bit-equal? (:value r-old) (:value r-new)))
    :value-mismatch

    (not (vals-bit-equal? (:refs r-old) (:refs r-new)))
    :mut-state-mismatch

    :else false))

(defn classify-proof-scope
  "Strictly classify proof scope: :universal ONLY when zero slice bounds,
   zero unroll caps, zero :assumptions, and zero contract drops."
  [{:keys [slices? slice-max caps? unroll assumptions contract-drops]}]
  (cond
    slices?
    (if (seq assumptions)
      (keyword (str "bounded-slice-" slice-max "-assumed"))
      (keyword (str "bounded-slice-" slice-max)))

    caps?
    (if (seq assumptions)
      (keyword (str "bounded-unroll-" unroll "-assumed"))
      (keyword (str "bounded-unroll-" unroll)))

    (seq assumptions)
    :assumed

    (seq contract-drops)
    :contract-dropped

    :else
    :universal))

(defn exit-code
  "Process exit code for a prove-equiv result map:
   0 only on :proved, 1 on :counterexample, 3 on :contract-violation, 2 otherwise."
  [res]
  (case (:status res)
    :proved 0
    :counterexample 1
    :contract-violation 3
    2))

(defn- check-side [side src dir]
  (try
    (m/checked-library src dir)
    (catch clojure.lang.ExceptionInfo x
      (if (:malm/error (ex-data x))
        (throw (ex-info (ex-message x) (assoc (ex-data x) :equiv/side side) x))
        (throw x)))))

(defn prove-equiv
  "Prove semantic equivalence (or Alive2 refinement) between old-fn in old-src
   and new-fn in new-src.

   opts:
     :old-dir, :new-dir      directories for resolving imports
     :rlimit                 Z3 step limit (default from malm.smt/z3-budget)
     :timeout-ms             wall-clock safety cap in ms (default 30,000)
     :unroll                 loop unroll cap when no :invariant/:max (default 40)
     :slice-max              max symbolic slice length (default 8)
     :mode                   :refine (default, Alive2) or :strict
     :allow-contract-drop    when true, permit contract drops / narrowed :requires (default false)
     :dump-smt               true (return :smt string) or file path (write script & return :smt-path)"
  [old-src old-fn new-src new-fn & [opts]]
  (let [t0 (System/nanoTime)
        mode (:mode opts :refine)
        unroll (:unroll opts 40)
        slice-max (:slice-max opts 8)
        allow-drop? (boolean (:allow-contract-drop opts))
        dump-smt (:dump-smt opts)
        z3-opts (merge {:timeout-ms 30000} opts)
        chk-old (check-side :old old-src (:old-dir opts "."))
        chk-new (check-side :new new-src (:new-dir opts "."))
        prog-old (interp/prepare chk-old)
        prog-new (interp/prepare chk-new)
        f-old (find-fn prog-old old-fn)
        f-new (find-fn prog-new new-fn)
        contract-drops (when (and f-old f-new)
                         (check-contract-preservation chk-old f-old chk-new f-new))]
    (cond
      (nil? f-old)
      {:status :error :unconditional? false :old-fn old-fn :new-fn new-fn
       :reason (str "function not found in old: " old-fn)}

      (nil? f-new)
      {:status :error :unconditional? false :old-fn old-fn :new-fn new-fn
       :reason (str "function not found in new: " new-fn)}

      (not= (count (:params f-old)) (count (:params f-new)))
      {:status :incompatible :unconditional? false :reason :arity-mismatch
       :old-fn old-fn :new-fn new-fn
       :old-arity (count (:params f-old)) :new-arity (count (:params f-new))}

      (not= (or (:refs f-old) #{}) (or (:refs f-new) #{}))
      {:status :incompatible :unconditional? false :reason :mut-ref-mismatch
       :old-fn old-fn :new-fn new-fn}

      (not (every? (fn [[[_ t1 _] [_ t2 _]]] (types-compatible? prog-old t1 prog-new t2))
                   (map vector (:params f-old) (:params f-new))))
      {:status :incompatible :unconditional? false :reason :param-type-mismatch
       :old-fn old-fn :new-fn new-fn}

      (not (types-compatible? prog-old (:ret f-old) prog-new (:ret f-new)))
      {:status :incompatible :unconditional? false :reason :return-type-mismatch
       :old-fn old-fn :new-fn new-fn}

      (and (seq contract-drops) (not allow-drop?))
      {:status :contract-violation
       :verdict :contract-dropped
       :unconditional? false
       :old-fn old-fn
       :new-fn new-fn
       :drops contract-drops
       :reason (str "candidate dropped contract(s): "
                    (str/join ", " (map (fn [d]
                                          (if (:clause d)
                                            (str (name (:kind d)) " " (:clause d))
                                            (name (:kind d))))
                                        contract-drops)))
       :total-ms (/ (- (System/nanoTime) t0) 1e6)}

      :else
      (try
        (let [st-base (smt/new-state {:unroll unroll :slice-max slice-max})
              leaves (atom [])
              refs (or (:refs f-old) #{})
              pnames (mapv (fn [[z t nm]]
                             (let [sv (smt/declare-param-val st-base prog-old (str "p_" nm) t leaves)]
                               {:z z :ty t :name nm :smt sv}))
                           (:params f-old))
              _ (doseq [{:keys [ty smt]} pnames]
                  (smt/assume-type-invs! st-base prog-old ty smt))
              req-env (into {} (map (fn [{:keys [z smt]}] [z smt]) pnames))
              old-req-exprs (mapv (fn [req]
                                    (smt/enc-expr st-base prog-old req-env "true" req))
                                  (:requires f-old))
              reqs-old-hold (smt/smt-and old-req-exprs)
              req-traps-old (smt/smt-or (map second @(:traps st-base)))

              st-old (clone-state st-base)
              st-new (clone-state st-base)

              env-old (into {}
                            (map-indexed
                             (fn [i {:keys [z ty smt]}]
                               [z (if (refs i) (smt/new-cell! st-old ty smt) smt)])
                             pnames))
              env-new (into {}
                            (map-indexed
                             (fn [i [_ ty _]]
                               (let [sv-new (remap-sym-val prog-old prog-new ty (:smt (nth pnames i)))]
                                 [(first (nth (:params f-new) i))
                                  (if (refs i) (smt/new-cell! st-new ty sv-new) sv-new)]))
                             (:params f-new)))

              ;; When contracts are enforced, strengthened :requires must be caught even on inputs
              ;; where old-fn's body traps, because callers must prove new-fn's preconditions.
              new-req-exprs (mapv (fn [req]
                                    (smt/enc-expr st-new prog-new env-new "true" req))
                                  (:requires f-new))
              reqs-new-hold (smt/smt-and new-req-exprs)
              precond-traps (if allow-drop?
                              []
                              (mapv (fn [rv] (str "(not " rv ")")) new-req-exprs))

              old-reqs (or (get-in (smt/contracts chk-old) [(:name f-old) :requires]) #{})
              new-reqs (or (get-in (smt/contracts chk-new) [(:name f-new) :requires]) #{})
              added-reqs (when allow-drop? (sort (set/difference new-reqs old-reqs)))
              effective-drops (cond-> (vec contract-drops)
                                (seq added-reqs)
                                (into (map (fn [cl] {:kind :requires-restricted :fn (:name f-new) :clause cl})
                                           added-reqs)))

              old-map-1 (into {} (for [i refs :let [z (first (nth (:params f-old) i))]]
                                   [z (smt/deref-local (get env-old z))]))
              res-old (smt/enc-tail st-old prog-old env-old "true" (:body f-old))
              ens-env-old (assoc env-old (:ret-z f-old) (:val res-old) ::smt/old old-map-1)
              _ (doseq [ens (:ensures f-old)]
                  (let [ev (smt/enc-expr st-old prog-old ens-env-old (:exit-pc res-old) ens)]
                    (smt/add-trap! st-old :postcondition (:exit-pc res-old) (str "(not " ev ")"))))
              _ (smt/exit-invs! st-old prog-old f-old env-old (:val res-old) (:exit-pc res-old))

              old-map-2 (into {} (for [i refs :let [z (first (nth (:params f-new) i))]]
                                   [z (smt/deref-local (get env-new z))]))
              res-new (smt/enc-tail st-new prog-new env-new "true" (:body f-new))
              ens-env-new (assoc env-new (:ret-z f-new) (:val res-new) ::smt/old old-map-2)
              _ (doseq [ens (:ensures f-new)]
                  (let [ev (smt/enc-expr st-new prog-new ens-env-new (:exit-pc res-new) ens)]
                    (smt/add-trap! st-new :postcondition (:exit-pc res-new) (str "(not " ev ")"))))
              _ (smt/exit-invs! st-new prog-new f-new env-new (:val res-new) (:exit-pc res-new))

              ;; Merge st-base effects so traps, caps, and opaque assumptions from
              ;; parameter struct invariants and old :requires are never dropped.
              traps-old-list (vec (concat @(:traps st-base) @(:traps st-old)))
              traps-new-list @(:traps st-new)
              traps-old (smt/smt-or (map second traps-old-list))
              traps-new (smt/smt-or (map second traps-new-list))
              precond-viol (smt/smt-or precond-traps)
              caps-all (vec (concat @(:caps st-base) @(:caps st-old) @(:caps st-new)))

              ret-eq (if (= :void (:ret f-old))
                       "true"
                       (smt-eq-cross prog-old prog-new (:ret f-old) (:val res-old) (:val res-new)))
              mut-eqs (for [i (sort refs)
                            :let [[z1 ty _] (nth (:params f-old) i)
                                  [z2 _  _] (nth (:params f-new) i)]]
                        (smt-eq-cross prog-old prog-new ty
                                      (smt/deref-local (get env-old z1))
                                      (smt/deref-local (get env-new z2))))
              all-eq (smt/smt-and (cons ret-eq mut-eqs))

              domain-guard (if allow-drop?
                             (smt/smt-and [reqs-old-hold reqs-new-hold])
                             reqs-old-hold)
              ;; Guarding violation with domain-guard (instead of asserting reqs-old-hold
              ;; unconditionally) lets :strict mode catch traps occurring inside old :requires.
              violation (if (= mode :strict)
                          (smt/smt-or [req-traps-old
                                       (smt/smt-and [domain-guard
                                                     (smt/smt-or [precond-viol traps-old traps-new (smt/smt-not all-eq)])])])
                          (smt/smt-and [domain-guard
                                        (smt/smt-or [precond-viol
                                                     (smt/smt-and [(smt/smt-not traps-old)
                                                                   (smt/smt-or [traps-new (smt/smt-not all-eq)])])])]))
              goal (smt/smt-and (cons violation (map smt/smt-not caps-all)))

              script (smt/z3-script prog-old st-base goal @leaves)
              _ (when (string? dump-smt)
                  (fs/create-dirs (or (fs/parent dump-smt) "."))
                  (spit dump-smt script))
              smt-lines (count (str/split-lines script))
              input-bits (bit-space-summary prog-old (:params f-old) slice-max)
              z3 (run-z3-with-stats script z3-opts)
              total-ms (/ (- (System/nanoTime) t0) 1e6)
              inductive? (or @(:inductive st-base) @(:inductive st-old) @(:inductive st-new))
              assumptions (vec (distinct (concat @(:assumptions st-base) @(:assumptions st-old) @(:assumptions st-new))))
              base-info (cond-> {:old-fn old-fn
                                 :new-fn new-fn
                                 :mode mode
                                 :input-bits input-bits
                                 :smt-lines smt-lines
                                 :traps-old (count traps-old-list)
                                 :traps-new (count traps-new-list)
                                 :z3-ms (:wall-ms z3)
                                 :total-ms total-ms
                                 :rlimit-budget (:rlimit-budget z3)}
                          (:rlimit-count z3) (assoc :rlimit-count (:rlimit-count z3))
                          (:z3-mem-mb z3) (assoc :z3-mem-mb (:z3-mem-mb z3))
                          (:sat-conflicts z3) (assoc :sat-conflicts (:sat-conflicts z3))
                          (:sat-vars z3) (assoc :sat-vars (:sat-vars z3))
                          @(:slices st-base) (assoc :slice-max slice-max)
                          (seq caps-all) (assoc :unroll-checked unroll)
                          inductive? (assoc :inductive true)
                          (seq assumptions) (assoc :assumptions assumptions)
                          (seq effective-drops) (assoc :contract-drops effective-drops)
                          (true? dump-smt) (assoc :smt script)
                          (string? dump-smt) (assoc :smt-path dump-smt))]
          (case (:verdict z3)
            "unsat"
            (let [cap-check (when (seq caps-all)
                              (run-z3-with-stats (smt/z3-script prog-old st-base (smt/smt-or caps-all) nil) z3-opts))]
              (if (and cap-check (not= "unsat" (:verdict cap-check)))
                (assoc base-info
                       :status :unknown
                       :verdict :loop-cap-exceeded
                       :unconditional? false
                       :reason (str "loop without :max/:invariant may exceed unroll=" unroll
                                    " (cap query: " (:verdict cap-check) ")")
                       :cap-rlimit (:rlimit-count cap-check))
                (let [scope (classify-proof-scope {:slices? (boolean @(:slices st-base))
                                                   :slice-max slice-max
                                                   :caps? (boolean (seq caps-all))
                                                   :unroll unroll
                                                   :assumptions assumptions
                                                   :contract-drops effective-drops})]
                  (assoc base-info
                         :status :proved
                         :verdict :unsat
                         :proof-scope scope
                         :domain scope
                         :unconditional? (= scope :universal)))))

            "sat"
            (let [arg-vec (smt/parse-model-args prog-old pnames (:out z3))
                  arg-vec-new (mapv (fn [[_ ty _] v] (remap-concrete-val prog-old prog-new ty v))
                                    (:params f-old) arg-vec)
                  arg-map (zipmap (map :name pnames) arg-vec)
                  r-old (safe-replay chk-old old-fn arg-vec)
                  r-new (align-replay prog-old prog-new f-old (safe-replay chk-new new-fn arg-vec-new))
                  disagree (replay-disagrees? mode allow-drop? r-old r-new)]
              (cond
                (and (not disagree) (or inductive? (seq assumptions)))
                (assoc base-info
                       :status :unknown
                       :verdict :sat-spurious
                       :unconditional? false
                       :reason "inductive loop havoc or opaque callee contract too weak for cross-fn equivalence (concrete replay agreed)"
                       :spurious-args arg-map
                       :old-replay r-old
                       :new-replay r-new)

                (= disagree :precondition-strengthened)
                (assoc base-info
                       :status :contract-violation
                       :verdict :precondition-strengthened
                       :unconditional? false
                       :kind :precondition-strengthened
                       :reason (str "candidate strengthened :requires precondition (rejected input " (pr-str arg-map) ")")
                       :args arg-map
                       :arg-vec arg-vec
                       :old-replay r-old
                       :new-replay r-new)

                :else
                (assoc base-info
                       :status :counterexample
                       :verdict :sat
                       :unconditional? false
                       :kind (or disagree (if (contains? r-old :trap) :old-trap :trap-or-mismatch))
                       :args arg-map
                       :arg-vec arg-vec
                       :old-replay r-old
                       :new-replay r-new)))

            (assoc base-info
                   :status :unknown
                   :verdict (keyword (or (:verdict z3) "unknown"))
                   :unconditional? false
                   :reason (if (= "unknown" (:verdict z3))
                             (str "Z3 rlimit " (:rlimit-budget z3) " exhausted")
                             (str "Z3 timeout after " (quot (:timeout-ms z3-opts) 1000) " s")))))
        (catch clojure.lang.ExceptionInfo ex
          (if (:malm/error (ex-data ex))
            (throw ex)
            {:status :skipped
             :old-fn old-fn
             :new-fn new-fn
             :unconditional? false
             :reason (ex-message ex)
             :total-ms (/ (- (System/nanoTime) t0) 1e6)}))))))

(defn prove-equiv-files
  "Prove equivalence between old-fn in old-path and new-fn in new-path."
  [old-path old-fn new-path new-fn & [opts]]
  (prove-equiv (slurp old-path) old-fn
               (slurp new-path) new-fn
               (assoc opts
                      :old-dir (str (or (fs/parent old-path) "."))
                      :new-dir (str (or (fs/parent new-path) ".")))))

(defn format-human
  "Format a prove-equiv result map as a single-line human summary."
  [res]
  (let [scope (or (:proof-scope res) (:domain res))
        st (case (:status res)
             :proved (cond
                       (= scope :universal) "PROVED-UNIV"
                       (= scope :assumed) "PROVED-ASSUMED"
                       (= scope :contract-dropped) "PROVED-CONTRACT-DROPPED"
                       :else "PROVED-BOUNDED")
             (str/upper-case (name (:status res))))
        ms (format "%.1f ms" (double (or (:z3-ms res) (:total-ms res) 0.0)))
        rl (if (:rlimit-count res) (str "rlimit=" (:rlimit-count res)) "rlimit=n/a")
        assump (when (seq (:assumptions res))
                 (str ", assumptions=" (str/join "," (map #(str (name (:mode %)) ":" (:fn %)) (:assumptions res)))))]
    (case (:status res)
      :proved
      (format "%-23s %s == %s  [2^%d space, scope=%s%s, %s, %s, %d SMT lines]"
              st (:old-fn res) (:new-fn res) (or (:input-bits res) 0)
              (name (or scope :unknown)) (or assump "") ms rl (or (:smt-lines res) 0))

      :counterexample
      (format "%-23s %s != %s  [%s, %s, %s]  args=%s  old=%s  new=%s"
              st (:old-fn res) (:new-fn res) (name (or (:kind res) :mismatch))
              ms rl (pr-str (:args res)) (pr-str (:old-replay res)) (pr-str (:new-replay res)))

      :contract-violation
      (if (:args res)
        (format "%-23s %s !~ %s  [%s, %s, %s]  args=%s  old=%s  new=%s"
                st (:old-fn res) (:new-fn res) (name (or (:verdict res) :contract-violation))
                ms rl (pr-str (:args res)) (pr-str (:old-replay res)) (pr-str (:new-replay res)))
        (format "%-23s %s !~ %s  [%s, %s]"
                st (:old-fn res) (:new-fn res) (or (:reason res) "contract dropped") ms))

      (format "%-23s %s ? %s  [%s, %s, %s]  %s"
              st (:old-fn res) (:new-fn res) (name (or (:verdict res) (:status res) :unknown))
              ms rl (or (:reason res) "")))))
