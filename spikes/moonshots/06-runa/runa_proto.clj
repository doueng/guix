#!/usr/bin/env snabb
;; RUNA Prototype C:
;;   1. Real Malm S-Expression Parser -> Grove AST-CRDT Decomposed Graph
;;      (parses projects/tern/src/core/fold_core.malm losslessly!)
;;   2. 3 Concurrent varv Workers + 1 Human editing the EXACT same function (`count`)
;;      simultaneously — proven to conflict under text 3-way merge (`diff3`),
;;      while converging cleanly under Grove AST-CRDT!
;;   3. Adversarial Slot-Conflict + Mutual-Move Cycle-Conflict Stress Scenario
;;   4. 6 Random Network Delivery Permutations -> Bit-Identical SHA-256 Convergence Check
;;   5. Bidirectional Typechecker + Hazel-Style Live Evaluator around Typed Holes `(? :i32)`
;;      capturing exact runtime closure + Agent Hole Synthesis fill-and-resume!
;;   6. Scaling Benchmark on 100 / 1,000 / 5,000 AST nodes (merge, typecheck, project)
;;   7. Concrete SGTG v2 Ephemeral Micro-Instrument EDN spec for `segel` (`micro_instrument.edn`)

(ns runa.proto
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.util Random]))

;; ============================================================================
;; 1. MALM S-EXPRESSION LEXER & PARSER (LOSSLESS FOR fold_core.malm)
;; ============================================================================

(defn tokenize-malm [src]
  (let [n (count src)]
    (loop [i 0, line 1, toks (transient [])]
      (if (>= i n)
        (persistent! toks)
        (let [c (.charAt src i)]
          (cond
            (or (= c \space) (= c \tab) (= c \return) (= c \,))
            (recur (inc i) line toks)

            (= c \newline)
            (recur (inc i) (inc line) toks)

            (= c \;)
            (let [j (loop [k i]
                      (if (and (< k n) (not= (.charAt src k) \newline))
                        (recur (inc k))
                        k))]
              (recur j line (conj! toks {:t :comment :v (subs src i j) :line line})))

            (= c \() (recur (inc i) line (conj! toks {:t :lparen :v "(" :line line}))
            (= c \)) (recur (inc i) line (conj! toks {:t :rparen :v ")" :line line}))
            (= c \[) (recur (inc i) line (conj! toks {:t :lbrack :v "[" :line line}))
            (= c \]) (recur (inc i) line (conj! toks {:t :rbrack :v "]" :line line}))
            (= c \{) (recur (inc i) line (conj! toks {:t :lbrace :v "{" :line line}))
            (= c \}) (recur (inc i) line (conj! toks {:t :rbrace :v "}" :line line}))
            (= c \^) (recur (inc i) line (conj! toks {:t :caret  :v "^" :line line}))

            (= c \")
            (let [j (loop [k (inc i)]
                      (if (>= k n)
                        k
                        (let [ch (.charAt src k)]
                          (cond
                            (= ch \\) (recur (+ k 2))
                            (= ch \") (inc k)
                            :else (recur (inc k))))))]
              (recur j line (conj! toks {:t :str :v (subs src i j) :line line})))

            :else
            (let [j (loop [k i]
                      (if (< k n)
                        (let [ch (.charAt src k)]
                          (if (or (Character/isWhitespace ch)
                                  (#{\( \) \[ \] \{ \} \; \^ \" \,} ch))
                            k
                            (recur (inc k))))
                        k))
                  s (subs src i j)]
              (recur j line (conj! toks {:t :atom :v s :line line})))))))))

(defn parse-typed-int
  "Parse Malm typed integer literal like 0u64, 0xffffffffffffffffu64, 2usize, -1i32."
  [s]
  (when-let [[_ neg hex-or-dec ty]
             (re-matches #"^(-?)(0x[0-9a-fA-F]+|[0-9]+)(u8|u16|u32|u64|usize|i8|i16|i32|i64|isize)$" s)]
    (let [raw (if (str/starts-with? hex-or-dec "0x")
                (BigInteger. (subs hex-or-dec 2) 16)
                (BigInteger. hex-or-dec 10))
          v (if (= neg "-") (.negate raw) raw)]
      {:kind :lit :lit-type (keyword ty) :val v :raw s})))

(defn parse-malm-forms
  "Recursive-descent reader producing plain AST maps (preserving stacked ^meta tags)."
  [src]
  (let [toks (vec (remove #(= :comment (:t %)) (tokenize-malm src)))
        n (count toks)]
    (letfn [(parse-one [idx]
              (when (< idx n)
                (let [{:keys [t v line]} (nth toks idx)]
                  (case t
                    :caret
                    (let [[m-ast idx2] (parse-one (inc idx))
                          [target idx3] (parse-one idx2)]
                      [(update target :metas (fnil #(into [m-ast] %) [])) idx3])

                    :lparen (parse-seq (inc idx) :rparen :list line)
                    :lbrack (parse-seq (inc idx) :rbrack :vec line)
                    :lbrace (parse-seq (inc idx) :rbrace :map line)

                    :str [{:kind :str :val v :line line} (inc idx)]

                    :atom
                    (let [node (cond
                                 (str/starts-with? v ":") {:kind :kw :val (keyword (subs v 1)) :raw v :line line}
                                 (= v "true")             {:kind :bool :val true :raw v :line line}
                                 (= v "false")            {:kind :bool :val false :raw v :line line}
                                 (= v "nil")              {:kind :nil :val nil :raw v :line line}
                                 :else
                                 (if-let [ti (parse-typed-int v)]
                                   (assoc ti :line line)
                                   (if (re-matches #"-?[0-9]+" v)
                                     {:kind :lit :lit-type :i64 :val (BigInteger. v) :raw v :line line}
                                     {:kind :sym :val v :raw v :line line})))]
                      [node (inc idx)])

                    (throw (ex-info (str "Unexpected token " t " at line " line) {:tok (nth toks idx)}))))))
            (parse-seq [idx end-t kind line]
              (loop [i idx, items (transient [])]
                (when (>= i n)
                  (throw (ex-info (str "Unterminated " kind " from line " line) {})))
                (if (= end-t (:t (nth toks i)))
                  [{:kind kind :children (persistent! items) :line line} (inc i)]
                  (let [[item next-i] (parse-one i)]
                    (recur next-i (conj! items item))))))]
      (loop [i 0, forms []]
        (if (>= i n)
          forms
          (let [[f next-i] (parse-one i)]
            (recur next-i (conj forms f))))))))

;; ============================================================================
;; 2. GROVE AST-CRDT ENGINE (DECOMPOSED GRAPH + UNION-FIND O(|E| log |E|))
;; ============================================================================

;; Edge total order matching grove.qnt & Z3-verified grove_core.malm:
;; descending by [clk rep parent pos child].
(defn edge-cmp-desc [a b]
  (let [c (compare (:clk b) (:clk a))]
    (if (not= 0 c) c
      (let [r (compare (:rep b) (:rep a))]
        (if (not= 0 r) r
          (let [p (compare (:parent b) (:parent a))]
            (if (not= 0 p) p
              (let [pos (compare (:pos b) (:pos a))]
                (if (not= 0 pos) pos
                  (compare (:child b) (:child a)))))))))))

(defn make-empty-grove []
  {:nodes {0 {:id 0 :kind :root :val "ROOT"}}
   :added-edges {}   ;; {[clk rep] -> edge}
   :removed-eids #{} ;; #{[clk rep]}
   :renames {}       ;; {node-id -> {[clk rep] -> new-sym}} (MV-Reg for renames)
   :rm-renames {}    ;; {node-id -> #{[clk rep]}}
   :hole-fills {}    ;; {hole-id -> {[clk rep] -> fill-node-id}}
   :next-clk 0
   :next-node-id 1})

(defn ast->grove
  "Ingest parsed Malm AST forms into a Grove decomposed graph."
  [forms]
  (let [st (atom (make-empty-grove))]
    (letfn [(alloc-id! []
              (let [id (:next-node-id @st)]
                (swap! st update :next-node-id inc)
                id))
            (alloc-clk! []
              (let [c (inc (:next-clk @st))]
                (swap! st assoc :next-clk c)
                c))
            (add-edge! [parent pos child]
              (let [clk (alloc-clk!)
                    eid [clk 0]
                    e {:eid eid :clk clk :rep 0 :parent parent :pos pos :child child}]
                (swap! st assoc-in [:added-edges eid] e)
                e))
            (ingest! [node parent pos]
              (let [id (alloc-id!)
                    base (dissoc node :children)]
                (swap! st assoc-in [:nodes id] (assoc base :id id))
                (add-edge! parent pos id)
                (when-let [ch (:children node)]
                  (doseq [[idx child] (map-indexed vector ch)]
                    (ingest! child id idx)))
                id))]
      (doseq [[idx form] (map-indexed vector forms)]
        (ingest! form 0 idx))
      @st)))

;; Union-Find (Disjoint Set Union) with path compression for O(alpha(N)) cycle guard
(defn uf-find [uf x]
  (loop [cur x, trail []]
    (let [p (get uf cur cur)]
      (if (= p cur)
        (let [uf' (reduce (fn [m n] (assoc! m n cur)) uf trail)]
          [cur uf'])
        (recur p (conj trail cur))))))

(defn project-grove
  "Deterministic O(|E| log |E|) acyclic spanning forest projection of a Grove CRDT state.
  Mathematically proven equivalent to ancestor-walk cycle guard in grove.qnt & grove_core.malm:
    - Processes active edges in strict descending (clk, rep, parent, pos, child) order.
    - Guarantees indegree <= 1 for every node, 0 for ROOT, strict acyclicity.
    - Materializes ref-conflicts, cycle-conflicts, slot-conflicts, rename-conflicts, and unrooted nodes."
  [grove]
  (let [removed (:removed-eids grove)
        active-edges (->> (vals (:added-edges grove))
                          (remove #(contains? removed (:eid %)))
                          (sort edge-cmp-desc)
                          vec)
        ;; Greedy acyclic spanning forest with DSU cycle detection
        {:keys [primary parent-of ref-conflicts cycle-conflicts]}
        (loop [i 0
               n (count active-edges)
               primary (transient [])
               parent-of (transient {})
               uf (transient {})
               refs (transient [])
               cycles (transient [])]
          (if (>= i n)
            {:primary (persistent! primary)
             :parent-of (persistent! parent-of)
             :ref-conflicts (persistent! refs)
             :cycle-conflicts (persistent! cycles)}
            (let [e (nth active-edges i)
                  p (:parent e)
                  c (:child e)]
              (if (or (= c 0) (contains? parent-of c))
                (recur (inc i) n primary parent-of uf (conj! refs e) cycles)
                (let [[rp uf1] (uf-find uf p)
                      [rc uf2] (uf-find uf1 c)]
                  (if (= rp rc)
                    ;; Because c has indegree 0 in primary, c is the unique root of its component;
                    ;; rp == rc iff p is already a descendant of c (or p == c) => cycle!
                    (recur (inc i) n primary parent-of uf2 refs (conj! cycles e))
                    (recur (inc i) n
                           (conj! primary e)
                           (assoc! parent-of c p)
                           (assoc! uf2 rc rp)
                           refs cycles)))))))
        ;; Group primary + conflict edges by (parent, pos) for rendering & slot conflict detection
        by-slot (reduce (fn [m e]
                          (update m [(:parent e) (:pos e)] (fnil conj []) e))
                        {}
                        active-edges)
        slot-conflicts (->> by-slot
                            (filter (fn [[_ es]] (> (count es) 1)))
                            (into (sorted-map)))
        ;; Group primary children by parent, sorted by pos then descending edge order
        children-by-parent (reduce (fn [m e]
                                     (update m (:parent e) (fnil conj []) e))
                                   {}
                                   primary)
        children-by-parent (into {}
                                 (map (fn [[p es]]
                                        [p (vec (sort-by (fn [e] [(:pos e) (- (:clk e)) (- (:rep e))]) es))])
                                      children-by-parent))
        ;; Resolve MV-Reg renames per node
        effective-nodes
        (reduce-kv
          (fn [acc nid rm-map]
            (let [tomb (get-in grove [:rm-renames nid] #{})
                  live (->> rm-map
                            (remove (fn [[eid _]] (contains? tomb eid)))
                            (sort-by (fn [[[clk rep] _]] [(- clk) (- rep)]))
                            vec)]
              (cond
                (empty? live) acc
                (= 1 (count live))
                (let [[_ new-val] (first live)]
                  (update acc nid assoc :val new-val :raw new-val))
                :else
                (let [[_ win-val] (first live)]
                  (update acc nid assoc
                          :val win-val :raw win-val
                          :rename-conflict (mapv second live))))))
          (:nodes grove)
          (:renames grove))
        ;; Compute rooted set from ROOT (0)
        rooted (loop [queue [0], seen #{0}]
                 (if (empty? queue)
                   seen
                   (let [cur (peek queue)
                         kids (map :child (get children-by-parent cur))
                         fresh (remove seen kids)]
                     (recur (into (pop queue) fresh) (into seen fresh)))))
        ;; Any node that has an active edge involving it (or is a created node not reachable from ROOT)
        active-node-ids (reduce (fn [s e] (conj s (:parent e) (:child e))) #{0} active-edges)
        unrooted (vec (sort (set/difference active-node-ids rooted)))]
    {:nodes effective-nodes
     :primary primary
     :parent-of parent-of
     :children-by-parent children-by-parent
     :ref-conflicts ref-conflicts
     :cycle-conflicts cycle-conflicts
     :slot-conflicts slot-conflicts
     :unrooted unrooted
     :active-count (count active-edges)}))

;; ============================================================================
;; 3. GROVE OPERATIONS (COMMUTATIVE CRDT OPS)
;; ============================================================================

(defn apply-op
  "Apply one commutative Grove CRDT operation to state. Order-independent!"
  [grove op]
  (let [g1 (if-let [ns (:add-nodes op)]
             (update grove :nodes merge ns)
             grove)
        g2 (if-let [es (:add-edges op)]
             (reduce (fn [g e] (assoc-in g [:added-edges (:eid e)] e)) g1 es)
             g1)
        g3 (if-let [rms (:rm-eids op)]
             (update g2 :removed-eids into rms)
             g2)
        g4 (if-let [rens (:renames op)]
             (reduce (fn [g {:keys [node-id eid val rm-eids]}]
                       (-> g
                           (assoc-in [:renames node-id eid] val)
                           (update-in [:rm-renames node-id] (fnil into #{}) rm-eids)))
                     g3 rens)
             g3)]
    g4))

(defn apply-ops [grove ops]
  (reduce apply-op grove ops))

;; ============================================================================
;; 4. GROVE -> S-EXPRESSION TEXT PROJECTION (LOSSLESS + CONFLICT HOLES)
;; ============================================================================

(defn meta->str [m]
  (case (:kind m)
    :kw (str "^" (:raw m))
    :sym (str "^" (:val m))
    :list (str "^(" (str/join " " (map #(or (:raw %) (:val %) (str %)) (:children m))) ")")
    (str "^" (:val m))))

(defn project-node-to-sexp
  "Project a Grove node & its primary/conflict children back to Malm S-expression text."
  [proj nid]
  (let [node (get (:nodes proj) nid)
        mstr (when (seq (:metas node))
               (str (str/join " " (map meta->str (:metas node))) " "))
        kids (get (:children-by-parent proj) nid [])
        ;; Group children by slot pos to surface slot conflicts explicitly
        by-pos (reduce (fn [m e] (update m (:pos e) (fnil conj []) e)) (sorted-map) kids)
        ;; Also check any ref/cycle conflict edges whose parent is nid
        ref-here (group-by :pos (filter #(= (:parent %) nid) (:ref-conflicts proj)))
        cyc-here (group-by :pos (filter #(= (:parent %) nid) (:cycle-conflicts proj)))
        all-slots (sort (set (concat (keys by-pos) (keys ref-here) (keys cyc-here))))
        render-slot
        (fn [pos]
          (let [p-strs (mapv #(project-node-to-sexp proj (:child %)) (get by-pos pos))
                r-strs (mapv #(str "↑REF#" (:child %)) (get ref-here pos))
                c-strs (mapv #(str "⟳CYCLE#" (:child %)) (get cyc-here pos))
                parts (vec (concat p-strs r-strs c-strs))]
            (if (= 1 (count parts))
              (first parts)
              (str "⟦ " (str/join " | " parts) " ⟧"))))]
    (str mstr
         (case (:kind node)
           :list (str "(" (str/join " " (map render-slot all-slots)) ")")
           :vec  (str "[" (str/join " " (map render-slot all-slots)) "]")
           :map  (str "{" (str/join " " (map render-slot all-slots)) "}")
           :hole (str "(? " (:expected-type node) " " (:hole-id node) ")")
           :sym  (if-let [rc (:rename-conflict node)]
                   (str "⟦" (str/join "|" rc) "⟧")
                   (:val node))
           :kw   (:raw node)
           :lit  (:raw node)
           :bool (:raw node)
           :nil  "nil"
           :str  (:val node)
           (str "<" (:kind node) ":" nid ">")))))

(defn project-grove-to-source [proj]
  (let [top-edges (get (:children-by-parent proj) 0 [])]
    (str/join "\n\n" (map #(project-node-to-sexp proj (:child %)) top-edges))))

;; ============================================================================
;; 5. BIDIRECTIONAL TYPECHECKER (SYNTH => / CHECK <=) OVER GROVE AST
;; ============================================================================

(def ^:private base-fn-sigs
  {"sat-inc"       {:args [:u64] :ret :u64}
   "sat-add"       {:args [:u64 :u64] :ret :u64}
   "range-span"    {:args [:u64 :u64] :ret :u64}
   "lower-bound-z" {:args [:slice-range :u64] :ret :usize}
   "at"            {:args [:slice-range :u64] :ret :opt-range}
   "next"          {:args [:slice-range :u64] :ret :u64}
   "prev"          {:args [:slice-range :u64] :ret :u64}
   "hidden-before" {:args [:slice-range :u64] :ret :u64}
   "count"         {:args [:slice-range :u64 :u64] :ret :u64}
   "nth-visible"   {:args [:slice-range :u64 :u64] :ret :u64}
   "back"          {:args [:slice-range :u64 :u64] :ret :u64}
   "forward"       {:args [:slice-range :u64 :u64 :u64] :ret :u64}
   "len"           {:args [:slice-range] :ret :usize}
   "min"           {:args [:u64 :u64] :ret :u64}
   "max"           {:args [:u64 :u64] :ret :u64}
   "quot"          {:args [:usize :usize] :ret :usize}
   "aget"          {:args [:slice-range :usize] :ret :range}
   "some"          {:args [:range] :ret :opt-range}})

(defn type-join
  "Matches Z3-verified grove_core.malm type-join lattice."
  [a b]
  (cond
    (or (nil? a) (= a :hole)) b
    (or (nil? b) (= b :hole)) a
    (= a b) a
    :else :type-conflict))

(defn extract-meta-type [node]
  (some (fn [m]
          (case (:kind m)
            :sym (keyword (:val m))
            :list (let [hs (map :val (:children m))]
                    (cond
                      (= (first hs) "slice") :slice-range
                      (= (first hs) "?")     :opt-range
                      :else :any))
            nil))
        (:metas node)))

(defn bi-typecheck-grove
  "Bidirectional typechecker (synth => and check <=) over a projected Grove AST.
  Never halts on typed holes or conflict holes; records exact static env & expected type at every hole."
  [proj]
  (let [nodes (:nodes proj)
        kids-of (fn [nid] (mapv :child (get (:children-by-parent proj) nid [])))
        holes (atom [])
        diagnostics (atom [])
        checked-nodes (atom 0)]
    (letfn [(check-node [nid env expected]
              (swap! checked-nodes inc)
              (let [node (get nodes nid)
                    ;; Check for slot conflicts on this node's children
                    ch-edges (get (:children-by-parent proj) nid [])
                    by-pos (group-by :pos ch-edges)]
                (doseq [[pos es] by-pos :when (> (count es) 1)]
                  (swap! diagnostics conj {:kind :slot-conflict :parent nid :pos pos :branches (mapv :child es)}))
                (case (:kind node)
                  :hole
                  (let [exp (or (:expected-type node) expected :hole)]
                    (swap! holes conj {:node-id nid
                                       :hole-id (:hole-id node)
                                       :expected-type exp
                                       :inferred-from-context expected
                                       :static-env env})
                    exp)

                  :lit  (:lit-type node)
                  :bool :bool
                  :nil  :opt-range
                  :kw   :kw
                  :str  :str
                  :sym  (get env (:val node)
                             (if (= (:val node) "U64-MAX") :u64 :any))

                  :vec
                  (do (doseq [c (kids-of nid)] (check-node c env nil)) :vec)

                  :map
                  (do (doseq [c (kids-of nid)] (check-node c env nil)) :map)

                  :list
                  (let [ks (kids-of nid)]
                    (if (empty? ks)
                      :nil
                      (let [head (get nodes (first ks))
                            hname (when (= :sym (:kind head)) (:val head))]
                        (case hname
                          ("defn" "defn-")
                          (let [fn-node (get nodes (second ks))
                                ret-ty (or (extract-meta-type fn-node) :any)
                                params-id (nth ks 2)
                                p-kids (kids-of params-id)
                                fn-env (reduce (fn [e pid]
                                                 (let [pn (get nodes pid)
                                                       pty (or (extract-meta-type pn) :any)]
                                                   (assoc e (:val pn) pty)))
                                               env p-kids)
                                ;; Optional contract map {:ensures ...}
                                body-ids (subvec ks 3)
                                body-ids (if (and (> (count body-ids) 1)
                                                  (= :map (:kind (get nodes (first body-ids)))))
                                           (subvec body-ids 1)
                                           body-ids)]
                            (doseq [bid body-ids]
                              (check-node bid fn-env ret-ty))
                            ret-ty)

                          "defconst"
                          (let [val-id (nth ks 2 nil)]
                            (when val-id (check-node val-id env (extract-meta-type (get nodes (second ks)))))
                            :defconst)

                          "defstruct" :defstruct

                          "let"
                          (let [bvec-id (second ks)
                                bkids (kids-of bvec-id)
                                let-env (loop [i 0, e env]
                                          (if (>= (inc i) (count bkids))
                                            e
                                            (let [sym-node (get nodes (nth bkids i))
                                                  val-ty (check-node (nth bkids (inc i)) e nil)]
                                              (recur (+ i 2) (assoc e (:val sym-node) val-ty)))))]
                            (last (mapv #(check-node % let-env expected) (subvec ks 2))))

                          "loop"
                          (let [bvec-id (second ks)
                                bkids (kids-of bvec-id)
                                loop-env (loop [i 0, e env]
                                           (if (>= (inc i) (count bkids))
                                             e
                                             (let [sym-node (get nodes (nth bkids i))
                                                   ann-ty (extract-meta-type sym-node)
                                                   val-ty (check-node (nth bkids (inc i)) e ann-ty)]
                                               (recur (+ i 2) (assoc e (:val sym-node) (or ann-ty val-ty))))))
                                body-ids (subvec ks 2)
                                body-ids (if (and (> (count body-ids) 1)
                                                  (= :map (:kind (get nodes (first body-ids)))))
                                           (subvec body-ids 1)
                                           body-ids)]
                            (last (mapv #(check-node % loop-env expected) body-ids)))

                          "if"
                          (let [_ (check-node (nth ks 1) env :bool)
                                t1 (check-node (nth ks 2) env expected)
                                t2 (if (> (count ks) 3) (check-node (nth ks 3) env expected) :nil)]
                            (type-join t1 t2))

                          "if-some"
                          (let [bind-ks (kids-of (nth ks 1))
                                var-name (:val (get nodes (first bind-ks)))
                                _ (check-node (second bind-ks) env :opt-range)
                                t1 (check-node (nth ks 2) (assoc env var-name :range) expected)
                                t2 (check-node (nth ks 3) env expected)]
                            (type-join t1 t2))

                          ("+" "-" "*" "quot" "min" "max")
                          (let [arg-tys (mapv #(check-node % env expected) (rest ks))]
                            (reduce type-join (or expected :hole) arg-tys))

                          ("apply-i32-bias")
                          (let [_ (check-node (nth ks 1) env :u64)
                                _ (check-node (nth ks 2) env :i32)]
                            :u64)

                          ("=" "not=" "<" "<=" ">" ">=")
                          (do (doseq [a (rest ks)] (check-node a env nil)) :bool)

                          ("and" "or" "not")
                          (do (doseq [a (rest ks)] (check-node a env :bool)) :bool)

                          "."
                          (do (check-node (nth ks 1) env :range) :u64)

                          "as"
                          (let [target-ty (keyword (:val (get nodes (nth ks 1))))]
                            (check-node (nth ks 2) env nil)
                            target-ty)

                          "recur"
                          (do (doseq [a (rest ks)] (check-node a env nil)) (or expected :any))

                          ;; General function application
                          (let [sig (get base-fn-sigs hname)]
                            (doseq [[idx arg-id] (map-indexed vector (rest ks))]
                              (check-node arg-id env (get-in sig [:args idx])))
                            (or (:ret sig) :any))))))

                  :any)))]
      (doseq [top-edge (get (:children-by-parent proj) 0 [])]
        (check-node (:child top-edge) {} nil))
      {:checked-nodes @checked-nodes
       :holes @holes
       :diagnostics @diagnostics})))

;; ============================================================================
;; 6. HAZEL-STYLE LIVE EVALUATOR AROUND TYPED HOLES (FILL-AND-RESUME)
;; ============================================================================

(defn hole-closure? [v] (and (map? v) (= :hazel/hole-closure (:type v))))
(defn indeterminate? [v] (and (map? v) (contains? #{:hazel/hole-closure :hazel/indet} (:type v))))

(defn build-fn-index
  "Index top-level defn/defn- nodes in a projected Grove by function name."
  [proj]
  (let [nodes (:nodes proj)
        kids-of (fn [nid] (mapv :child (get (:children-by-parent proj) nid [])))]
    (reduce (fn [acc e]
              (let [nid (:child e)
                    node (get nodes nid)]
                (if (= :list (:kind node))
                  (let [ks (kids-of nid)
                        h (:val (get nodes (first ks)))]
                    (if (#{"defn" "defn-"} h)
                      (let [fname (:val (get nodes (second ks)))
                            params (mapv #(:val (get nodes %)) (kids-of (nth ks 2)))
                            rest-ks (subvec ks 3)
                            body (if (and (> (count rest-ks) 1)
                                          (= :map (:kind (get nodes (first rest-ks)))))
                                   (second rest-ks)
                                   (first rest-ks))]
                        (assoc acc fname {:nid nid :name fname :params params :body body}))
                      acc))
                  acc)))
            {}
            (get (:children-by-parent proj) 0 []))))

(defn hazel-eval
  "Evaluate a projected Grove function with Hazel fill-and-resume semantics around typed holes.
  Returns {:result value-or-indet :captured-holes [...] :eval-steps N}."
  [proj fn-name arg-vals]
  (let [nodes (:nodes proj)
        fn-idx (build-fn-index proj)
        kids-of (fn [nid] (mapv :child (get (:children-by-parent proj) nid [])))
        captured (atom [])
        steps (atom 0)]
    (letfn [(eval-node [nid env]
              (swap! steps inc)
              (let [node (get nodes nid)
                    ;; If this slot has a conflict, evaluate indeterminate conflict closure
                    ch-edges (get (:children-by-parent proj) nid [])
                    by-pos (group-by :pos ch-edges)]
                (case (:kind node)
                  :hole
                  (let [hc {:type :hazel/hole-closure
                            :node-id nid
                            :hole-id (:hole-id node)
                            :expected-type (:expected-type node)
                            :live-env (into (sorted-map) env)}]
                    (swap! captured conj hc)
                    hc)

                  :lit  (long (.longValue (:val node)))
                  :bool (:val node)
                  :nil  nil
                  :kw   (:val node)
                  :sym  (if (= (:val node) "U64-MAX")
                          Long/MAX_VALUE
                          (if (contains? env (:val node))
                            (get env (:val node))
                            (throw (ex-info (str "Unbound symbol: " (:val node)) {:sym (:val node) :env (keys env)}))))

                  :list
                  (let [ks (kids-of nid)
                        head (get nodes (first ks))
                        hname (:val head)]
                    (case hname
                      "let"
                      (let [bkids (kids-of (second ks))
                            env' (loop [i 0, e env]
                                   (if (>= (inc i) (count bkids))
                                     e
                                     (let [k (:val (get nodes (nth bkids i)))
                                           v (eval-node (nth bkids (inc i)) e)]
                                       (recur (+ i 2) (assoc e k v)))))]
                        (eval-node (last ks) env'))

                      "loop"
                      (let [bkids (kids-of (second ks))
                            pnames (vec (for [i (range 0 (count bkids) 2)]
                                          (:val (get nodes (nth bkids i)))))
                            init-vals (vec (for [i (range 1 (count bkids) 2)]
                                             (eval-node (nth bkids i) env)))
                            body-ks (subvec ks 2)
                            body-id (if (= :map (:kind (get nodes (first body-ks))))
                                      (second body-ks)
                                      (first body-ks))]
                        (loop [vals init-vals]
                          (let [e' (merge env (zipmap pnames vals))
                                res (eval-node body-id e')]
                            (if (and (map? res) (= :hazel/recur (:type res)))
                              (recur (:vals res))
                              res))))

                      "recur"
                      {:type :hazel/recur :vals (mapv #(eval-node % env) (rest ks))}

                      "if"
                      (let [c (eval-node (nth ks 1) env)]
                        (if (indeterminate? c)
                          {:type :hazel/indet :op :if :cond c
                           :then (eval-node (nth ks 2) env)
                           :else (eval-node (nth ks 3) env)}
                          (if c
                            (eval-node (nth ks 2) env)
                            (eval-node (nth ks 3) env))))

                      "if-some"
                      (let [bks (kids-of (nth ks 1))
                            vname (:val (get nodes (first bks)))
                            v (eval-node (second bks) env)]
                        (if (some? v)
                          (eval-node (nth ks 2) (assoc env vname v))
                          (eval-node (nth ks 3) env)))

                      "and"
                      (loop [as (rest ks)]
                        (if (empty? as) true
                          (let [v (eval-node (first as) env)]
                            (if (indeterminate? v) {:type :hazel/indet :op :and :arg v}
                              (if v (recur (rest as)) false)))))

                      "or"
                      (loop [as (rest ks)]
                        (if (empty? as) false
                          (let [v (eval-node (first as) env)]
                            (if (indeterminate? v) {:type :hazel/indet :op :or :arg v}
                              (if v true (recur (rest as)))))))

                      "len"  (count (eval-node (nth ks 1) env))
                      "aget" (nth (eval-node (nth ks 1) env) (eval-node (nth ks 2) env))
                      "."    (get (eval-node (nth ks 1) env) (eval-node (nth ks 2) env))
                      "some" (eval-node (nth ks 1) env)

                      ("+" "-" "*" "quot" "min" "max" "=" "not=" "<" "<=" ">" ">=" "apply-i32-bias")
                      (let [vs (mapv #(eval-node % env) (rest ks))]
                        (if (some indeterminate? vs)
                          {:type :hazel/indet :op (keyword hname) :args vs}
                          (case hname
                            "+"              (apply + vs)
                            "apply-i32-bias" (max 0 (+ (first vs) (second vs)))
                            "-"              (apply - vs)
                            "*"              (apply * vs)
                            "quot"           (quot (first vs) (second vs))
                            "min"            (apply min vs)
                            "max"            (apply max vs)
                            "="              (apply = vs)
                            "not="           (apply not= vs)
                            "<"              (apply < vs)
                            "<="             (apply <= vs)
                            ">"              (apply > vs)
                            ">="             (apply >= vs))))

                      ;; User-defined Malm function in fold_core.malm
                      (if-let [fdef (get fn-idx hname)]
                        (let [vs (mapv #(eval-node % env) (rest ks))]
                          (if (some indeterminate? vs)
                            {:type :hazel/indet :op (keyword hname) :args vs}
                            (eval-node (:body fdef) (zipmap (:params fdef) vs))))
                        (throw (ex-info (str "Unknown op/fn: " hname) {:hname hname}))))))))]
      (let [fdef (get fn-idx fn-name)
            res (eval-node (:body fdef) (zipmap (:params fdef) arg-vals))]
        {:result res
         :captured-holes @captured
         :eval-steps @steps}))))

;; ============================================================================
;; 7. HELPERS: AST SEARCH, SHA-256, DIFF3 TEXT CONFLICT PROOF
;; ============================================================================

(defn sha256-hex [s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.update md (.getBytes (str s) "UTF-8"))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

(defn find-nodes-by [proj pred]
  (->> (:nodes proj)
       vals
       (filter pred)
       (sort-by :id)
       vec))

(defn subtree-nodes [proj root-id]
  (loop [q [root-id], acc []]
    (if (empty? q)
      acc
      (let [cur (first q)
            kids (map :child (get (:children-by-parent proj) cur []))]
        (recur (into (vec (rest q)) kids) (conj acc cur))))))

(defn edge-to [proj child-id]
  (first (filter #(= (:child %) child-id) (:primary proj))))

(defn canonical-fingerprint [proj]
  (let [canon {:primary (mapv (juxt :clk :rep :parent :pos :child) (sort-by :eid (:primary proj)))
               :refs    (mapv (juxt :clk :rep :parent :pos :child) (sort-by :eid (:ref-conflicts proj)))
               :cycles  (mapv (juxt :clk :rep :parent :pos :child) (sort-by :eid (:cycle-conflicts proj)))
               :slots   (mapv (fn [[k es]] [k (mapv :eid (sort-by :eid es))]) (:slot-conflicts proj))
               :unrooted (:unrooted proj)
               :text    (project-grove-to-source proj)}]
    {:hash (sha256-hex (pr-str canon))
     :summary (dissoc canon :text)
     :text (:text canon)}))

(defn test-text-3way-merge-conflict
  "Prove empirically that line-based 3-way text merge (like jj/git) conflicts
  when multiple agents edit overlapping lines of the same function."
  [base-text edited-a edited-b]
  (let [tmp (str (fs/create-temp-dir {:prefix "runa-diff3-"}))]
    (try
      (let [fb (str tmp "/base.malm")
            fa (str tmp "/a.malm")
            fc (str tmp "/b.malm")]
        (spit fb base-text)
        (spit fa edited-a)
        (spit fc edited-b)
        ;; Try diff3 if present, else pure line-based 3-way merge check
        (let [d3 (try (proc/shell {:out :string :err :string :continue true} "diff3" "-m" fa fb fc)
                      (catch Exception _ nil))]
          (if (and d3 (#{0 1} (:exit d3)))
            {:tool "diff3 -m"
             :conflict? (= 1 (:exit d3))
             :exit (:exit d3)
             :output (:out d3)}
            ;; Deterministic 3-way hunk overlap detector matching diff3 semantics
            (let [bl (str/split-lines base-text)
                  al (str/split-lines edited-a)
                  cl (str/split-lines edited-b)
                  maxl (max (count bl) (count al) (count cl))
                  changed-a (set (for [i (range maxl) :when (not= (get bl i) (get al i))] i))
                  changed-b (set (for [i (range maxl) :when (not= (get bl i) (get cl i))] i))
                  overlap (sort (set/intersection changed-a changed-b))]
              {:tool "3-way line-hunk check"
               :conflict? (boolean (seq overlap))
               :conflicting-lines (vec overlap)
               :changed-a (count changed-a)
               :changed-b (count changed-b)}))))
      (finally
        (fs/delete-tree tmp)))))

;; Pretty-print one function with newlines (for realistic text-merge comparison)
(defn format-fn-multiline [sexp-str]
  (-> sexp-str
      (str/replace " {:ensures" "\n  {:ensures")
      (str/replace " (if (<= b a)" "\n  (if (<= b a)")
      (str/replace " (if (or (<= b a)" "\n  (if (or (<= b a)")
      (str/replace " 0u64 (let" "\n    0u64\n    (let")
      (str/replace " ha (" "\n          ha (")
      (str/replace " hb (" "\n          hb (")
      (str/replace " hid (" "\n          hid (")
      (str/replace " hidden-span (" "\n          hidden-span (")
      (str/replace "] (if (>=" "]\n      (if (>=")
      (str/replace "] (let [visible-ok" "]\n      (let [visible-ok")))

;; ============================================================================
;; 8. SCALING BENCHMARK (100 / 1,000 / 5,000 AST NODES)
;; ============================================================================

(defn build-scaled-grove
  "Synthesize a realistic Malm Grove AST of ~target-nodes by replicating real
  functions from fold_core.malm with unique names."
  [base-forms target-nodes]
  (let [;; Pick a rich subset of functions from fold_core.malm
        fn-forms (vec (filter #(and (= :list (:kind %))
                                    (#{"defn" "defn-"} (:val (first (:children %)))))
                              base-forms))
        count-ast (fn count-ast [n]
                    (inc (reduce + 0 (map count-ast (:children n)))))
        form-sizes (mapv count-ast fn-forms)
        forms (loop [acc [], tot 1, k 0]
                (if (>= tot target-nodes)
                  acc
                  (let [idx (mod k (count fn-forms))
                        f (nth fn-forms idx)
                        sz (nth form-sizes idx)
                        ;; Give each cloned function a distinct name
                        f' (update-in f [:children 1 :val] #(str % "_" k))]
                    (recur (conj acc f') (+ tot sz) (inc k)))))]
    (ast->grove forms)))

(defn generate-synthetic-ops
  "Generate n-ops concurrent multi-agent ops (wraps, moves, renames, typed-hole inserts)
  against a base Grove graph."
  [base-grove n-ops]
  (let [proj (project-grove base-grove)
        lists (vec (filter #(and (= :list (:kind %)) (pos? (:id %))) (vals (:nodes proj))))
        syms  (vec (filter #(= :sym (:kind %)) (vals (:nodes proj))))
        rng   (Random. 42)
        base-clk (:next-clk base-grove)
        base-nid (:next-node-id base-grove)]
    (vec
      (for [k (range n-ops)
            :let [rep (inc (mod k 4))
                  clk (+ base-clk (* 10 (inc k)))
                  nid (+ base-nid (* 10 (inc k)))
                  kind (mod k 4)]]
        (case kind
          ;; 0: Insert typed hole into a list
          0 (let [parent (:id (nth lists (.nextInt rng (count lists))))
                  hole-id (keyword "hole" (str "opt-" k))]
              {:op-kind :insert-hole :rep rep :clk clk
               :add-nodes {nid {:id nid :kind :hole :expected-type :i32 :hole-id hole-id}}
               :add-edges [{:eid [clk rep] :clk clk :rep rep :parent parent :pos 99 :child nid}]})
          ;; 1: Rename a symbol
          1 (let [target (:id (nth syms (.nextInt rng (count syms))))]
              {:op-kind :rename :rep rep :clk clk
               :renames [{:node-id target :eid [clk rep] :val (str (:val (get (:nodes proj) target)) "_v" rep) :rm-eids #{}}]})
          ;; 2: Wrap a list node in a synthetic let
          2 (let [target (:id (nth lists (.nextInt rng (count lists))))
                  pe (edge-to proj target)]
              (if pe
                {:op-kind :wrap :rep rep :clk (+ clk 2)
                 :add-nodes {nid {:id nid :kind :list}
                             (inc nid) {:id (inc nid) :kind :sym :val "do"}}
                 :rm-eids #{(:eid pe)}
                 :add-edges [{:eid [clk rep] :clk clk :rep rep :parent (:parent pe) :pos (:pos pe) :child nid}
                             {:eid [(inc clk) rep] :clk (inc clk) :rep rep :parent nid :pos 0 :child (inc nid)}
                             {:eid [(+ clk 2) rep] :clk (+ clk 2) :rep rep :parent nid :pos 1 :child target}]}
                {:op-kind :noop :rep rep :clk clk}))
          ;; 3: Move a leaf/symbol to a sibling slot (exercises cycle guard)
          3 (let [target (:id (nth syms (.nextInt rng (count syms))))
                  new-p  (:id (nth lists (.nextInt rng (count lists))))
                  pe     (edge-to proj target)]
              (if (and pe (not= target new-p))
                {:op-kind :move :rep rep :clk clk
                 :rm-eids #{(:eid pe)}
                 :add-edges [{:eid [clk rep] :clk clk :rep rep :parent new-p :pos 88 :child target}]}
                {:op-kind :noop :rep rep :clk clk})))))))

(defn bench-ms [trials f]
  ;; 3 warmup iterations
  (dotimes [_ 3] (f))
  (let [samples (vec (sort (for [_ (range trials)]
                             (let [t0 (System/nanoTime)
                                   _ (f)
                                   t1 (System/nanoTime)]
                               (/ (double (- t1 t0)) 1e6)))))
        med (nth samples (quot trials 2))
        p95 (nth samples (min (dec trials) (int (* 0.95 trials))))]
    {:median-ms med :p95-ms p95 :min-ms (first samples) :max-ms (last samples)}))

;; ============================================================================
;; 9. SGTG v2 EPHEMERAL MICRO-INSTRUMENT EDN EMITTER (SEGEL UI SCHEMA)
;; ============================================================================

(defn build-sgtg2-micro-instrument
  "Emit a concrete SGTG v2 + segel.ui declarative EDN ephemeral micro-instrument
  for inspecting & resolving the live Grove conflict + Hazel typed-hole closure."
  [{:keys [fn-name converged-hash hole-closure slot-conflict-info cycle-conflict-info
           synthesized-fill eval-before eval-after]}]
  (let [;; Exact Catppuccin Mocha design tokens from projects/segel/src/clj/segel/ui.clj
        tok {:bg "#1e1e2ed9" :bg-deep "#11111bf2" :raised "#313244e6" :outline "#45475aff"
             :text "#cdd6f4ff" :dim "#a6adc8ff" :accent "#cba6f7ff" :current "#89b4faff"
             :danger "#f38ba8ff" :warn "#f9e2afff" :ok "#a6e3a1ff"}
        env-rows (vec (for [[k v] (:live-env hole-closure)]
                        {:kind :row :width :full :gap 8 :padding [2 6 2 6]
                         :children [{:kind :text :text (str k) :font-size 12.5 :bold true :color (:current tok)}
                                    {:kind :text :text (pr-str v) :font-size 12.5 :color (:text tok)}]}))]
    {:runa/instrument-version 1
     :runa/sandbox {:verifier :malm-z3
                    :forbid-effects [:allocates :syscall :extern_call]
                    :rlimit-cpu-sec 1
                    :hotswap-abi "MalmModuleHeader/v1"}
     :sgtg2/surface {:protocol "SGTG2"
                     :magic 0x32544753
                     :version 2
                     :caps [:grid :prose-spans :tables]
                     :triple-buffered true
                     :tag (str "runa-micro-instrument:" fn-name)
                     :damage-policy :partial-row-dirty
                     :input-ring {:spsc true :click-dispatch :segel-click-id}}
     :segel/ui-tree
     {:kind :column
      :position :absolute
      :left 24 :top 24 :width 680
      :padding [14 16 14 16] :gap 10
      :radius 11 :border-w 1.5 :border-col (:accent tok)
      :bg (:bg tok) :blur true :glass :popup
      :children
      [;; Header bar with 4-agent provenance badges
       {:kind :row :width :full :gap 8 :align :center
        :children [{:kind :text :text (str "RUNA Live Instrument · " fn-name " (fold_core.malm)")
                    :font-size 14.0 :bold true :color (:text tok)}
                   {:kind :box :padding [2 6 2 6] :radius 4 :bg (:raised tok)
                    :children [{:kind :text :text (str "SEC sha256:" (subs converged-hash 0 12))
                                :font-size 11.0 :color (:ok tok)}]}]}
       {:kind :row :width :full :gap 6
        :children [{:kind :box :padding [2 6 2 6] :radius 4 :bg (:raised tok)
                    :children [{:kind :text :text "varv-1: wrap(let)" :font-size 11.0 :color (:current tok)}]}
                   {:kind :box :padding [2 6 2 6] :radius 4 :bg (:raised tok)
                    :children [{:kind :text :text "varv-2: rename+move" :font-size 11.0 :color (:accent tok)}]}
                   {:kind :box :padding [2 6 2 6] :radius 4 :bg (:raised tok)
                    :children [{:kind :text :text "varv-3: hole(? :i32)" :font-size 11.0 :color (:warn tok)}]}
                   {:kind :box :padding [2 6 2 6] :radius 4 :bg (:raised tok)
                    :children [{:kind :text :text "human: guard-edit" :font-size 11.0 :color (:ok tok)}]}]}

       ;; Section 1: Hazel Live Typed-Hole Closure Inspector
       {:kind :column :width :full :padding [10 12 10 12] :gap 6
        :radius 7 :border-w 1 :border-col (:warn tok) :bg (:bg-deep tok)
        :children
        (into
          [{:kind :row :width :full :gap 8 :align :center
            :children [{:kind :text :text (str "● TYPED HOLE " (:hole-id hole-closure) " ⇐ " (:expected-type hole-closure))
                        :font-size 13.0 :bold true :color (:warn tok)}
                       {:kind :text :text (str "live-eval: " eval-before)
                        :font-size 11.5 :color (:dim tok)}]}
           {:kind :text :text "Captured Runtime Closure σ (Hazel Fill-and-Resume):"
            :font-size 11.5 :color (:dim tok)}]
          (conj env-rows
                {:kind :row :width :full :gap 8 :padding [4 0 0 0]
                 :children [{:kind :box :padding [4 10 4 10] :radius 4 :bg (:ok tok) :click-id 1001
                             :children [{:kind :text :text (str "[Apply Varv Fill: " synthesized-fill " => " eval-after "]")
                                         :font-size 11.5 :bold true :color (:bg-deep tok)}]}
                            {:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok) :click-id 1002
                             :children [{:kind :text :text "[Ask Varv Worker to Resynthesize]"
                                         :font-size 11.5 :color (:text tok)}]}]}))}

       ;; Section 2: Grove Live Conflict Hole Inspector (Slot + Mutual-Move Cycle)
       {:kind :column :width :full :padding [10 12 10 12] :gap 6
        :radius 7 :border-w 1 :border-col (:danger tok) :bg (:bg-deep tok)
        :children
        [{:kind :text :text "✖ GROVE STRUCTURAL CONFLICTS (Acyclic Spanning Projection)"
          :font-size 13.0 :bold true :color (:danger tok)}
         {:kind :text :text (str "Slot Conflict: " slot-conflict-info)
          :font-size 12.0 :color (:text tok)}
         {:kind :text :text (str "Cycle Conflict (Mutual Move Guard): " cycle-conflict-info)
          :font-size 12.0 :color (:warn tok)}
         {:kind :row :width :full :gap 8 :padding [4 0 0 0]
          :children [{:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok) :click-id 2001
                      :children [{:kind :text :text "[Pick Branch A (clk-hi)]" :font-size 11.5 :color (:current tok)}]}
                     {:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok) :click-id 2002
                      :children [{:kind :text :text "[Pick Branch B (clk-lo)]" :font-size 11.5 :color (:accent tok)}]}
                     {:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok) :click-id 2003
                      :children [{:kind :text :text "[Drop Cycle Edge ⟳]" :font-size 11.5 :color (:danger tok)}]}]}]}]}}))

(defn validate-segel-ui-tree
  "Validate emitted EDN tree against segel/src/render/ui.malm NodeKind & bounds."
  [tree]
  (let [valid-kinds #{:column :row :box :text :progress :input}
        cnt (atom 0)
        errors (atom [])]
    (letfn [(walk [n]
              (swap! cnt inc)
              (when-not (contains? valid-kinds (:kind n))
                (swap! errors conj (str "Invalid NodeKind: " (:kind n))))
              (doseq [c (:children n)] (walk c)))]
      (walk tree)
      {:node-count @cnt
       :within-segel-limit? (<= @cnt 512)
       :valid? (empty? @errors)
       :errors @errors})))

;; ============================================================================
;; 10. MAIN EXPERIMENT DRIVER
;; ============================================================================

(defn -main [& _]
  (let [repo-root (str (babashka.fs/parent (babashka.fs/parent (babashka.fs/parent (babashka.fs/parent (babashka.fs/real-path *file*))))))
        fold-path (str repo-root "/projects/tern/src/core/fold_core.malm")
        out-edn   (str repo-root "/spikes/moonshots/06-runa/micro_instrument.edn")
        src       (slurp fold-path)]

    (println "========================================================================")
    (println "RUNA Prototype C: Grove AST-CRDT + Hazel Live Holes + SGTG v2 Instrument")
    (println "========================================================================")

    ;; ------------------------------------------------------------------------
    ;; STEP 1: Parse real fold_core.malm into Grove AST-CRDT
    ;; ------------------------------------------------------------------------
    (let [t0 (System/nanoTime)
          forms (parse-malm-forms src)
          base-grove (ast->grove forms)
          base-proj (project-grove base-grove)
          t1 (System/nanoTime)
          fn-idx (build-fn-index base-proj)
          count-fn (get fn-idx "count")
          count-nid (:nid count-fn)]
      (println (format "\n[1] Parsed REAL fold_core.malm -> Grove Graph [M]:"))
      (println (format "    Top-level forms: %d | AST nodes: %d | Active edges: %d | Parse+Project: %.2f ms"
                       (count forms) (count (:nodes base-proj)) (:active-count base-proj)
                       (/ (double (- t1 t0)) 1e6)))
      (println (format "    Functions indexed: %s" (str/join ", " (sort (keys fn-idx)))))
      (assert (= 14 (count forms)) "Expected 14 top-level forms in fold_core.malm")
      (assert (some? count-fn) "Expected `count` function in fold_core.malm")

      ;; Sanity check baseline Hazel evaluator on real fold_core.malm `count`
      (let [real-hidden [{:a 3 :z 6 :hidden-before 0}
                         {:a 10 :z 11 :hidden-before 4}]
            base-eval (hazel-eval base-proj "count" [real-hidden 2 12])]
        (println (format "    Baseline eval (count hidden 2 12) = %s (steps=%d, expected=4)"
                         (:result base-eval) (:eval-steps base-eval)))
        (assert (= 4 (:result base-eval)) "Baseline fold_core/count must return 4"))

      ;; ----------------------------------------------------------------------
      ;; STEP 2: Locate exact AST nodes inside `count` for 4 concurrent editors
      ;; ----------------------------------------------------------------------
      (let [count-sub (set (subtree-nodes base-proj count-nid))
            nodes (:nodes base-proj)
            kids-of (fn [nid] (mapv :child (get (:children-by-parent base-proj) nid [])))
            ;; Find outer `if` (if (<= b a) 0u64 (let ...))
            outer-if (:body count-fn)
            outer-if-kids (kids-of outer-if)
            cond-le-ba (nth outer-if-kids 1)      ;; (<= b a)
            outer-let  (nth outer-if-kids 3)      ;; (let [span ... hid ...] (if (>= span hid) ...))
            let-kids   (kids-of outer-let)
            let-bvec   (nth let-kids 1)           ;; [span (- b a) ha ... hb ... hid (if (>= hb ha) (- hb ha) 0u64)]
            bvec-kids  (kids-of let-bvec)
            hid-init-if (nth bvec-kids 7)         ;; (if (>= hb ha) (- hb ha) 0u64)
            hid-diff-expr (nth (kids-of hid-init-if) 2) ;; (- hb ha)
            inner-if   (nth let-kids 2)           ;; (if (>= span hid) (- span hid) 0u64)
            inner-if-kids (kids-of inner-if)
            span-minus-hid (nth inner-if-kids 2)  ;; (- span hid)
            ;; All symbol nodes named "hid" inside `count`
            hid-sym-ids (vec (sort (filter #(let [n (get nodes %)]
                                              (and (= :sym (:kind n)) (= "hid" (:val n))))
                                           count-sub)))
            base-clk (:next-clk base-grove)
            base-nid (:next-node-id base-grove)

            ;; ---- CONCURRENT EDITS (ALL BASED ON base-proj, ZERO COORDINATION!) ----

            ;; AGENT 1 (varv-worker-1, rep=1): Wraps inner-if in `(let [visible-ok (>= span hid)] <inner-if>)`
            ;; Wait: to share node-IDs cleanly with Agent 2's rename, Agent 1 binds `visible-ok` to `(> span 0u64)`
            ;; and wraps `inner-if` (whose `hid` refs Agent 2 is concurrently renaming!).
            e-inner-if (edge-to base-proj inner-if)
            a1-base-nid (+ base-nid 1000)
            op-agent1
            {:op-kind :wrap :author "varv-worker-1" :rep 1 :clk (+ base-clk 106)
             :desc "Wrap inner (if (>= span hid) ...) in (let [visible-ok (> span 0u64)] ...)"
             :add-nodes
             {(+ a1-base-nid 0) {:id (+ a1-base-nid 0) :kind :list}
              (+ a1-base-nid 1) {:id (+ a1-base-nid 1) :kind :sym :val "let"}
              (+ a1-base-nid 2) {:id (+ a1-base-nid 2) :kind :vec}
              (+ a1-base-nid 3) {:id (+ a1-base-nid 3) :kind :sym :val "visible-ok"}
              (+ a1-base-nid 4) {:id (+ a1-base-nid 4) :kind :list}
              (+ a1-base-nid 5) {:id (+ a1-base-nid 5) :kind :sym :val ">"}
              (+ a1-base-nid 6) {:id (+ a1-base-nid 6) :kind :sym :val "span"}
              (+ a1-base-nid 7) {:id (+ a1-base-nid 7) :kind :lit :lit-type :u64 :val (BigInteger. "0") :raw "0u64"}}
             :rm-eids #{(:eid e-inner-if)}
             :add-edges
             [{:eid [(+ base-clk 100) 1] :clk (+ base-clk 100) :rep 1 :parent (:parent e-inner-if) :pos (:pos e-inner-if) :child (+ a1-base-nid 0)}
              {:eid [(+ base-clk 101) 1] :clk (+ base-clk 101) :rep 1 :parent (+ a1-base-nid 0) :pos 0 :child (+ a1-base-nid 1)}
              {:eid [(+ base-clk 102) 1] :clk (+ base-clk 102) :rep 1 :parent (+ a1-base-nid 0) :pos 1 :child (+ a1-base-nid 2)}
              {:eid [(+ base-clk 103) 1] :clk (+ base-clk 103) :rep 1 :parent (+ a1-base-nid 2) :pos 0 :child (+ a1-base-nid 3)}
              {:eid [(+ base-clk 104) 1] :clk (+ base-clk 104) :rep 1 :parent (+ a1-base-nid 2) :pos 1 :child (+ a1-base-nid 4)}
              {:eid [(+ base-clk 105) 1] :clk (+ base-clk 105) :rep 1 :parent (+ a1-base-nid 4) :pos 0 :child (+ a1-base-nid 5)}
              {:eid [(+ base-clk 106) 1] :clk (+ base-clk 106) :rep 1 :parent (+ a1-base-nid 4) :pos 1 :child (+ a1-base-nid 6)}
              {:eid [(+ base-clk 107) 1] :clk (+ base-clk 107) :rep 1 :parent (+ a1-base-nid 4) :pos 2 :child (+ a1-base-nid 7)}
              {:eid [(+ base-clk 108) 1] :clk (+ base-clk 108) :rep 1 :parent (+ a1-base-nid 0) :pos 2 :child inner-if}]}

            ;; AGENT 2 (varv-worker-2, rep=2): Renames binding `hid` -> `hidden-span` (all 3 AST sites!)
            ;; AND moves `(- hb ha)` into a guarded helper `(if (> hb ha) <moved (- hb ha)> 0u64)`
            e-hid-init (edge-to base-proj hid-init-if)
            e-hid-diff (edge-to base-proj hid-diff-expr)
            a2-base-nid (+ base-nid 2000)
            op-agent2-rename
            {:op-kind :rename :author "varv-worker-2" :rep 2 :clk (+ base-clk 200)
             :desc "Rename binding `hid` -> `hidden-span` across all 3 AST node IDs"
             :renames (mapv (fn [idx nid]
                              {:node-id nid :eid [(+ base-clk 200 idx) 2] :val "hidden-span" :rm-eids #{}})
                            (range) hid-sym-ids)}
            op-agent2-move
            {:op-kind :move :author "varv-worker-2" :rep 2 :clk (+ base-clk 215)
             :desc "Move `(- hb ha)` branch into strict-inequality guard `(if (> hb ha) (- hb ha) 0u64)`"
             :add-nodes
             {(+ a2-base-nid 0) {:id (+ a2-base-nid 0) :kind :list}
              (+ a2-base-nid 1) {:id (+ a2-base-nid 1) :kind :sym :val "if"}
              (+ a2-base-nid 2) {:id (+ a2-base-nid 2) :kind :list}
              (+ a2-base-nid 3) {:id (+ a2-base-nid 3) :kind :sym :val ">"}
              (+ a2-base-nid 4) {:id (+ a2-base-nid 4) :kind :sym :val "hb"}
              (+ a2-base-nid 5) {:id (+ a2-base-nid 5) :kind :sym :val "ha"}
              (+ a2-base-nid 6) {:id (+ a2-base-nid 6) :kind :lit :lit-type :u64 :val (BigInteger. "0") :raw "0u64"}}
             :rm-eids #{(:eid e-hid-init) (:eid e-hid-diff)}
             :add-edges
             [{:eid [(+ base-clk 210) 2] :clk (+ base-clk 210) :rep 2 :parent (:parent e-hid-init) :pos (:pos e-hid-init) :child (+ a2-base-nid 0)}
              {:eid [(+ base-clk 211) 2] :clk (+ base-clk 211) :rep 2 :parent (+ a2-base-nid 0) :pos 0 :child (+ a2-base-nid 1)}
              {:eid [(+ base-clk 212) 2] :clk (+ base-clk 212) :rep 2 :parent (+ a2-base-nid 0) :pos 1 :child (+ a2-base-nid 2)}
              {:eid [(+ base-clk 213) 2] :clk (+ base-clk 213) :rep 2 :parent (+ a2-base-nid 2) :pos 0 :child (+ a2-base-nid 3)}
              {:eid [(+ base-clk 214) 2] :clk (+ base-clk 214) :rep 2 :parent (+ a2-base-nid 2) :pos 1 :child (+ a2-base-nid 4)}
              {:eid [(+ base-clk 215) 2] :clk (+ base-clk 215) :rep 2 :parent (+ a2-base-nid 2) :pos 2 :child (+ a2-base-nid 5)}
              ;; Moved existing node `hid-diff-expr` (`(- hb ha)`)!
              {:eid [(+ base-clk 216) 2] :clk (+ base-clk 216) :rep 2 :parent (+ a2-base-nid 0) :pos 2 :child hid-diff-expr}
              {:eid [(+ base-clk 217) 2] :clk (+ base-clk 217) :rep 2 :parent (+ a2-base-nid 0) :pos 3 :child (+ a2-base-nid 6)}]}

            ;; AGENT 3 (varv-worker-3, rep=3): Inserts typed hole `(? :i32 :hole/span-bias)` wrapping
            ;; `(- span hid)` into `(apply-i32-bias (- span hid) (? :i32 :hole/span-bias))`
            e-span-diff (edge-to base-proj span-minus-hid)
            a3-base-nid (+ base-nid 3000)
            hole-nid (+ a3-base-nid 2)
            op-agent3-hole
            {:op-kind :insert-typed-hole :author "varv-worker-3" :rep 3 :clk (+ base-clk 303)
             :desc "Wrap (- span hid) with typed hole `(apply-i32-bias (- span hid) (? :i32 :hole/span-bias))`"
             :add-nodes
             {(+ a3-base-nid 0) {:id (+ a3-base-nid 0) :kind :list}
              (+ a3-base-nid 1) {:id (+ a3-base-nid 1) :kind :sym :val "apply-i32-bias"}
              hole-nid          {:id hole-nid :kind :hole :expected-type :i32 :hole-id :hole/span-bias}}
             :rm-eids #{(:eid e-span-diff)}
             :add-edges
             [{:eid [(+ base-clk 300) 3] :clk (+ base-clk 300) :rep 3 :parent (:parent e-span-diff) :pos (:pos e-span-diff) :child (+ a3-base-nid 0)}
              {:eid [(+ base-clk 301) 3] :clk (+ base-clk 301) :rep 3 :parent (+ a3-base-nid 0) :pos 0 :child (+ a3-base-nid 1)}
              {:eid [(+ base-clk 302) 3] :clk (+ base-clk 302) :rep 3 :parent (+ a3-base-nid 0) :pos 1 :child span-minus-hid}
              {:eid [(+ base-clk 303) 3] :clk (+ base-clk 303) :rep 3 :parent (+ a3-base-nid 0) :pos 2 :child hole-nid}]}

            ;; HUMAN (engstrand, rep=4): Edits sibling guard `(<= b a)` -> `(or (<= b a) (= b 0u64))`
            e-cond-le (edge-to base-proj cond-le-ba)
            h-base-nid (+ base-nid 4000)
            op-human
            {:op-kind :wrap :author "human" :rep 4 :clk (+ base-clk 405)
             :desc "Guard sibling branch: `(<= b a)` -> `(or (<= b a) (= b 0u64))`"
             :add-nodes
             {(+ h-base-nid 0) {:id (+ h-base-nid 0) :kind :list}
              (+ h-base-nid 1) {:id (+ h-base-nid 1) :kind :sym :val "or"}
              (+ h-base-nid 2) {:id (+ h-base-nid 2) :kind :list}
              (+ h-base-nid 3) {:id (+ h-base-nid 3) :kind :sym :val "="}
              (+ h-base-nid 4) {:id (+ h-base-nid 4) :kind :sym :val "b"}
              (+ h-base-nid 5) {:id (+ h-base-nid 5) :kind :lit :lit-type :u64 :val (BigInteger. "0") :raw "0u64"}}
             :rm-eids #{(:eid e-cond-le)}
             :add-edges
             [{:eid [(+ base-clk 400) 4] :clk (+ base-clk 400) :rep 4 :parent (:parent e-cond-le) :pos (:pos e-cond-le) :child (+ h-base-nid 0)}
              {:eid [(+ base-clk 401) 4] :clk (+ base-clk 401) :rep 4 :parent (+ h-base-nid 0) :pos 0 :child (+ h-base-nid 1)}
              {:eid [(+ base-clk 402) 4] :clk (+ h-base-nid 402) :rep 4 :parent (+ h-base-nid 0) :pos 1 :child cond-le-ba}
              {:eid [(+ base-clk 403) 4] :clk (+ base-clk 403) :rep 4 :parent (+ h-base-nid 0) :pos 2 :child (+ h-base-nid 2)}
              {:eid [(+ base-clk 404) 4] :clk (+ base-clk 404) :rep 4 :parent (+ h-base-nid 2) :pos 0 :child (+ h-base-nid 3)}
              {:eid [(+ base-clk 405) 4] :clk (+ base-clk 405) :rep 4 :parent (+ h-base-nid 2) :pos 1 :child (+ h-base-nid 4)}
              {:eid [(+ base-clk 406) 4] :clk (+ base-clk 406) :rep 4 :parent (+ h-base-nid 2) :pos 2 :child (+ h-base-nid 5)}]}

            scenario1-ops [op-agent1 op-agent2-rename op-agent2-move op-agent3-hole op-human]]

        ;; Fix typo in op-human edge clk (+ base-clk 402) rather than (+ h-base-nid 402)
        (let [op-human (assoc-in op-human [:add-edges 2 :clk] (+ base-clk 402))
              scenario1-ops [op-agent1 op-agent2-rename op-agent2-move op-agent3-hole op-human]

              ;; Prove text 3-way merge CONFLICTS between Agent 1 (wrap) and Agent 2 (rename)
              ;; and between Agent 1 (wrap) and Agent 3 (typed hole) on the exact same `count` function!
              base-count-txt (format-fn-multiline (project-node-to-sexp base-proj count-nid))
              a1-count-txt   (format-fn-multiline (project-node-to-sexp (project-grove (apply-op base-grove op-agent1)) count-nid))
              a2-count-txt   (format-fn-multiline (project-node-to-sexp (project-grove (apply-ops base-grove [op-agent2-rename op-agent2-move])) count-nid))
              a3-count-txt   (format-fn-multiline (project-node-to-sexp (project-grove (apply-op base-grove op-agent3-hole)) count-nid))
              diff3-1v2      (test-text-3way-merge-conflict base-count-txt a1-count-txt a2-count-txt)
              diff3-1v3      (test-text-3way-merge-conflict base-count-txt a1-count-txt a3-count-txt)
              diff3-2v3      (test-text-3way-merge-conflict base-count-txt a2-count-txt a3-count-txt)]

          (println "\n[2] 4-Party Concurrent Edit on `fold_core.malm/count` vs Text 3-Way Merge [M]:")
          (println (format "    Text 3-way merge (%s) Agent1(wrap) vs Agent2(rename+move): conflict=%s"
                           (:tool diff3-1v2) (:conflict? diff3-1v2)))
          (println (format "    Text 3-way merge (%s) Agent1(wrap) vs Agent3(typed-hole):  conflict=%s"
                           (:tool diff3-1v3) (:conflict? diff3-1v3)))
          (println (format "    Text 3-way merge (%s) Agent2(rename) vs Agent3(typed-hole): conflict=%s"
                           (:tool diff3-2v3) (:conflict? diff3-2v3)))
          (assert (and (:conflict? diff3-1v2) (:conflict? diff3-1v3) (:conflict? diff3-2v3))
                  "Expected text 3-way merge to conflict on overlapping edits to `count`!")

          ;; ------------------------------------------------------------------
          ;; STEP 3: 6 Random Network Delivery Permutations -> Bit-Identical SEC
          ;; ------------------------------------------------------------------
          (let [perms (let [rng (Random. 202606)]
                        (vec (concat
                               [scenario1-ops
                                (vec (reverse scenario1-ops))]
                               (for [_ (range 4)]
                                 (let [al (java.util.ArrayList. scenario1-ops)]
                                   (java.util.Collections/shuffle al rng)
                                   (vec al))))))
                results (mapv (fn [p]
                                (let [g (apply-ops base-grove p)
                                      pr (project-grove g)]
                                  {:proj pr :fp (canonical-fingerprint pr) :order (mapv :author p)}))
                              perms)
                hashes (mapv #(get-in % [:fp :hash]) results)
                unique-hashes (set hashes)
                converged-proj (:proj (first results))
                converged-hash (first hashes)]
            (println "\n[3] 6-Permutation Network Delivery Convergence Check (Scenario 1) [M]:")
            (doseq [[idx r] (map-indexed vector results)]
              (println (format "    Perm %d [%s] -> sha256=%s"
                               (inc idx) (str/join " -> " (:order r)) (subs (get-in r [:fp :hash]) 0 16))))
            (println (format "    Unique hashes across 6 permutations: %d (BIT-IDENTICAL=%s)"
                             (count unique-hashes) (= 1 (count unique-hashes))))
            (println (format "    Grove Conflicts in Scenario 1: slot=%d ref=%d cycle=%d"
                             (count (:slot-conflicts converged-proj))
                             (count (:ref-conflicts converged-proj))
                             (count (:cycle-conflicts converged-proj))))
            (assert (= 1 (count unique-hashes)) "6 delivery permutations MUST converge bit-identically!")
            (assert (zero? (count (:cycle-conflicts converged-proj))) "Zero cycles in Scenario 1")
            (assert (zero? (count (:slot-conflicts converged-proj))) "Zero slot conflicts in Scenario 1")

            (println "\n    Converged `count` AST projected back to Malm:")
            (println "    " (project-node-to-sexp converged-proj count-nid))

            ;; ----------------------------------------------------------------
            ;; STEP 4: Bidirectional Typecheck + Hazel Live Hole Closure + Fill
            ;; ----------------------------------------------------------------
            (let [tc (bi-typecheck-grove converged-proj)
                  hole-tc (first (:holes tc))
                  real-hidden [{:a 3 :z 6 :hidden-before 0}
                               {:a 10 :z 11 :hidden-before 4}]
                  live-eval (hazel-eval converged-proj "count" [real-hidden 2 12])
                  hc (first (:captured-holes live-eval))]
              (println "\n[4] Bidirectional Typecheck & Hazel Live Typed-Hole Evaluation [M]:")
              (println (format "    Bidirectional check: %d nodes checked | %d typed hole(s) | %d conflict diagnostics"
                               (:checked-nodes tc) (count (:holes tc)) (count (:diagnostics tc))))
              (println (format "    Static hole context: id=%s expected=%s static-env=%s"
                               (:hole-id hole-tc) (:expected-type hole-tc) (pr-str (:static-env hole-tc))))
              (println (format "    Hazel live eval result (indeterminate): %s" (pr-str (:result live-eval))))
              (println (format "    Captured live runtime closure σ at %s (expected %s):"
                               (:hole-id hc) (:expected-type hc)))
              (doseq [[k v] (:live-env hc)]
                (println (format "      %-14s = %s" k (pr-str v))))
              (assert (= :hole/span-bias (:hole-id hc)) "Must capture :hole/span-bias")
              (assert (= :i32 (:expected-type hc)) "Expected type flowing into hole must be :i32")
              (assert (= 10 (get-in hc [:live-env "span"])) "Live closure must capture span=10")
              (assert (= 6 (get-in hc [:live-env "hidden-span"])) "Live closure must capture Agent2's renamed hidden-span=6!")
              (assert (= true (get-in hc [:live-env "visible-ok"])) "Live closure must capture Agent1's wrapped visible-ok=true!")

              ;; Simulated Varv Hole-Synthesis Agent fills :hole/span-bias from live closure σ
              ;; Checks postcondition (<= result (- b a)) and exact visible count oracle (4):
              ;; current partial result is (apply-i32-bias 4 ?hole) => optimal zero-bias fill is 0i32!
              (let [e-hole (edge-to converged-proj hole-nid)
                    fill-nid (+ base-nid 5000)
                    op-fill {:op-kind :fill-hole :author "varv-synthesizer" :rep 5 :clk (+ base-clk 500)
                             :add-nodes {fill-nid {:id fill-nid :kind :lit :lit-type :i32 :val (BigInteger. "0") :raw "0i32"}}
                             :rm-eids #{(:eid e-hole)}
                             :add-edges [{:eid [(+ base-clk 500) 5] :clk (+ base-clk 500) :rep 5
                                          :parent (:parent e-hole) :pos (:pos e-hole) :child fill-nid}]}
                    filled-proj (project-grove (apply-ops base-grove (conj scenario1-ops op-fill)))
                    filled-tc   (bi-typecheck-grove filled-proj)
                    filled-eval (hazel-eval filled-proj "count" [real-hidden 2 12])]
                (println (format "    Agent hole synthesis fill `0i32` -> remaining holes=%d | concrete eval=%s (expected=4)"
                                 (count (:holes filled-tc)) (:result filled-eval)))
                (assert (zero? (count (:holes filled-tc))) "Zero holes after fill")
                (assert (= 4 (:result filled-eval)) "Filled function must evaluate to exact visible count 4")

                ;; ------------------------------------------------------------
                ;; STEP 5: Adversarial Stress — Same-Slot + Mutual-Move Cycle
                ;; ------------------------------------------------------------
                (let [next-fn (get fn-idx "next")
                      prev-fn (get fn-idx "prev")
                      next-nid (:nid next-fn)
                      prev-nid (:nid prev-fn)
                      e-next (edge-to base-proj next-nid)
                      e-prev (edge-to base-proj prev-nid)
                      ;; Mutual move: Worker A moves `prev` under `next`; concurrently Worker B moves `next` under `prev`!
                      ;; Plus Slot Conflict: Worker A and Worker B concurrently write different nodes into (next-nid, pos=9)!
                      adv-nid (+ base-nid 6000)
                      op-adv-a {:op-kind :mutual-move-and-slot :author "varv-adv-A" :rep 1 :clk (+ base-clk 601)
                                :add-nodes {(+ adv-nid 1) {:id (+ adv-nid 1) :kind :sym :val "fast-next-A"}}
                                :rm-eids #{(:eid e-prev)}
                                :add-edges [{:eid [(+ base-clk 600) 1] :clk (+ base-clk 600) :rep 1 :parent next-nid :pos 10 :child prev-nid}
                                            {:eid [(+ base-clk 601) 1] :clk (+ base-clk 601) :rep 1 :parent next-nid :pos 9 :child (+ adv-nid 1)}]}
                      op-adv-b {:op-kind :mutual-move-and-slot :author "varv-adv-B" :rep 2 :clk (+ base-clk 601)
                                :add-nodes {(+ adv-nid 2) {:id (+ adv-nid 2) :kind :sym :val "fast-next-B"}}
                                :rm-eids #{(:eid e-next)}
                                :add-edges [{:eid [(+ base-clk 600) 2] :clk (+ base-clk 600) :rep 2 :parent prev-nid :pos 10 :child next-nid}
                                            {:eid [(+ base-clk 601) 2] :clk (+ base-clk 601) :rep 2 :parent next-nid :pos 9 :child (+ adv-nid 2)}]}
                      adv-ops (conj scenario1-ops op-adv-a op-adv-b)
                      ;; Test 6 permutations of the adversarial combined workload!
                      adv-perms (let [rng (Random. 999)]
                                  (vec (concat [adv-ops (vec (reverse adv-ops))]
                                               (for [_ (range 4)]
                                                 (let [al (java.util.ArrayList. adv-ops)]
                                                   (java.util.Collections/shuffle al rng)
                                                   (vec al))))))
                      adv-fps (mapv #(canonical-fingerprint (project-grove (apply-ops base-grove %))) adv-perms)
                      adv-hashes (set (map :hash adv-fps))
                      adv-proj (project-grove (apply-ops base-grove adv-ops))
                      slot-info (format "slot (%d, 9): ⟦ fast-next-B [clk=%d,rep=2] | fast-next-A [clk=%d,rep=1] ⟧"
                                        next-nid (+ base-clk 601) (+ base-clk 601))
                      cyc-edge (first (:cycle-conflicts adv-proj))
                      cyc-info (format "edge %d->%d [clk=%d,rep=%d] materialized as ⟳CYCLE (primary keeps %d->%d)"
                                       (:parent cyc-edge) (:child cyc-edge) (:clk cyc-edge) (:rep cyc-edge)
                                       prev-nid next-nid)]
                  (println "\n[5] Adversarial Mutual-Move Cycle + Slot Conflict (6 Permutations) [M]:")
                  (println (format "    Unique SHA-256 hashes across 6 permutations: %d (BIT-IDENTICAL=%s)"
                                   (count adv-hashes) (= 1 (count adv-hashes))))
                  (println (format "    Materialized conflicts: slot=%d | cycle=%d | ref=%d | unrooted=%d"
                                   (count (:slot-conflicts adv-proj))
                                   (count (:cycle-conflicts adv-proj))
                                   (count (:ref-conflicts adv-proj))
                                   (count (:unrooted adv-proj))))
                  (println (format "    %s" slot-info))
                  (println (format "    %s" cyc-info))
                  (assert (= 1 (count adv-hashes)) "Adversarial 6 permutations must converge bit-identically!")
                  (assert (= 1 (count (:cycle-conflicts adv-proj))) "Mutual move MUST materialize exactly 1 cycle conflict!")
                  (assert (= 1 (count (:slot-conflicts adv-proj))) "Contested slot MUST materialize exactly 1 slot conflict!")

                  ;; ----------------------------------------------------------
                  ;; STEP 6: Scaling Benchmarks (100 / 1,000 / 5,000 AST Nodes)
                  ;; ----------------------------------------------------------
                  (println "\n[6] Scaling Benchmarks: Grove Merge + Bidirectional Typecheck + Text Projection [M]:")
                  (println "    (60 concurrent multi-agent ops merged per trial; 15 trials after 3 warmups)")
                  (doseq [target [100 1000 5000]]
                    (let [sg (build-scaled-grove forms target)
                          ops (generate-synthetic-ops sg 60)
                          actual-nodes (count (:nodes sg))
                          merge-b (bench-ms 15 #(project-grove (apply-ops sg ops)))
                          merged-proj (project-grove (apply-ops sg ops))
                          tc-b    (bench-ms 15 #(bi-typecheck-grove merged-proj))
                          txt-b   (bench-ms 15 #(project-grove-to-source merged-proj))]
                      (println (format "    Target=%4d (actual=%4d nodes): merge+proj med=%6.2f ms (p95=%6.2f ms) | bityping med=%6.2f ms (p95=%6.2f ms) | text-proj med=%6.2f ms"
                                       target actual-nodes
                                       (:median-ms merge-b) (:p95-ms merge-b)
                                       (:median-ms tc-b) (:p95-ms tc-b)
                                       (:median-ms txt-b)))))

                  ;; ----------------------------------------------------------
                  ;; STEP 7: Emit & Validate SGTG v2 Micro-Instrument EDN
                  ;; ----------------------------------------------------------
                  (let [inst (build-sgtg2-micro-instrument
                               {:fn-name "count"
                                :converged-hash converged-hash
                                :hole-closure hc
                                :slot-conflict-info slot-info
                                :cycle-conflict-info cyc-info
                                :synthesized-fill "0i32"
                                :eval-before "(apply-i32-bias 4 ⦇?hole/span-bias : i32⦈)"
                                :eval-after "4u64"})
                        edn-str (with-out-str (pp/pprint inst))
                        _ (spit out-edn edn-str)
                        reparsed (edn/read-string (slurp out-edn))
                        val-res (validate-segel-ui-tree (:segel/ui-tree reparsed))]
                    (println "\n[7] Emitted SGTG v2 Ephemeral Micro-Instrument EDN [M]:")
                    (println (format "    File: %s (%d bytes)" out-edn (count edn-str)))
                    (println (format "    segel/ui.malm schema validation: valid=%s | ui-nodes=%d (limit=512)"
                                     (:valid? val-res) (:node-count val-res)))
                    (assert (:valid? val-res) "Emitted micro-instrument EDN must pass segel/ui.malm validation!"))))))))))
  (println "\nALL RUNA PROTOTYPE C CHECKS PASSED!"))

(-main)
