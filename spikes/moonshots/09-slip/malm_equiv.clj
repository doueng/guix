(ns malm-equiv
  "Z3 Semantic Equivalence & Alive2 Refinement Prover for Malm kernels.

   Encodes two Malm functions (old_fn, new_fn) into a SINGLE QF_BV / QF_FPBV
   SMT-LIB2 query sharing universal symbolic inputs, then asks Z3 whether ANY
   input can cause:
     (a) new_fn to trap where old_fn does not trap (Alive2 trap refinement), OR
     (b) new_fn to strengthen preconditions (:precondition-strengthened), OR
     (c) new_fn to return a different value (bit-exact for ints/structs and
         IEEE sign-of-zero + NaN-aware `=` for floats) or leave any &mut cell
         in a different state than old_fn.

   Contract & Scope Guarantees:
     - Rejects candidates that drop ^:opaque, ^:total, or any :ensures clause
       unless --allow-contract-drop is explicitly passed (:contract-violation).
     - Distinguishes :proof-scope strictly:
         :universal               zero slices, zero unroll caps, zero :assumptions,
                                  zero contract drops (:unconditional? true)
         :bounded-slice-N         slice parameters bounded to len <= N (:unconditional? false)
         :bounded-unroll-M        unannotated loop bounded by unroll=M (:unconditional? false)
         :assumed                 depends on opaque/PBT callee contracts (:unconditional? false)
         :bounded-slice-N-assumed both slice-bounded and assumption-dependent

   Usage:
     snabb -cp <malm/src> malm_equiv.clj OLD.malm OLD_FN NEW.malm NEW_FN [opts]
     opts: --rlimit N  --unroll N  --slice-max N  --timeout-ms N
           --mode refine|strict  --allow-contract-drop  --edn  --dump-smt PATH
           --suite SUITE.edn"
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.set :as set]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.core :as m]
            [malm.interp :as interp]
            [malm.smt :as smt]))

;; ---------------------------------------------------------------------------
;; Z3 execution with exact -st statistics (:rlimit-count, :max-memory)
;; ---------------------------------------------------------------------------

(defn parse-z3-stats [text]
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

(defn run-z3-with-stats [script opts]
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
    (when (and (not= exit 0) (not (#{"sat" "unsat" "unknown" "timeout"} verdict)))
      (throw (ex-info (str "z3 error: " err " / " out) {:exit exit :err err :out out})))
    (merge {:verdict verdict
            :out out
            :err err
            :wall-ms wall-ms
            :rlimit-budget rlimit}
           (parse-z3-stats combined))))

;; ---------------------------------------------------------------------------
;; Cross-program type compatibility, contract checking & bit-exact equality
;; ---------------------------------------------------------------------------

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
        (and a2 (= (:len a1) (:len a2))
             (types-compatible? prog1 (:elem a1) prog2 (:elem a2))))
      (contains? (:enum-map prog1) t1)
      (= (:variants (get (:enum-map prog1) t1))
         (:variants (get (:enum-map prog2) t2)))
      :else true)
    (and (c/slice? t1) (c/slice? t2))
    (types-compatible? prog1 (second t1) prog2 (second t2))
    (and (c/opt? t1) (c/opt? t2))
    (types-compatible? prog1 (second t1) prog2 (second t2))
    :else false))

(defn- remap-sym-val
  "Remap symbolic struct field keys from prog1's fz to prog2's fz (by field name)."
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
    (c/slice? t)
    (update sym-val ::smt/elems (fn [es] (mapv #(remap-sym-val prog1 prog2 (second t) %) es)))
    (contains? (:array-map prog1) t)
    (let [et (:elem (get (:array-map prog1) t))]
      (mapv #(remap-sym-val prog1 prog2 et %) sym-val))
    :else sym-val))

(defn- smt-eq-equiv
  "Equivalence predicate for Malm values in prog1's type system.
   CRITICAL: For IEEE-754 floats (:f32/:f64), uses SMT-LIB2 structural `(= a b)`
   rather than `(fp.eq a b)`:
     - `(= +0.0 -0.0)` is FALSE (catches sign-of-zero discrepancies)
     - `(= NaN NaN)`   is TRUE  (allows proving equivalence of NaN-returning fns)"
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

(defn- smt-eq-cross
  "Equivalence predicate between val1 (typed in prog1) and val2 (typed in prog2)."
  [prog1 prog2 t val1 val2]
  (let [val2-aligned (remap-sym-val prog2 prog1 t val2)]
    (smt-eq-equiv prog1 t val1 val2-aligned)))

(defn- check-contract-preservation
  "Verifies that new-fn does not silently drop ^:opaque, ^:total, or any :ensures
   clause promised by old-fn. Returns a vector of drop descriptors (empty if ok)."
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
  "Creates a branch encoding state sharing :id, :decls, :fp, :slices with base,
   but isolating :traps, :caps, :left, :cells, :assumptions, :inductive, :ranges."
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
                    (contains? (:struct-map prog) t)
                    (reduce + 0 (map #(bits-of (nth % 2)) (:fields (get (:struct-map prog) t))))
                    (contains? (:array-map prog) t)
                    (let [ai (get (:array-map prog) t)] (* (:len ai) (bits-of (:elem ai))))
                    :else 0))]
    (reduce + 0 (map (fn [[_ ty _]] (bits-of ty)) params))))

;; ---------------------------------------------------------------------------
;; Concrete replay helper with bit-exact float (+0.0 != -0.0, NaN == NaN) eq
;; ---------------------------------------------------------------------------

(defn- vals-bit-equal?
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

(defn- replay-disagrees? [mode r-old r-new]
  (cond
    ;; In :strict mode, even old trapping is a failure
    (and (= mode :strict) (contains? r-old :trap)) :old-trap
    ;; In :refine mode, old trapped -> new is unconstrained on old-trap inputs
    (contains? r-old :trap) false
    ;; Old succeeded, new trapped -> genuine trap regression (incl. strengthened :requires)
    (contains? r-new :trap) (if (= :precondition (:trap r-new)) :precondition-strengthened :new-trap)
    ;; Return value mismatch (bit-exact float aware)
    (not (vals-bit-equal? (:value r-old) (:value r-new))) :value-mismatch
    ;; &mut final state mismatch
    (not (vals-bit-equal? (:refs r-old) (:refs r-new))) :mut-state-mismatch
    :else false))

(defn- classify-proof-scope
  "Strictly distinguishes universal proofs from slice-bounded, unroll-bounded,
   assumption-dependent, or contract-dropped results."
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

;; ---------------------------------------------------------------------------
;; Main Equivalence & Refinement Prover
;; ---------------------------------------------------------------------------

(defn prove-equiv
  "Proves semantic equivalence (or Alive2 refinement) between old-fn in old-src
   and new-fn in new-src.

   opts:
     :old-dir, :new-dir      directories for resolving imports
     :rlimit                 Z3 step limit (default 40,000,000)
     :timeout-ms             wall-clock safety cap (default 30,000)
     :unroll                 loop unroll bound when no :invariant/:max (default 40)
     :slice-max              max symbolic slice length (default 8)
     :mode                   :refine (default, Alive2) or :strict
     :allow-contract-drop    when true, permit dropping ^:opaque/:ensures (default false)
     :dump-smt               optional file path to write generated SMT-LIB2 script"
  [old-src old-fn new-src new-fn & [opts]]
  (let [t0 (System/nanoTime)
        mode (:mode opts :refine)
        unroll (:unroll opts 40)
        slice-max (:slice-max opts 8)
        allow-drop? (boolean (:allow-contract-drop opts))
        z3-opts (merge {:rlimit 40000000 :timeout-ms 30000} opts)
        chk-old (m/checked-library old-src (:old-dir opts "."))
        chk-new (m/checked-library new-src (:new-dir opts "."))
        prog-old (interp/prepare chk-old)
        prog-new (interp/prepare chk-new)
        f-old (find-fn prog-old old-fn)
        f-new (find-fn prog-new new-fn)
        contract-drops (when (and f-old f-new)
                         (check-contract-preservation chk-old f-old chk-new f-new))]
    (cond
      (nil? f-old) {:status :error :reason (str "function not found in old: " old-fn)}
      (nil? f-new) {:status :error :reason (str "function not found in new: " new-fn)}
      (not= (count (:params f-old)) (count (:params f-new)))
      {:status :incompatible :reason :arity-mismatch
       :old-arity (count (:params f-old)) :new-arity (count (:params f-new))}
      (not= (or (:refs f-old) #{}) (or (:refs f-new) #{}))
      {:status :incompatible :reason :mut-ref-mismatch}
      (not (every? (fn [[[_ t1 _] [_ t2 _]]] (types-compatible? prog-old t1 prog-new t2))
                   (map vector (:params f-old) (:params f-new))))
      {:status :incompatible :reason :param-type-mismatch}
      (not (types-compatible? prog-old (:ret f-old) prog-new (:ret f-new)))
      {:status :incompatible :reason :return-type-mismatch}
      (and (seq contract-drops) (not allow-drop?))
      {:status :contract-violation
       :verdict :contract-dropped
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
              ;; 1. Shared universal symbolic parameters
              pnames (mapv (fn [[z t nm]]
                             (let [sv (smt/declare-param-val st-base prog-old (str "p_" nm) t leaves)]
                               {:z z :ty t :name nm :smt sv}))
                           (:params f-old))
              ;; Assume parameter struct/type invariants on shared inputs
              _ (doseq [{:keys [ty smt]} pnames]
                  (smt/assume-type-invs! st-base prog-old ty smt))
              ;; Assume old's :requires preconditions on shared inputs
              req-env (into {} (map (fn [{:keys [z smt]}] [z smt]) pnames))
              _ (doseq [req (:requires f-old)]
                  (let [rv (smt/enc-expr st-base prog-old req-env "true" req)]
                    (smt/emit-decl! st-base (str "(assert " rv ")"))))

              ;; 2. Clone isolated states for old and new (sharing decls & id counter)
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

              ;; Check that new does not strengthen :requires beyond old
              _ (doseq [req (:requires f-new)]
                  (let [rv (smt/enc-expr st-new prog-new env-new "true" req)]
                    (smt/add-trap! st-new :precondition-strengthened "true" (str "(not " rv ")"))))

              ;; 3. Encode OLD body + ensures + exit invariants
              old-map-1 (into {} (for [i refs :let [z (first (nth (:params f-old) i))]]
                                   [z (smt/deref-local (get env-old z))]))
              res-old (smt/enc-tail st-old prog-old env-old "true" (:body f-old))
              ens-env-old (assoc env-old (:ret-z f-old) (:val res-old) ::smt/old old-map-1)
              _ (doseq [ens (:ensures f-old)]
                  (let [ev (smt/enc-expr st-old prog-old ens-env-old (:exit-pc res-old) ens)]
                    (smt/add-trap! st-old :postcondition (:exit-pc res-old) (str "(not " ev ")"))))
              _ (smt/exit-invs! st-old prog-old f-old env-old (:val res-old) (:exit-pc res-old))

              ;; 4. Encode NEW body + ensures + exit invariants
              old-map-2 (into {} (for [i refs :let [z (first (nth (:params f-new) i))]]
                                   [z (smt/deref-local (get env-new z))]))
              res-new (smt/enc-tail st-new prog-new env-new "true" (:body f-new))
              ens-env-new (assoc env-new (:ret-z f-new) (:val res-new) ::smt/old old-map-2)
              _ (doseq [ens (:ensures f-new)]
                  (let [ev (smt/enc-expr st-new prog-new ens-env-new (:exit-pc res-new) ens)]
                    (smt/add-trap! st-new :postcondition (:exit-pc res-new) (str "(not " ev ")"))))
              _ (smt/exit-invs! st-new prog-new f-new env-new (:val res-new) (:exit-pc res-new))

              ;; 5. Construct Equivalence & Trap-Refinement Verification Condition
              traps-old-list @(:traps st-old)
              traps-new-list @(:traps st-new)
              traps-old (smt/smt-or (map second traps-old-list))
              traps-new (smt/smt-or (map second traps-new-list))
              caps-all (vec (concat @(:caps st-old) @(:caps st-new)))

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

              ;; Violation formula: does there exist an input where refinement/equiv fails?
              violation (if (= mode :strict)
                          (smt/smt-or [traps-old traps-new (smt/smt-not all-eq)])
                          (smt/smt-and [(smt/smt-not traps-old)
                                        (smt/smt-or [traps-new (smt/smt-not all-eq)])]))
              goal (smt/smt-and (cons violation (map smt/smt-not caps-all)))

              script (smt/z3-script prog-old st-base goal @leaves)
              _ (when-let [p (:dump-smt opts)]
                  (fs/create-dirs (or (fs/parent p) "."))
                  (spit p script))
              smt-lines (count (str/split-lines script))
              input-bits (bit-space-summary prog-old (:params f-old) slice-max)
              z3 (run-z3-with-stats script z3-opts)
              total-ms (/ (- (System/nanoTime) t0) 1e6)
              inductive? (or @(:inductive st-old) @(:inductive st-new))
              assumptions (vec (distinct (concat @(:assumptions st-old) @(:assumptions st-new))))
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
                          (:z3-mem-mb z3)    (assoc :z3-mem-mb (:z3-mem-mb z3))
                          (:sat-conflicts z3) (assoc :sat-conflicts (:sat-conflicts z3))
                          (:sat-vars z3)     (assoc :sat-vars (:sat-vars z3))
                          @(:slices st-base) (assoc :slice-max slice-max)
                          (seq caps-all)     (assoc :unroll-checked unroll)
                          inductive?         (assoc :inductive true)
                          (seq assumptions)  (assoc :assumptions assumptions)
                          (seq contract-drops) (assoc :contract-drops contract-drops))]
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
                                                   :contract-drops contract-drops})]
                  (assoc base-info
                         :status :proved
                         :verdict :unsat
                         :proof-scope scope
                         :domain scope
                         :unconditional? (= scope :universal)))))

            "sat"
            (let [arg-vec (smt/parse-model-args prog-old pnames (:out z3))
                  arg-map (zipmap (map :name pnames) arg-vec)
                  r-old (safe-replay chk-old old-fn arg-vec)
                  r-new (safe-replay chk-new new-fn arg-vec)
                  disagree (replay-disagrees? mode r-old r-new)]
              (if (and (not disagree) (or inductive? (seq assumptions)))
                (assoc base-info
                       :status :unknown
                       :verdict :sat-spurious
                       :unconditional? false
                       :reason "inductive loop havoc or opaque callee contract too weak for cross-fn equivalence (concrete replay agreed)"
                       :spurious-args arg-map
                       :old-replay r-old
                       :new-replay r-new)
                (assoc base-info
                       :status :counterexample
                       :verdict :sat
                       :unconditional? false
                       :kind (or disagree (if (contains? r-old :trap) :old-trap :trap-or-mismatch))
                       :args arg-map
                       :arg-vec arg-vec
                       :old-replay r-old
                       :new-replay r-new)))

            ;; unknown / timeout
            (assoc base-info
                   :status :unknown
                   :verdict (keyword (or (:verdict z3) "unknown"))
                   :unconditional? false
                   :reason (if (= "unknown" (:verdict z3))
                             (str "Z3 rlimit " (:rlimit-budget z3) " exhausted")
                             (str "Z3 timeout after " (quot (:timeout-ms z3-opts) 1000) " s")))))
        (catch clojure.lang.ExceptionInfo ex
          {:status :skipped
           :old-fn old-fn
           :new-fn new-fn
           :unconditional? false
           :reason (ex-message ex)
           :total-ms (/ (- (System/nanoTime) t0) 1e6)})))))

(defn prove-equiv-files [old-path old-fn new-path new-fn & [opts]]
  (prove-equiv (slurp old-path) old-fn
               (slurp new-path) new-fn
               (assoc opts
                      :old-dir (str (or (fs/parent old-path) "."))
                      :new-dir (str (or (fs/parent new-path) ".")))))

;; ---------------------------------------------------------------------------
;; CLI Entry Point
;; ---------------------------------------------------------------------------

(defn- parse-args [args]
  (loop [xs args pos [] opts {}]
    (if-let [x (first xs)]
      (case x
        "--rlimit"              (recur (nnext xs) pos (assoc opts :rlimit (parse-long (second xs))))
        "--unroll"              (recur (nnext xs) pos (assoc opts :unroll (parse-long (second xs))))
        "--slice-max"           (recur (nnext xs) pos (assoc opts :slice-max (parse-long (second xs))))
        "--timeout-ms"          (recur (nnext xs) pos (assoc opts :timeout-ms (parse-long (second xs))))
        "--mode"                (recur (nnext xs) pos (assoc opts :mode (keyword (second xs))))
        "--dump-smt"            (recur (nnext xs) pos (assoc opts :dump-smt (second xs)))
        "--suite"               (recur (nnext xs) pos (assoc opts :suite (second xs)))
        "--allow-contract-drop" (recur (rest xs) pos (assoc opts :allow-contract-drop true))
        "--edn"                 (recur (rest xs) pos (assoc opts :edn true))
        (recur (rest xs) (conj pos x) opts))
      {:pos pos :opts opts})))

(defn- format-human [res]
  (let [scope (or (:proof-scope res) (:domain res))
        st (case (:status res)
             :proved (cond
                       (= scope :universal) "PROVED-UNIV"
                       (= scope :assumed) "PROVED-ASSUMED"
                       :else "PROVED-BOUNDED")
             (str/upper-case (name (:status res))))
        ms (format "%.1f ms" (double (or (:z3-ms res) (:total-ms res) 0.0)))
        rl (if (:rlimit-count res) (str "rlimit=" (:rlimit-count res)) "rlimit=n/a")
        assump (when (seq (:assumptions res))
                 (str ", assumptions=" (str/join "," (map #(str (name (:mode %)) ":" (:fn %)) (:assumptions res)))))]
    (case (:status res)
      :proved
      (format "%-18s %s == %s  [2^%d space, scope=%s%s, %s, %s, %d SMT lines]"
              st (:old-fn res) (:new-fn res) (or (:input-bits res) 0)
              (name (or scope :unknown)) (or assump "") ms rl (or (:smt-lines res) 0))
      :counterexample
      (format "%-18s %s != %s  [%s, %s, %s]  args=%s  old=%s  new=%s"
              st (:old-fn res) (:new-fn res) (name (or (:kind res) :mismatch))
              ms rl (pr-str (:args res)) (pr-str (:old-replay res)) (pr-str (:new-replay res)))
      :contract-violation
      (format "%-18s %s !~ %s  [%s, %s]"
              st (:old-fn res) (:new-fn res) (or (:reason res) "contract dropped") ms)
      (format "%-18s %s ? %s  [%s, %s, %s]  %s"
              st (:old-fn res) (:new-fn res) (name (or (:verdict res) :unknown))
              ms rl (or (:reason res) "")))))

(defn -main [& args]
  (let [{:keys [pos opts]} (parse-args args)]
    (cond
      (:suite opts)
      (let [suite (edn/read-string (slurp (:suite opts)))
            results (mapv (fn [tc]
                            (let [r (prove-equiv-files (:old-file tc) (:old-fn tc)
                                                       (:new-file tc) (:new-fn tc)
                                                       (merge opts (:opts tc)))]
                              (assoc r :id (:id tc) :category (:category tc) :expect (:expect tc))))
                          suite)]
        (if (:edn opts)
          (prn results)
          (doseq [r results]
            (println (format "[%-22s] %s" (name (:id r)) (format-human r)))))
        (System/exit 0))

      (= 4 (count pos))
      (let [[old-f old-fn new-f new-fn] pos
            res (prove-equiv-files old-f old-fn new-f new-fn opts)]
        (if (:edn opts)
          (prn res)
          (println (format-human res)))
        (System/exit (case (:status res) :proved 0 :counterexample 1 :contract-violation 3 2)))

      :else
      (do (binding [*out* *err*]
            (println "usage: malm_equiv.clj OLD.malm OLD_FN NEW.malm NEW_FN [--rlimit N] [--unroll N] [--slice-max N] [--timeout-ms N] [--mode refine|strict] [--allow-contract-drop] [--edn] [--dump-smt PATH]"))
          (System/exit 64)))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
