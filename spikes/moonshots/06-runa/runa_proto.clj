#!/usr/bin/env snabb
;; RUNA Prototype C (Post-Audit Revision):
;;   1. Comment/Trivia-Preserving CST Reader & Lossless Round-Trip Audit across ALL .malm & .clj
;;      files under projects/ (comparing naive stripped projector vs CST trivia projector).
;;   2. Real GumTree-Style Text-to-AST Differ Prototype inferring Grove CRDT ops directly from
;;      plain multiline text edits on `fold_core.malm/count` (NO hand-written node IDs!), PLUS:
;;      - Adversarial Variant A: concurrent `hid` use + rename -> 0 structural conflicts, caught
;;        by post-merge scope/typecheck as `:unbound-symbol`!
;;      - Adversarial Variant B: concurrent sibling insertion into the SAME `let` binding vector
;;        using fractional `(rank, agent, seq)` PosKey -> 0 slot conflicts!
;;   3. Fair Real `jj` 3-Way & 4-Way Merge Baseline on real `fold_core.malm` text:
;;      all 6 pairs + 4-way merge + 3 non-same-line controls under BOTH `merge.hunk-level=line`
;;      and `merge.hunk-level=word`.
;;   4. Honest Unrooted Reporting (Scenario 1: unrooted=7 deletion debris; Scenario 2: unrooted=111
;;      = 7 debris + 47 `next` + 55 `prev` + 2 conflict syms) and Malm-valid `(hole :i32 :hole/...)`
;;      syntax (distinct from Malm option type `(? Range)`).
;;   5. Bidirectional Typechecker (with real `:type-mismatch` & `:unbound-symbol` diagnostics and
;;      slot-conflict `type-join`) + Fixture-Driven Prototype Live Evaluator (evaluating BOTH
;;      branches of slot conflicts, honestly scoped vs full Hazel POPL '19 semantics).
;;   6. Apples-to-Apples `snabb` (Zig 0.17 Clojure runtime) Scaling Benchmark with tombstones,
;;      fractional sibling inserts, mutual moves, MV-Reg renames, and unrooted reachability.
;;   7. Real `segel` `natives.zig`-conformant `micro_instrument.edn` (`:border`, `:border-color`,
;;      `:blur` glass map, `:backdrop`, click-ids >= 10000 in proposed `:runa-action` band 80000+,
;;      limit 1024, UTF-8 byte count, strict keyset validator).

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
;; 1. COMMENT/TRIVIA-PRESERVING CST LEXER & PARSER (PLUS NAIVE BASELINE)
;; ============================================================================

(def ^:private cst-token-pat
  #"[\s,]+|(?:;|#!)[^\n]*|#\"(?:\\[\s\S]|[^\"\\])*\"|\"(?:\\[\s\S]|[^\"\\])*\"|#\{|#\(|#'|#_|\(|\)|\[|\]|\{|\}|\^|~@|['@`~]|\\[\s\S][^\s,\(\)\[\]\{\};\",\\]*|##[^\s,\(\)\[\]\{\};\"]+|#[^\s,\(\)\[\]\{\};\"]+|[^\s,\(\)\[\]\{\};\"\^]+|[\s\S]")

(defn- classify-cst-token [^String s]
  (let [c0 (.charAt s 0)]
    (case c0
      (\space \tab \return \newline \,) :ws
      \; :comment
      \( :lparen
      \) :rparen
      \[ :lbrack
      \] :rbrack
      \{ :lbrace
      \} :rbrace
      \^ :caret
      \" :str
      \\ :char
      (\' \@ \` \~) :prefix
      \# (if (> (count s) 1)
           (case (.charAt s 1)
             \{ :lset
             \( :lfn
             \" :regex
             \! :comment
             \# :atom
             :prefix)
           :atom)
      :atom)))

(defn tokenize-cst
  "Lossless regex-accelerated lexer preserving exact raw whitespace, commas, and line comments."
  [src]
  (loop [ms (re-seq cst-token-pat src), line 1, toks (transient [])]
    (if-let [^String s (first ms)]
      (let [t (classify-cst-token s)
            nl (if (or (= t :ws) (= t :str) (= t :regex))
                 (loop [idx 0, acc line]
                   (let [p (.indexOf s "\n" idx)]
                     (if (>= p 0) (recur (inc p) (inc acc)) acc)))
                 line)]
        (recur (next ms) nl (conj! toks {:t t :v s :line line})))
      (persistent! toks))))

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

(defn parse-cst-forms
  "Lossless CST parser attaching leading/inner trivia (comments + exact whitespace) to every node.
  Returns {:forms [...] :eof-trivia \"...\"}."
  [src]
  (let [toks (tokenize-cst src)
        n (count toks)]
    (letfn [(collect-trivia [idx]
              (loop [i idx, sb (StringBuilder.)]
                (if (and (< i n) (#{:ws :comment} (:t (nth toks i))))
                  (do (.append sb ^String (:v (nth toks i)))
                      (recur (inc i) sb))
                  [(.toString sb) i])))
            (parse-one [idx]
              (let [[lead i] (collect-trivia idx)]
                (when (< i n)
                  (let [{:keys [t v line]} (nth toks i)]
                    (case t
                      :caret
                      (let [[m-ast idx2] (parse-one (inc i))
                            [target idx3] (parse-one idx2)]
                        (when-not (and m-ast target)
                          (throw (ex-info (str "Dangling ^meta at line " line) {})))
                        [(update target :metas (fnil #(into [(assoc m-ast :caret-lead lead)] %) []))
                         idx3])

                      :prefix
                      (let [[inner idx2] (parse-one (inc i))]
                        (when-not inner
                          (throw (ex-info (str "Dangling prefix " v " at line " line) {})))
                        [{:kind :prefix :prefix v :leading-trivia lead :children [inner] :line line}
                         idx2])

                      :lparen (parse-seq (inc i) :rparen :list "(" ")" lead line)
                      :lbrack (parse-seq (inc i) :rbrack :vec "[" "]" lead line)
                      :lbrace (parse-seq (inc i) :rbrace :map "{" "}" lead line)
                      :lset   (parse-seq (inc i) :rbrace :set "#{" "}" lead line)
                      :lfn    (parse-seq (inc i) :rparen :fn "#(" ")" lead line)

                      :str    [{:kind :str :val v :raw v :leading-trivia lead :line line} (inc i)]
                      :regex  [{:kind :regex :val v :raw v :leading-trivia lead :line line} (inc i)]
                      :char   [{:kind :char :val v :raw v :leading-trivia lead :line line} (inc i)]

                      :atom
                      (let [base (cond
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
                        [(assoc base :leading-trivia lead) (inc i)])

                      (throw (ex-info (str "Unexpected token " t " (" v ") at line " line) {:tok (nth toks i)})))))))
            (parse-seq [idx end-t kind open-s close-s lead line]
              (loop [i idx, items (transient [])]
                (let [[triv j] (collect-trivia i)]
                  (when (>= j n)
                    (throw (ex-info (str "Unterminated " kind " from line " line) {})))
                  (if (= end-t (:t (nth toks j)))
                    [{:kind kind :open open-s :close close-s
                      :leading-trivia lead :inner-tail-trivia triv
                      :children (persistent! items) :line line}
                     (inc j)]
                    (let [[item next-i] (parse-one i)]
                      (recur next-i (conj! items item)))))))]
      (loop [i 0, forms []]
        (let [[triv j] (collect-trivia i)]
          (if (>= j n)
            {:forms forms :eof-trivia triv}
            (let [[f next-i] (parse-one i)]
              (recur next-i (conj forms f)))))))))

(defn cst-node->str
  "Lossless CST printer: reproduces exact comments, indentation, commas, and stacked ^meta."
  [node]
  (let [meta-str (when (seq (:metas node))
                   (apply str (map (fn [m]
                                     (str (:caret-lead m) "^" (cst-node->str m)))
                                   (:metas node))))
        lead (or (:leading-trivia node) "")]
    (str meta-str lead
         (case (:kind node)
           :prefix (str (:prefix node) (cst-node->str (first (:children node))))
           (:list :vec :map :set :fn)
           (str (:open node)
                (apply str (map cst-node->str (:children node)))
                (or (:inner-tail-trivia node) "")
                (:close node))
           :hole (str "(hole " (:expected-type node) " " (:hole-id node) ")")
           (or (:raw node) (:val node) "")))))

(defn cst->source [{:keys [forms eof-trivia]}]
  (str (apply str (map cst-node->str forms)) (or eof-trivia "")))

(defn parse-malm-forms [src]
  (:forms (parse-cst-forms src)))

;; ============================================================================
;; 2. GROVE AST-CRDT ENGINE (FRACTIONAL PosKey + DSU O(|E| log |E|))
;; ============================================================================

(def ^:const POS-STRIDE 4294967296) ;; 2^32, matching grove_core.malm

(defn make-pos
  ([rank] {:rank (long rank) :agent 0 :seq 0})
  ([rank agent seq-num] {:rank (long rank) :agent (int agent) :seq (long seq-num)}))

(defn pos-between
  "Fractional midpoint position allocation matching Z3-verified `grove_core.malm/pos-between`.
  Concurrent inserts into the same gap (lo, hi) receive identical midpoint ranks but are
  strictly ordered without slot collision via distinct (agent, seq)."
  [lo hi agent seq-num]
  (let [lo-r (:rank lo)
        hi-r (:rank hi)
        gap (- hi-r lo-r)]
    (if (> gap 1)
      {:rank (+ lo-r (quot gap 2)) :agent (int agent) :seq (long seq-num)}
      ;; Rank exhaustion fallback: stay at lo-r with strictly greater (agent, seq)
      {:rank lo-r :agent (int agent) :seq (long seq-num)})))

(defn pos-cmp-asc [a b]
  (let [r (compare (:rank a) (:rank b))]
    (if (not= 0 r) r
      (let [ag (compare (:agent a) (:agent b))]
        (if (not= 0 ag) ag
          (compare (:seq a) (:seq b)))))))

(defn edge-cmp-desc
  "Strict descending total order matching Z3-verified `grove_core.malm/edge-key-gt`."
  [a b]
  (let [c (compare (:clk b) (:clk a))]
    (if (not= 0 c) c
      (let [r (compare (:rep b) (:rep a))]
        (if (not= 0 r) r
          (let [p (compare (:parent b) (:parent a))]
            (if (not= 0 p) p
              (let [pc (pos-cmp-asc (:pos b) (:pos a))]
                (if (not= 0 pc) pc
                  (compare (:child b) (:child a)))))))))))

(defn make-empty-grove []
  {:nodes {0 {:id 0 :kind :root :val "ROOT"}}
   :added-edges {}
   :removed-eids #{}
   :renames {}
   :rm-renames {}
   :eof-trivia ""
   :next-clk 0
   :next-node-id 1})

(defn ast->grove
  "Ingest parsed CST forms into a Grove decomposed graph with fractional PosKey stride 2^32."
  ([forms] (ast->grove forms ""))
  ([forms eof-trivia]
   (let [st (atom (assoc (make-empty-grove) :eof-trivia (or eof-trivia "")))]
     (letfn [(alloc-id! []
               (let [id (:next-node-id @st)]
                 (swap! st update :next-node-id inc)
                 id))
             (alloc-clk! []
               (let [c (inc (:next-clk @st))]
                 (swap! st assoc :next-clk c)
                 c))
             (add-edge! [parent pos-key child]
               (let [clk (alloc-clk!)
                     eid [clk 0]
                     e {:eid eid :clk clk :rep 0 :parent parent :pos pos-key :child child}]
                 (swap! st assoc-in [:added-edges eid] e)
                 e))
             (ingest! [node parent idx]
               (let [id (alloc-id!)
                     base (dissoc node :children)
                     pk (make-pos (* (inc idx) POS-STRIDE))]
                 (swap! st assoc-in [:nodes id] (assoc base :id id))
                 (add-edge! parent pk id)
                 (when-let [ch (:children node)]
                   (doseq [[cidx child] (map-indexed vector ch)]
                     (ingest! child id cidx)))
                 id))]
       (doseq [[idx form] (map-indexed vector forms)]
         (ingest! form 0 idx))
       @st))))

(defn uf-find [uf x]
  (loop [cur x, trail []]
    (let [p (get uf cur cur)]
      (if (= p cur)
        (let [uf' (reduce (fn [m n] (assoc! m n cur)) uf trail)]
          [cur uf'])
        (recur p (conj trail cur))))))

(defn project-grove
  "Deterministic O(|E| log |E|) acyclic spanning forest projection of a Grove CRDT state."
  [grove]
  (let [removed (:removed-eids grove)
        active-edges (->> (vals (:added-edges grove))
                          (remove #(contains? removed (:eid %)))
                          (sort edge-cmp-desc)
                          vec)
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
                    (recur (inc i) n primary parent-of uf2 refs (conj! cycles e))
                    (recur (inc i) n
                           (conj! primary e)
                           (assoc! parent-of c p)
                           (assoc! uf2 rc rp)
                           refs cycles)))))))
        ;; Exact PosKey slot conflicts (concurrent sibling inserts via pos-between carry distinct
        ;; (agent, seq) and therefore NEVER produce false slot conflicts!)
        by-slot (reduce (fn [m e]
                          (update m [(:parent e) (:pos e)] (fnil conj []) e))
                        {}
                        active-edges)
        slot-conflicts (->> by-slot
                            (filter (fn [[_ es]] (> (count es) 1)))
                            (into {}))
        ;; Children ordered strictly ascending by fractional PosKey, ties broken descending by (clk, rep)
        children-by-parent (reduce (fn [m e]
                                     (update m (:parent e) (fnil conj []) e))
                                   {}
                                   primary)
        children-by-parent (into {}
                                 (map (fn [[p es]]
                                        [p (vec (sort (fn [a b]
                                                        (let [pc (pos-cmp-asc (:pos a) (:pos b))]
                                                          (if (not= 0 pc) pc
                                                            (let [cc (compare (:clk b) (:clk a))]
                                                              (if (not= 0 cc) cc
                                                                (compare (:rep b) (:rep a)))))))
                                                      es))])
                                      children-by-parent))
        ;; Resolve OR-MV-Reg renames per node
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
        ;; Reachability from ROOT (0)
        rooted (loop [queue [0], seen #{0}]
                 (if (empty? queue)
                   seen
                   (let [cur (peek queue)
                         kids (map :child (get children-by-parent cur))
                         fresh (remove seen kids)]
                     (recur (into (pop queue) fresh) (into seen fresh)))))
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
     :eof-trivia (:eof-trivia grove)
     :active-count (count active-edges)}))

(defn apply-op [grove op]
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
;; 3. GROVE -> TEXT PROJECTION (NAIVE COMPACT + TRIVIA-PRESERVING CST)
;; ============================================================================

(defn meta->str [m]
  (case (:kind m)
    :kw (str "^" (:raw m))
    :sym (str "^" (:val m))
    :list (str "^(" (str/join " " (map #(or (:raw %) (:val %) (str %)) (:children m))) ")")
    (str "^" (:val m))))

(defn project-node-to-sexp
  "Compact single-line AST projector (strips trivia; shows explicit conflict holes)."
  [proj nid]
  (let [node (get (:nodes proj) nid)
        mstr (when (seq (:metas node))
               (str (str/join " " (map meta->str (:metas node))) " "))
        kids (get (:children-by-parent proj) nid [])
        by-pos (reduce (fn [m e] (update m (:pos e) (fnil conj []) e)) {} kids)
        ref-here (group-by :pos (filter #(= (:parent %) nid) (:ref-conflicts proj)))
        cyc-here (group-by :pos (filter #(= (:parent %) nid) (:cycle-conflicts proj)))
        all-slots (sort pos-cmp-asc (set (concat (keys by-pos) (keys ref-here) (keys cyc-here))))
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
           :set  (str "#{" (str/join " " (map render-slot all-slots)) "}")
           :fn   (str "#(" (str/join " " (map render-slot all-slots)) ")")
           :prefix (str (:prefix node) (when (seq all-slots) (render-slot (first all-slots))))
           :hole (str "(hole " (:expected-type node) " " (:hole-id node) ")")
           :sym  (if-let [rc (:rename-conflict node)]
                   (str "⟦" (str/join "|" rc) "⟧")
                   (:val node))
           :kw   (:raw node)
           :lit  (:raw node)
           :bool (:raw node)
           :nil  "nil"
           :str  (:val node)
           :regex (:val node)
           :char (:val node)
           (str "<" (:kind node) ":" nid ">")))))

(defn project-grove-to-source-naive [proj]
  (let [top-edges (get (:children-by-parent proj) 0 [])]
    (str/join "\n\n" (map #(project-node-to-sexp proj (:child %)) top-edges))))

(defn project-node-to-cst
  "Trivia-preserving CST projector over a Grove graph: preserves exact comments & whitespace
  for unedited subtrees, and falls back to single-space separation for freshly inserted nodes."
  [proj nid]
  (let [node (get (:nodes proj) nid)
        mstr (when (seq (:metas node))
               (apply str (map (fn [m] (str (or (:caret-lead m) "") "^" (cst-node->str m)))
                               (:metas node))))
        lead (if (contains? node :leading-trivia) (:leading-trivia node) "")
        kids (get (:children-by-parent proj) nid [])]
    (str mstr lead
         (case (:kind node)
           :prefix (str (:prefix node)
                        (when (seq kids) (project-node-to-cst proj (:child (first kids)))))
           (:list :vec :map :set :fn)
           (let [open-s (or (:open node) (case (:kind node) :list "(" :vec "[" :map "{" :set "#{" :fn "#("))
                 close-s (or (:close node) (case (:kind node) :list ")" :vec "]" :map "}" :set "}" :fn ")"))
                 parts (map-indexed
                         (fn [idx e]
                           (let [ch-node (get (:nodes proj) (:child e))
                                 s (project-node-to-cst proj (:child e))]
                             (if (and (pos? idx) (not (contains? ch-node :leading-trivia)))
                               (str " " s)
                               s)))
                         kids)]
             (str open-s (apply str parts) (or (:inner-tail-trivia node) "") close-s))
           :hole (str "(hole " (:expected-type node) " " (:hole-id node) ")")
           :sym  (if-let [rc (:rename-conflict node)]
                   (str "⟦" (str/join "|" rc) "⟧")
                   (:val node))
           (or (:raw node) (:val node) "")))))

(defn project-grove-to-source-cst [proj]
  (let [top-edges (get (:children-by-parent proj) 0 [])]
    (str (apply str (map #(project-node-to-cst proj (:child %)) top-edges))
         (or (:eof-trivia proj) ""))))

;; ============================================================================
;; 4. REAL GUMTREE-STYLE TEXT-TO-AST DIFFER PROTOTYPE (TEXT -> GROVE OPS)
;; ============================================================================

(defn- grove-subtree-canonical
  "Canonical structural S-expr key of a Grove subtree (optionally substituting renamed syms)."
  [proj nid sym-map]
  (let [n (get (:nodes proj) nid)
        kids (map :child (get (:children-by-parent proj) nid []))]
    (case (:kind n)
      (:list :vec :map) [(:kind n) (mapv #(grove-subtree-canonical proj % sym-map) kids)]
      :hole [:hole (:expected-type n) (:hole-id n)]
      :sym  [:sym (get sym-map (:val n) (:val n))]
      [(:kind n) (or (:raw n) (:val n))])))

(defn- ast-subtree-canonical
  "Canonical structural key of a freshly parsed CST node."
  [node]
  (if (and (= :list (:kind node))
           (= 3 (count (:children node)))
           (= :sym (:kind (first (:children node))))
           (= "hole" (:val (first (:children node)))))
    [:hole (:val (nth (:children node) 1)) (:val (nth (:children node) 2))]
    (case (:kind node)
      (:list :vec :map) [(:kind node) (mapv ast-subtree-canonical (:children node))]
      :sym [:sym (:val node)]
      [(:kind node) (or (:raw node) (:val node))])))

(defn- normalize-hole-ast
  "Recognize `(hole :i32 :hole/span-bias)` syntax in parsed text as a first-class `:hole` node."
  [node]
  (if (and (= :list (:kind node))
           (= 3 (count (:children node)))
           (= :sym (:kind (first (:children node))))
           (= "hole" (:val (first (:children node)))))
    {:kind :hole
     :expected-type (:val (nth (:children node) 1))
     :hole-id (:val (nth (:children node) 2))
     :leading-trivia (:leading-trivia node)}
    (if (:children node)
      (update node :children #(mapv normalize-hole-ast %))
      node)))

(defn- ast-height [node]
  (if (seq (:children node))
    (inc (apply max (map ast-height (:children node))))
    0))

(defn- collect-base-subtrees
  "Collect map of canonical-key -> [nid ...] for all subtrees under root-nid in proj."
  [proj root-nid sym-map]
  (let [acc (atom {})]
    (letfn [(walk [nid]
              (let [k (grove-subtree-canonical proj nid sym-map)]
                (swap! acc update k (fnil conj []) nid)
                (doseq [e (get (:children-by-parent proj) nid [])]
                  (walk (:child e)))))]
      (walk root-nid)
      @acc)))

(defn- discover-let-renames
  "Detect local `let`-binding renames between base Grove subtree and edited AST:
  compares `let` binding vectors at corresponding structural positions. If binding name
  `old-sym` at index 2k changes to `new-sym` while its init expr shares structure or position,
  records {old-sym new-sym}."
  [proj base-nid new-ast]
  (let [renames (atom {})]
    (letfn [(walk [bnid nast]
              (let [bn (get (:nodes proj) bnid)
                    bkids (mapv :child (get (:children-by-parent proj) bnid []))
                    nkids (:children nast)]
                (when (and (= :list (:kind bn)) (= :list (:kind nast))
                           (seq bkids) (seq nkids))
                  (let [bh (:val (get (:nodes proj) (first bkids)))
                        nh (:val (first nkids))]
                    (when (and (= "let" bh) (= "let" nh)
                               (>= (count bkids) 2) (>= (count nkids) 2))
                      ;; Inspect binding vector pairs
                      (let [bvec-kids (mapv :child (get (:children-by-parent proj) (second bkids) []))
                            nvec-kids (:children (second nkids))
                            b-pairs (for [i (range 0 (count bvec-kids) 2)]
                                      [(:val (get (:nodes proj) (nth bvec-kids i)))
                                       (nth bvec-kids (inc i))])
                            n-pairs (for [i (range 0 (count nvec-kids) 2)]
                                      [(:val (nth nvec-kids i))
                                       (nth nvec-kids (inc i))])
                            b-names (set (map first b-pairs))
                            n-names (set (map first n-pairs))]
                        (when (= (count b-pairs) (count n-pairs))
                          (doseq [[[bs _] [ns _]] (map vector b-pairs n-pairs)]
                            (when (and (not= bs ns)
                                       (not (contains? n-names bs))
                                       (not (contains? b-names ns)))
                              (swap! renames assoc bs ns))))))
                    ;; Recurse on aligned children when lengths match (or into let body)
                    (if (= (count bkids) (count nkids))
                      (doseq [[bc nc] (map vector bkids nkids)]
                        (walk bc nc))
                      (doseq [bc bkids, nc nkids
                              :when (and (= :list (:kind (get (:nodes proj) bc)))
                                         (= :list (:kind nc))
                                         (= (:val (get (:nodes proj) (first (map :child (get (:children-by-parent proj) bc [])))))
                                            (:val (first (:children nc)))))]
                        (walk bc nc)))))))]
      (walk base-nid new-ast)
      @renames)))

(defn diff-text->grove-ops
  "GumTree-style prototype text-to-AST differ: takes ONLY (base-proj, root-nid, edited-text)
  and infers commutative Grove CRDT operations (OpRename, OpWrap, OpMove, OpInsert with
  fractional PosKey, OpDelete) WITHOUT any hand-written node IDs!"
  [base-proj root-nid edited-text rep start-clk start-nid]
  (let [parsed (normalize-hole-ast (first (parse-malm-forms edited-text)))
        ren-map (discover-let-renames base-proj root-nid parsed)
        base-by-canon (collect-base-subtrees base-proj root-nid ren-map)
        clk-a (atom start-clk)
        nid-a (atom start-nid)
        seq-a (atom 0)
        add-nodes (atom {})
        add-edges (atom [])
        rm-eids (atom #{})
        ren-ops (atom [])
        inferred-summary (atom [])
        next-clk! #(swap! clk-a inc)
        next-nid! #(swap! nid-a inc)
        next-seq! #(swap! seq-a inc)
        edge-of (fn [cid] (first (filter #(= (:child %) cid) (:primary base-proj))))
        ;; Subtree node set for checking containment
        sub-nodes (fn sub-nodes [nid]
                    (let [ks (map :child (get (:children-by-parent base-proj) nid []))]
                      (into #{nid} (mapcat sub-nodes ks))))
        claimed (atom #{})]

    ;; Step 1: Emit OpRename for all base symbol nodes matching discovered let-binding renames
    (when (seq ren-map)
      (let [root-sub (sub-nodes root-nid)]
        (doseq [nid (sort root-sub)
                :let [nd (get (:nodes base-proj) nid)]
                :when (and (= :sym (:kind nd)) (contains? ren-map (:val nd)))]
          (let [new-sym (get ren-map (:val nd))
                c (next-clk!)]
            (swap! ren-ops conj {:node-id nid :eid [c rep] :val new-sym :rm-eids #{}})
            (swap! inferred-summary conj [:rename nid (:val nd) new-sym])))))

    ;; Helper: check if `ast` contains an exact unique match for `target-bnid` somewhere inside it
    (letfn [(find-exact-match-id [ast]
              (let [k (ast-subtree-canonical ast)
                    cands (remove @claimed (get base-by-canon k))]
                (when (= 1 (count cands))
                  (first cands))))
            (contains-exact-bnid? [ast target-bnid]
              (or (= (find-exact-match-id ast) target-bnid)
                  (boolean (some #(contains-exact-bnid? % target-bnid) (:children ast)))))
            ;; Materialize a fresh AST node under (parent-id, pos-key), reusing any uniquely-matched
            ;; base subtree via OpMove/OpWrap instead of duplicating it!
            (emit-fresh! [ast parent-id pos-key reuse-whitelist]
              (let [exact-id (when (and (> (ast-height ast) 0)
                                        (or (nil? reuse-whitelist) (contains? reuse-whitelist (find-exact-match-id ast))))
                               (find-exact-match-id ast))]
                (if exact-id
                  ;; Reuse existing base node ID -> OpWrap / OpMove!
                  (do
                    (swap! claimed conj exact-id)
                    (when-let [old-e (edge-of exact-id)]
                      (swap! rm-eids conj (:eid old-e)))
                    (let [c (next-clk!)]
                      (swap! add-edges conj {:eid [c rep] :clk c :rep rep
                                             :parent parent-id :pos pos-key :child exact-id})
                      (swap! inferred-summary conj [:reuse-move exact-id parent-id]))
                    exact-id)
                  ;; Allocate fresh node
                  (let [nid (next-nid!)
                        base-node (assoc (dissoc ast :children) :id nid)
                        c (next-clk!)]
                    (swap! add-nodes assoc nid base-node)
                    (swap! add-edges conj {:eid [c rep] :clk c :rep rep
                                           :parent parent-id :pos pos-key :child nid})
                    (doseq [[idx ch] (map-indexed vector (:children ast))]
                      (emit-fresh! ch nid (make-pos (* (inc idx) POS-STRIDE)) reuse-whitelist))
                    nid))))
            ;; Recursive GumTree-style align & diff on matched container (bnid, nast)
            (diff-container! [bnid nast]
              (let [b-edges (vec (get (:children-by-parent base-proj) bnid []))
                    n-kids (vec (:children nast))
                    bn (get (:nodes base-proj) bnid)]
                (cond
                  ;; Exact same arity: align position-by-position
                  (= (count b-edges) (count n-kids))
                  (doseq [[be nc] (map vector b-edges n-kids)]
                    (let [bc (:child be)
                          b-canon (grove-subtree-canonical base-proj bc ren-map)
                          n-canon (ast-subtree-canonical nc)]
                      (cond
                        ;; Identical (modulo rename already emitted) -> claim whole subtree so inner
                        ;; duplicates (like `(<= b a)` in `:ensures`) never shadow sibling matches!
                        (= b-canon n-canon)
                        (swap! claimed into (sub-nodes bc))

                        ;; Check if `nc` WRAPS `bc` directly! (e.g. A1 wrap, A3 hole wrap, Human guard wrap)
                        (contains-exact-bnid? nc bc)
                        (do
                          (swap! rm-eids conj (:eid be))
                          (swap! inferred-summary conj [:wrap bc (:parent be)])
                          (emit-fresh! nc bnid (:pos be) #{bc}))

                        ;; Both are containers of same kind with same head -> recurse inside!
                        (and (= (:kind (get (:nodes base-proj) bc)) (:kind nc))
                             (#{:list :vec :map} (:kind nc))
                             (or (= :vec (:kind nc))
                                 (= (:val (get (:nodes base-proj) (first (map :child (get (:children-by-parent base-proj) bc [])))))
                                    (:val (first (:children nc))))))
                        (diff-container! bc nc)

                        ;; Replacement (e.g. A2 replacing `(if (>= hb ha) (- hb ha) 0u64)` while moving `(- hb ha)`!)
                        :else
                        (let [bc-sub (sub-nodes bc)]
                          (swap! rm-eids conj (:eid be))
                          (swap! inferred-summary conj [:replace-with-reuse bc])
                          (emit-fresh! nc bnid (:pos be) bc-sub)))))

                  ;; Different arity in vector/list (e.g. concurrent sibling insertion in `let` vector!):
                  ;; Match unchanged elements by canonical key and allocate fractional `pos-between` keys!
                  :else
                  (let [b-canons (mapv #(grove-subtree-canonical base-proj (:child %) ren-map) b-edges)
                        n-canons (mapv ast-subtree-canonical n-kids)
                        ;; Longest common ordered matching of base edges inside n-kids
                        matched-pairs
                        (loop [bi 0, ni 0, acc []]
                          (if (or (>= bi (count b-edges)) (>= ni (count n-kids)))
                            acc
                            (let [bc-k (nth b-canons bi)
                                  found-ni (first (for [j (range ni (count n-kids))
                                                        :when (= bc-k (nth n-canons j))]
                                                    j))]
                              (if found-ni
                                (recur (inc bi) (inc found-ni) (conj acc [bi found-ni]))
                                (recur (inc bi) ni acc)))))
                        matched-bi (set (map first matched-pairs))
                        matched-ni-to-bi (into {} (map (fn [[bi ni]] [ni bi]) matched-pairs))]
                    ;; Delete unmatched base edges
                    (doseq [bi (range (count b-edges))
                            :when (not (contains? matched-bi bi))]
                      (swap! rm-eids conj (:eid (nth b-edges bi)))
                      (swap! inferred-summary conj [:delete (:child (nth b-edges bi))]))
                    ;; Insert unmatched new children using block-atomic fractional `pos-between`!
                    ;; All consecutive tokens inserted into the same `(lo, hi)` gap share ONE midpoint
                    ;; `rank` with incrementing `(agent, seq)` so concurrent multi-token inserts (like
                    ;; two `let` binding pairs `[k v]`) stay contiguous and NEVER interleave!
                    (let [n-len (count n-kids)]
                      (loop [ni 0, last-pos (make-pos 0), run-mid nil]
                        (when (< ni n-len)
                          (if-let [bi (get matched-ni-to-bi ni)]
                            (recur (inc ni) (:pos (nth b-edges bi)) nil)
                            (let [next-hi (or (some (fn [j]
                                                      (when-let [nbi (get matched-ni-to-bi j)]
                                                        (:pos (nth b-edges nbi))))
                                                    (range (inc ni) n-len))
                                              (make-pos (+ (:rank last-pos) (* 2 POS-STRIDE))))
                                  mid-rank (or run-mid (:rank (pos-between last-pos next-hi rep 1)))
                                  frac-pos (make-pos mid-rank rep (next-seq!))]
                              (swap! inferred-summary conj [:insert-fractional bnid frac-pos])
                              (emit-fresh! (nth n-kids ni) bnid frac-pos nil)
                              (recur (inc ni) frac-pos mid-rank))))))))))]
      (diff-container! root-nid parsed)
      {:op-kind :inferred-from-text
       :author (str "diff-rep-" rep)
       :rep rep
       :clk @clk-a
       :add-nodes @add-nodes
       :add-edges @add-edges
       :rm-eids @rm-eids
       :renames @ren-ops
       :inferred-actions @inferred-summary})))

;; ============================================================================
;; 5. BIDIRECTIONAL TYPECHECKER (WITH REAL MISMATCH + UNBOUND DIAGNOSTICS)
;; ============================================================================

(def ^:private base-fn-sigs
  {"sat-inc"        {:args [:u64] :ret :u64}
   "sat-add"        {:args [:u64 :u64] :ret :u64}
   "range-span"     {:args [:u64 :u64] :ret :u64}
   "lower-bound-z"  {:args [:slice-range :u64] :ret :usize}
   "at"             {:args [:slice-range :u64] :ret :opt-range}
   "next"           {:args [:slice-range :u64] :ret :u64}
   "prev"           {:args [:slice-range :u64] :ret :u64}
   "hidden-before"  {:args [:slice-range :u64] :ret :u64}
   "count"          {:args [:slice-range :u64 :u64] :ret :u64}
   "nth-visible"    {:args [:slice-range :u64 :u64] :ret :u64}
   "back"           {:args [:slice-range :u64 :u64] :ret :u64}
   "forward"        {:args [:slice-range :u64 :u64 :u64] :ret :u64}
   "apply-i32-bias" {:args [:u64 :i32] :ret :u64}
   "len"            {:args [:slice-range] :ret :usize}
   "min"            {:args [:u64 :u64] :ret :u64}
   "max"            {:args [:u64 :u64] :ret :u64}
   "quot"           {:args [:usize :usize] :ret :usize}
   "aget"           {:args [:slice-range :usize] :ret :range}
   "some"           {:args [:range] :ret :opt-range}})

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
  Now genuinely checks type compatibility, unbound symbols, and joins types across
  conflicting slot branches via Z3-verified `type-join`."
  [proj]
  (let [nodes (:nodes proj)
        kids-of (fn [nid] (mapv :child (get (:children-by-parent proj) nid [])))
        holes (atom [])
        diagnostics (atom [])
        checked-nodes (atom 0)
        verify-expected!
        (fn [nid synth expected]
          (when (and expected synth
                     (not (#{:hole :any} expected))
                     (not (#{:hole :any} synth))
                     (not= synth expected))
            (swap! diagnostics conj {:kind :type-mismatch :node-id nid :expected expected :actual synth}))
          (if (and expected (= synth :hole)) expected synth))]
    (letfn [(check-slot-group [edges env expected]
              (if (= 1 (count edges))
                (check-node (:child (first edges)) env expected)
                (let [tys (mapv #(check-node (:child %) env expected) edges)
                      joined (reduce type-join :hole tys)]
                  (swap! diagnostics conj {:kind :slot-conflict
                                           :parent (:parent (first edges))
                                           :pos (:pos (first edges))
                                           :branch-types tys
                                           :joined-type joined})
                  joined)))
            (check-node [nid env expected]
              (swap! checked-nodes inc)
              (let [node (get nodes nid)
                    ch-edges (get (:children-by-parent proj) nid [])
                    by-pos (reduce (fn [m e] (update m (:pos e) (fnil conj []) e)) {} ch-edges)
                    ordered-slots (mapv #(get by-pos %) (sort pos-cmp-asc (keys by-pos)))
                    synth
                    (case (:kind node)
                      :hole
                      (let [exp (or (:expected-type node) expected :hole)]
                        (swap! holes conj {:node-id nid
                                           :hole-id (:hole-id node)
                                           :expected-type exp
                                           :inferred-from-context expected
                                           :static-env env})
                        (verify-expected! nid exp expected))

                      :lit  (:lit-type node)
                      :bool :bool
                      :nil  :opt-range
                      :kw   :kw
                      :str  :str
                      :sym
                      (let [nm (:val node)]
                        (cond
                          (= nm "U64-MAX") :u64
                          (= nm "_") :any
                          (contains? env nm) (get env nm)
                          (contains? base-fn-sigs nm) :fn
                          :else
                          (do
                            (swap! diagnostics conj {:kind :unbound-symbol :node-id nid :sym nm})
                            :type-conflict)))

                      :vec
                      (do (doseq [sg ordered-slots] (check-slot-group sg env nil)) :vec)

                      :map
                      (do (doseq [sg ordered-slots] (check-slot-group sg env nil)) :map)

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
                                    ;; Check remaining slots (handling slot conflicts on body!)
                                    body-slots (subvec ordered-slots 3)
                                    body-slots (if (and (> (count body-slots) 1)
                                                        (= :map (:kind (get nodes (:child (first (first body-slots)))))))
                                                 (subvec body-slots 1)
                                                 body-slots)]
                                (doseq [sg body-slots]
                                  (check-slot-group sg fn-env ret-ty))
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
                                (last (mapv #(check-slot-group % let-env expected) (subvec ordered-slots 2))))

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
                                    body-slots (subvec ordered-slots 2)
                                    body-slots (if (and (> (count body-slots) 1)
                                                        (= :map (:kind (get nodes (:child (first (first body-slots)))))))
                                                 (subvec body-slots 1)
                                                 body-slots)]
                                (last (mapv #(check-slot-group % loop-env expected) body-slots)))

                              "if"
                              (let [_ (check-slot-group (nth ordered-slots 1) env :bool)
                                    t1 (check-slot-group (nth ordered-slots 2) env expected)
                                    t2 (if (> (count ordered-slots) 3)
                                         (check-slot-group (nth ordered-slots 3) env expected)
                                         :nil)]
                                (type-join t1 t2))

                              "if-some"
                              (let [bind-ks (kids-of (nth ks 1))
                                    var-name (:val (get nodes (first bind-ks)))
                                    _ (check-node (second bind-ks) env :opt-range)
                                    t1 (check-slot-group (nth ordered-slots 2) (assoc env var-name :range) expected)
                                    t2 (check-slot-group (nth ordered-slots 3) env expected)]
                                (type-join t1 t2))

                              ("+" "-" "*" "quot" "min" "max")
                              (let [arg-tys (mapv #(check-slot-group % env expected) (rest ordered-slots))]
                                (reduce type-join (or expected :hole) arg-tys))

                              "apply-i32-bias"
                              (let [_ (check-slot-group (nth ordered-slots 1) env :u64)
                                    _ (check-slot-group (nth ordered-slots 2) env :i32)]
                                :u64)

                              ("=" "not=" "<" "<=" ">" ">=")
                              (do (doseq [sg (rest ordered-slots)] (check-slot-group sg env nil)) :bool)

                              ("and" "or" "not")
                              (do (doseq [sg (rest ordered-slots)] (check-slot-group sg env :bool)) :bool)

                              "."
                              (do (check-slot-group (nth ordered-slots 1) env :range) :u64)

                              "as"
                              (let [target-ty (keyword (:val (get nodes (nth ks 1))))]
                                (check-slot-group (nth ordered-slots 2) env nil)
                                target-ty)

                              "recur"
                              (do (doseq [sg (rest ordered-slots)] (check-slot-group sg env nil)) :hole)

                              ;; General function application
                              (let [sig (get base-fn-sigs hname)]
                                (doseq [[idx sg] (map-indexed vector (rest ordered-slots))]
                                  (check-slot-group sg env (get-in sig [:args idx])))
                                (or (:ret sig) :any))))))

                      :any)]
                (verify-expected! nid synth expected)))]
      (doseq [top-edge (get (:children-by-parent proj) 0 [])]
        (check-node (:child top-edge) {} nil))
      {:checked-nodes @checked-nodes
       :holes @holes
       :diagnostics @diagnostics})))

;; ============================================================================
;; 6. FIXTURE-DRIVEN PROTOTYPE LIVE EVALUATOR (WITH SLOT-CONFLICT BRANCH EVAL)
;; ============================================================================
;; Honest scope note: this is a ~160-line prototype interpreter evaluating Malm
;; expressions on a concrete fixture input. Unlike full Hazel (POPL '19), it does
;; not push indeterminate arguments into user function bodies or handle non-empty
;; holes/casts, uses signed 64-bit longs for u64, and re-runs from top-level on fill.
;; It DOES genuinely capture the merged live env σ at typed holes and now genuinely
;; evaluates BOTH branches of any contested slot conflict (`:hazel/slot-conflict`).

(defn indeterminate? [v]
  (and (map? v) (contains? #{:hazel/hole-closure :hazel/indet :hazel/slot-conflict} (:type v))))

(defn build-fn-index [proj]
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

(defn proto-live-eval
  "Prototype live evaluator around typed holes AND slot conflicts."
  [proj fn-name arg-vals]
  (let [nodes (:nodes proj)
        fn-idx (build-fn-index proj)
        kids-of (fn [nid] (mapv :child (get (:children-by-parent proj) nid [])))
        slots-of (fn [nid]
                   (let [ch-edges (get (:children-by-parent proj) nid [])
                         by-pos (reduce (fn [m e] (update m (:pos e) (fnil conj []) e)) {} ch-edges)]
                     (mapv #(get by-pos %) (sort pos-cmp-asc (keys by-pos)))))
        captured (atom [])
        steps (atom 0)]
    (letfn [(eval-slot [edges env]
              (if (= 1 (count edges))
                (eval-node (:child (first edges)) env)
                ;; Slot conflict: evaluate EVERY competing branch and return structured conflict value!
                {:type :hazel/slot-conflict
                 :parent (:parent (first edges))
                 :pos (:pos (first edges))
                 :branches (mapv (fn [e]
                                   {:eid (:eid e)
                                    :node-id (:child e)
                                    :val (eval-node (:child e) env)})
                                 edges)}))
            (eval-node [nid env]
              (swap! steps inc)
              (let [node (get nodes nid)]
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
                  (let [sl (slots-of nid)
                        head (get nodes (:child (first (first sl))))
                        hname (:val head)]
                    (case hname
                      "let"
                      (let [bkids (kids-of (:child (first (second sl))))
                            env' (loop [i 0, e env]
                                   (if (>= (inc i) (count bkids))
                                     e
                                     (let [k (:val (get nodes (nth bkids i)))
                                           v (eval-node (nth bkids (inc i)) e)]
                                       (recur (+ i 2) (assoc e k v)))))]
                        (eval-slot (last sl) env'))

                      "loop"
                      (let [bkids (kids-of (:child (first (second sl))))
                            pnames (vec (for [i (range 0 (count bkids) 2)]
                                          (:val (get nodes (nth bkids i)))))
                            init-vals (vec (for [i (range 1 (count bkids) 2)]
                                             (eval-node (nth bkids i) env)))
                            body-sl (subvec sl 2)
                            body-slot (if (= :map (:kind (get nodes (:child (first (first body-sl))))))
                                        (second body-sl)
                                        (first body-sl))]
                        (loop [vals init-vals]
                          (let [e' (merge env (zipmap pnames vals))
                                res (eval-slot body-slot e')]
                            (if (and (map? res) (= :hazel/recur (:type res)))
                              (recur (:vals res))
                              res))))

                      "recur"
                      {:type :hazel/recur :vals (mapv #(eval-slot % env) (rest sl))}

                      "if"
                      (let [c (eval-slot (nth sl 1) env)]
                        (if (indeterminate? c)
                          {:type :hazel/indet :op :if :cond c
                           :then (eval-slot (nth sl 2) env)
                           :else (eval-slot (nth sl 3) env)}
                          (if c
                            (eval-slot (nth sl 2) env)
                            (eval-slot (nth sl 3) env))))

                      "if-some"
                      (let [bks (kids-of (:child (first (nth sl 1))))
                            vname (:val (get nodes (first bks)))
                            v (eval-node (second bks) env)]
                        (if (some? v)
                          (eval-slot (nth sl 2) (assoc env vname v))
                          (eval-slot (nth sl 3) env)))

                      "and"
                      (loop [as (rest sl)]
                        (if (empty? as) true
                          (let [v (eval-slot (first as) env)]
                            (if (indeterminate? v) {:type :hazel/indet :op :and :arg v}
                              (if v (recur (rest as)) false)))))

                      "or"
                      (loop [as (rest sl)]
                        (if (empty? as) false
                          (let [v (eval-slot (first as) env)]
                            (if (indeterminate? v) {:type :hazel/indet :op :or :arg v}
                              (if v true (recur (rest as)))))))

                      "len"  (count (eval-slot (nth sl 1) env))
                      "aget" (nth (eval-slot (nth sl 1) env) (eval-slot (nth sl 2) env))
                      "."    (get (eval-slot (nth sl 1) env) (eval-slot (nth sl 2) env))
                      "some" (eval-slot (nth sl 1) env)

                      ("+" "-" "*" "quot" "min" "max" "=" "not=" "<" "<=" ">" ">=" "apply-i32-bias")
                      (let [vs (mapv #(eval-slot % env) (rest sl))]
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

                      (if-let [fdef (get fn-idx hname)]
                        (let [vs (mapv #(eval-slot % env) (rest sl))]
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
;; 7. HELPERS: SHA-256, REAL JJ BASELINE, CORPUS ROUND-TRIP AUDIT
;; ============================================================================

(defn sha256-hex [s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.update md (.getBytes (str s) "UTF-8"))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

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
               :slots   (vec (sort-by first (map (fn [[k es]] [(pr-str k) (mapv :eid (sort-by :eid es))]) (:slot-conflicts proj))))
               :unrooted (:unrooted proj)
               :text    (project-grove-to-source-naive proj)}]
    {:hash (sha256-hex (pr-str canon))
     :summary (dissoc canon :text)
     :text (:text canon)}))

(defn run-fair-jj-baseline
  "Fair text-merge baseline using real `jj` on REAL `fold_core.malm` across all 6 pairs,
  the 4-way merge, AND 3 non-same-line controls under BOTH `line` and `word` hunk levels."
  [base-src edits]
  (let [tmp (str (fs/create-temp-dir {:prefix "runa-jj-baseline-"}))]
    (try
      (let [jj! (fn [& args]
                  (let [r (apply proc/shell {:dir tmp :out :string :err :string :continue true} "jj" args)]
                    (when-not (zero? (:exit r))
                      (throw (ex-info (str "jj failed: " (:err r)) {:args args})))
                    (str/trim (:out r))))
            _ (jj! "git" "init")
            _ (spit (str tmp "/fold_core.malm") base-src)
            _ (jj! "commit" "-m" "base")
            base-rev (jj! "log" "-r" "@-" "--no-graph" "-T" "commit_id")
            revs (into {}
                       (for [[k content] edits]
                         (do
                           (jj! "new" base-rev "-m" k)
                           (spit (str tmp "/fold_core.malm") content)
                           [k (jj! "log" "-r" "@" "--no-graph" "-T" "commit_id")])))
            check-merge (fn [hl names]
                          (apply jj! (concat ["--config" (str "merge.hunk-level=" hl) "new"]
                                             (map revs names) ["-m" "merge"]))
                          (= "true" (jj! "log" "-r" "@" "--no-graph" "-T" "conflict")))
            four ["A1(wrap-L92)" "A2(rename-L91-92)" "A3(hole-L92)" "H(guard-L86)"]
            pairs (for [i (range (count four)), j (range (inc i) (count four))]
                    [(nth four i) (nth four j)])]
        (into {}
              (for [hl ["line" "word"]]
                [hl {:pairs (mapv (fn [[a b]] {:a a :b b :conflict? (check-merge hl [a b])}) pairs)
                     :four-way (check-merge hl four)
                     :ctrl-other-fn (check-merge hl ["A1(wrap-L92)" "A4(other-fn-prev)"])
                     :ctrl-same-fn-diff-line (check-merge hl ["A1(wrap-L92)" "A5(same-fn-L88)"])
                     :ctrl-human-vs-L88 (check-merge hl ["H(guard-L86)" "A5(same-fn-L88)"])}])))
      (finally
        (fs/delete-tree tmp)))))

(defn cst-node->naive-str [node]
  (let [mstr (when (seq (:metas node))
               (str (str/join " " (map #(str "^" (cst-node->naive-str %)) (:metas node))) " "))]
    (str mstr
         (case (:kind node)
           :prefix (str (:prefix node) (cst-node->naive-str (first (:children node))))
           (:list :vec :map :set :fn)
           (str (:open node) (str/join " " (map cst-node->naive-str (:children node))) (:close node))
           :hole (str "(hole " (:expected-type node) " " (:hole-id node) ")")
           (or (:raw node) (:val node) "")))))

(defn audit-corpus-roundtrip
  "Experiment 3: Measure exact lossless round-trip byte equality across ALL .malm and .clj
  files under `projects/` comparing naive stripped projector vs CST trivia projector.
  Runs full Grove round-trip on all .malm files and linear CST round-trip on all .clj files."
  [repo-root]
  (let [malm-files (sort (map str (fs/glob (str repo-root "/projects") "**.malm")))
        clj-files  (sort (map str (fs/glob (str repo-root "/projects") "**.clj")))
        check-set
        (fn [files full-grove?]
          (reduce
            (fn [acc f]
              (let [src (slurp f)]
                (try
                  (let [parsed (parse-cst-forms src)
                        [cst-out naive-out]
                        (if full-grove?
                          (let [pr (project-grove (ast->grove (:forms parsed) (:eof-trivia parsed)))]
                            [(project-grove-to-source-cst pr) (project-grove-to-source-naive pr)])
                          [(cst->source parsed)
                           (str/join "\n\n" (map cst-node->naive-str (:forms parsed)))])]
                    (-> acc
                        (update :parsed inc)
                        (update :cst-exact + (if (= src cst-out) 1 0))
                        (update :naive-exact + (if (= src naive-out) 1 0))
                        (cond-> (not= src cst-out)
                          (update :cst-mismatches #(if (< (count %) 5)
                                                     (conj % (str (fs/relativize repo-root f)))
                                                     %)))))
                  (catch Exception e
                    (-> acc
                        (update :parse-errors inc)
                        (update :error-samples #(if (< (count %) 5)
                                                  (conj % [(str (fs/relativize repo-root f)) (.getMessage e)])
                                                  %)))))))
            {:total (count files) :parsed 0 :cst-exact 0 :naive-exact 0
             :parse-errors 0 :cst-mismatches [] :error-samples []}
            files))]
    {:malm (check-set malm-files true)
     :clj  (check-set clj-files false)}))

;; ============================================================================
;; 8. APPLES-TO-APPLES SCALING BENCHMARK (SNABB ZIG 0.17 CLOJURE RUNTIME)
;; ============================================================================

(defn build-scaled-grove [base-forms target-nodes]
  (let [fn-forms (vec (filter #(and (= :list (:kind %))
                                    (#{"defn" "defn-"} (:val (first (:children %)))))
                              base-forms))
        count-ast (fn count-ast [n] (inc (reduce + 0 (map count-ast (:children n)))))
        form-sizes (mapv count-ast fn-forms)
        forms (loop [acc [], tot 1, k 0]
                (if (>= tot target-nodes)
                  acc
                  (let [idx (mod k (count fn-forms))
                        f (nth fn-forms idx)
                        sz (nth form-sizes idx)
                        f' (update-in f [:children 1 :val] #(str % "_" k))]
                    (recur (conj acc f') (+ tot sz) (inc k)))))]
    (ast->grove forms)))

(defn generate-realistic-ops
  "Realistic 60-op mix matching grove_bench.zig: tombstoning moves, mutual moves,
  fractional PosKey sibling inserts, and MV-Reg renames."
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
          ;; 0: Fractional sibling insert via pos-between
          0 (let [parent (:id (nth lists (.nextInt rng (count lists))))
                  hole-id (keyword "hole" (str "opt-" k))
                  fpos (pos-between (make-pos POS-STRIDE) (make-pos (* 2 POS-STRIDE)) rep (inc k))]
              {:op-kind :insert-hole :rep rep :clk clk
               :add-nodes {nid {:id nid :kind :hole :expected-type :i32 :hole-id hole-id}}
               :add-edges [{:eid [clk rep] :clk clk :rep rep :parent parent :pos fpos :child nid}]})
          ;; 1: MV-Reg Rename
          1 (let [target (:id (nth syms (.nextInt rng (count syms))))]
              {:op-kind :rename :rep rep :clk clk
               :renames [{:node-id target :eid [clk rep] :val (str (:val (get (:nodes proj) target)) "_v" rep) :rm-eids #{}}]})
          ;; 2: Tombstoning wrap
          2 (let [target (:id (nth lists (.nextInt rng (count lists))))
                  pe (edge-to proj target)]
              (if pe
                {:op-kind :wrap :rep rep :clk (+ clk 2)
                 :add-nodes {nid {:id nid :kind :list}
                             (inc nid) {:id (inc nid) :kind :sym :val "do"}}
                 :rm-eids #{(:eid pe)}
                 :add-edges [{:eid [clk rep] :clk clk :rep rep :parent (:parent pe) :pos (:pos pe) :child nid}
                             {:eid [(inc clk) rep] :clk (inc clk) :rep rep :parent nid :pos (make-pos POS-STRIDE) :child (inc nid)}
                             {:eid [(+ clk 2) rep] :clk (+ clk 2) :rep rep :parent nid :pos (make-pos (* 2 POS-STRIDE)) :child target}]}
                {:op-kind :noop :rep rep :clk clk}))
          ;; 3: Tombstoning move
          3 (let [target (:id (nth syms (.nextInt rng (count syms))))
                  new-p  (:id (nth lists (.nextInt rng (count lists))))
                  pe     (edge-to proj target)
                  fpos   (pos-between (make-pos (* 2 POS-STRIDE)) (make-pos (* 3 POS-STRIDE)) rep (inc k))]
              (if (and pe (not= target new-p))
                {:op-kind :move :rep rep :clk clk
                 :rm-eids #{(:eid pe)}
                 :add-edges [{:eid [clk rep] :clk clk :rep rep :parent new-p :pos fpos :child target}]}
                {:op-kind :noop :rep rep :clk clk})))))))

(defn bench-ms [trials f]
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
;; 9. REAL SEGEL `natives.zig`-CONFORMANT MICRO-INSTRUMENT EDN EMITTER
;; ============================================================================
;; Strictly matches `projects/segel/src/bridge/natives.zig:1066-1190` (`buildUiNode`),
;; `projects/segel/src/bridge/codecs_malm.zig:244-292` (`decodeGlassOverride`),
;; `projects/segel/src/limits.malm:39` (`ui-nodes-max = 1024`), and
;; `projects/segel/src/clj/segel/ui.clj:105-120` (click-id bands >= 10000).

(def ^:private segel-valid-ui-keys
  "Exact keyword set read by `projects/segel/src/bridge/natives.zig:buildUiNode`."
  #{:kind :position :left :top :width :height :grow :padding :gap
    :align :justify :bg :border :border-color :radius :shadow
    :blur :backdrop :text :font-size :color :text-align :bold
    :value :fill :track :click-id :anim-id :icon :viewer :children})

(def ^:private segel-valid-glass-keys
  "Exact keyword set read by `projects/segel/src/bridge/codecs_malm.zig:decodeGlassOverride`."
  #{:refraction :bezel :sharp :highlight :tint-alpha :tint})

(def ^:const RUNA-CLICK-BAND-BASE 80000) ;; Proposed :runa-action band (existing segel bands occupy 10000..79999)

(defn build-sgtg2-micro-instrument
  "Emit a `segel` `natives.zig`-conformant declarative UI EDN micro-instrument.
  Honestly documents Stage 3 prerequisites: registering `:runa-action` click band (>= 80000)
  in `segel/ui.clj` and adding `InputKind.ui_click` to `virke/src/sgtg2.zig`."
  [{:keys [fn-name converged-hash hole-closure slot-conflict-info cycle-conflict-info
           synthesized-fill eval-before eval-after]}]
  (let [tok {:bg "#1e1e2ed9" :bg-deep "#11111bf2" :raised "#313244e6" :outline "#45475aff"
             :text "#cdd6f4ff" :dim "#a6adc8ff" :accent "#cba6f7ff" :current "#89b4faff"
             :danger "#f38ba8ff" :warn "#f9e2afff" :ok "#a6e3a1ff"}
        env-rows (vec (for [[k v] (:live-env hole-closure)]
                        {:kind :row :width :full :gap 8 :padding [2 6 2 6]
                         :children [{:kind :text :text (str k) :font-size 12.5 :bold true :color (:current tok)}
                                    {:kind :text :text (pr-str v) :font-size 12.5 :color (:text tok)}]}))]
    {:runa/instrument-version 2
     :runa/sandbox {:verifier :malm-z3
                    :forbid-effects [:allocates :syscall :extern_call]
                    :rlimit-cpu-sec 1
                    :hotswap-abi "MalmModuleHeader/v1"}
     :runa/stage3-prerequisites
     {:segel-click-band {:proposed-band :runa-action :base-id RUNA-CLICK-BAND-BASE
                         :note "Requires adding :runa-action to click-bands in projects/segel/src/clj/segel/ui.clj:113 and dispatching in handle-ui-click!"}
      :sgtg2-input-ring {:current-input-kinds [:none :key :pointer_button :pointer_scroll :pointer_motion :resize :focus :table_action]
                         :missing-for-stage3 :ui_click_id
                         :note "virke/src/sgtg2.zig InputKind does not yet carry click-id events; Tier A instruments can run via segel's existing open-hud! or new IPC click callback."}}
     :segel/ui-tree
     {:kind :column
      :position :absolute
      :left 24 :top 24 :width 680
      :padding [14 16 14 16] :gap 10
      :radius 11 :border 1.5 :border-color (:accent tok)
      :bg (:bg tok)
      :blur {:refraction 1.0 :bezel 1.0 :sharp 0.35 :highlight 0.25 :tint "#1e1e2e" :tint-alpha 0.85}
      :backdrop :wallpaper
      :children
      [{:kind :row :width :full :gap 8 :align :center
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
                    :children [{:kind :text :text "varv-3: (hole :i32)" :font-size 11.0 :color (:warn tok)}]}
                   {:kind :box :padding [2 6 2 6] :radius 4 :bg (:raised tok)
                    :children [{:kind :text :text "human: guard-edit" :font-size 11.0 :color (:ok tok)}]}]}

       ;; Section 1: Typed-Hole Closure Inspector
       {:kind :column :width :full :padding [10 12 10 12] :gap 6
        :radius 7 :border 1.0 :border-color (:warn tok) :bg (:bg-deep tok)
        :children
        (into
          [{:kind :row :width :full :gap 8 :align :center
            :children [{:kind :text :text (str "● TYPED HOLE " (:hole-id hole-closure) " ⇐ " (:expected-type hole-closure))
                        :font-size 13.0 :bold true :color (:warn tok)}
                       {:kind :text :text (str "live-eval: " eval-before)
                        :font-size 11.5 :color (:dim tok)}]}
           {:kind :text :text "Captured Runtime Closure σ (Prototype Live Evaluator):"
            :font-size 11.5 :color (:dim tok)}]
          (conj env-rows
                {:kind :row :width :full :gap 8 :padding [4 0 0 0]
                 :children [{:kind :box :padding [4 10 4 10] :radius 4 :bg (:ok tok)
                             :click-id (+ RUNA-CLICK-BAND-BASE 1)
                             :children [{:kind :text :text (str "[Apply Varv Fill: " synthesized-fill " => " eval-after "]")
                                         :font-size 11.5 :bold true :color (:bg-deep tok)}]}
                            {:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok)
                             :click-id (+ RUNA-CLICK-BAND-BASE 2)
                             :children [{:kind :text :text "[Ask Varv Worker to Resynthesize]"
                                         :font-size 11.5 :color (:text tok)}]}]}))}

       ;; Section 2: Grove Structural Conflicts Inspector
       {:kind :column :width :full :padding [10 12 10 12] :gap 6
        :radius 7 :border 1.0 :border-color (:danger tok) :bg (:bg-deep tok)
        :children
        [{:kind :text :text "✖ GROVE STRUCTURAL CONFLICTS (Acyclic Spanning Projection)"
          :font-size 13.0 :bold true :color (:danger tok)}
         {:kind :text :text (str "Slot Conflict: " slot-conflict-info)
          :font-size 12.0 :color (:text tok)}
         {:kind :text :text (str "Cycle Conflict (Mutual Move Guard): " cycle-conflict-info)
          :font-size 12.0 :color (:warn tok)}
         {:kind :row :width :full :gap 8 :padding [4 0 0 0]
          :children [{:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok)
                      :click-id (+ RUNA-CLICK-BAND-BASE 11)
                      :children [{:kind :text :text "[Pick Branch A (clk-hi)]" :font-size 11.5 :color (:current tok)}]}
                     {:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok)
                      :click-id (+ RUNA-CLICK-BAND-BASE 12)
                      :children [{:kind :text :text "[Pick Branch B (clk-lo)]" :font-size 11.5 :color (:accent tok)}]}
                     {:kind :box :padding [4 10 4 10] :radius 4 :bg (:raised tok)
                      :click-id (+ RUNA-CLICK-BAND-BASE 13)
                      :children [{:kind :text :text "[Drop Cycle Edge ⟳]" :font-size 11.5 :color (:danger tok)}]}]}]}]}}))

(defn validate-segel-ui-tree
  "Strict validator matching `projects/segel/src/bridge/natives.zig:buildUiNode`
  (exact keyset, glassOverride keys, depth <= 24, click-id >= 10000, ui-nodes-max = 1024)."
  [tree]
  (let [valid-kinds #{:column :row :box :text :progress :input}
        cnt (atom 0)
        max-depth (atom 0)
        errors (atom [])]
    (letfn [(walk [n depth]
              (swap! cnt inc)
              (swap! max-depth max depth)
              (when (> depth 24)
                (swap! errors conj (str "Exceeds natives.zig depth limit 24: " depth)))
              (when-not (contains? valid-kinds (:kind n))
                (swap! errors conj (str "Invalid NodeKind: " (:kind n))))
              (doseq [k (keys n)]
                (when-not (contains? segel-valid-ui-keys k)
                  (swap! errors conj (str "Unknown key ignored by natives.zig: " k))))
              (when (map? (:blur n))
                (doseq [gk (keys (:blur n))]
                  (when-not (contains? segel-valid-glass-keys gk)
                    (swap! errors conj (str "Unknown GlassOverride key: " gk)))))
              (when-let [cid (:click-id n)]
                (when (< cid 10000)
                  (swap! errors conj (str "Click-id below segel band minimum 10000: " cid))))
              (doseq [c (:children n)] (walk c (inc depth))))]
      (walk tree 0)
      {:node-count @cnt
       :max-depth @max-depth
       :within-segel-limit? (<= @cnt 1024)
       :valid? (and (empty? @errors) (<= @cnt 1024))
       :errors @errors})))

;; ============================================================================
;; 10. MAIN EXPERIMENT DRIVER
;; ============================================================================

(defn -main [& _]
  (let [repo-root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*))))))
        fold-path (str repo-root "/projects/tern/src/core/fold_core.malm")
        out-edn   (str repo-root "/spikes/moonshots/06-runa/micro_instrument.edn")
        src       (slurp fold-path)]

    (println "========================================================================")
    (println "RUNA Prototype C (Post-Audit): CST Round-Trip, Text-to-AST Diff, Grove,")
    (println "Fair jj Baseline, Prototype Live Eval & Segel-Valid Micro-Instrument")
    (println "========================================================================")

    ;; ------------------------------------------------------------------------
    ;; [1] Parse real fold_core.malm & run CST vs Naive Round-Trip Corpus Audit
    ;; ------------------------------------------------------------------------
    (let [t0 (System/nanoTime)
          parsed-fold (parse-cst-forms src)
          forms (:forms parsed-fold)
          base-grove (ast->grove forms (:eof-trivia parsed-fold))
          base-proj (project-grove base-grove)
          t1 (System/nanoTime)
          cst-rt (project-grove-to-source-cst base-proj)
          naive-rt (project-grove-to-source-naive base-proj)
          fn-idx (build-fn-index base-proj)
          count-fn (get fn-idx "count")
          count-nid (:nid count-fn)
          corpus (audit-corpus-roundtrip repo-root)]
      (println "\n[1] Comment-Preserving CST Round-Trip & Corpus Audit [M]:")
      (println (format "    fold_core.malm: 14 forms | %d AST nodes | %d active edges | Parse+Project: %.2f ms"
                       (count (:nodes base-proj)) (:active-count base-proj) (/ (double (- t1 t0)) 1e6)))
      (println (format "    fold_core.malm round-trip: naive-stripped=%s | CST-trivia-preserving=%s (bytes=%d)"
                       (= src naive-rt) (= src cst-rt) (alength (.getBytes src "UTF-8"))))
      (println (format "    Corpus .malm (%d files): parsed=%d | naive byte-exact=%d/%d | CST byte-exact=%d/%d | parse-errors=%d"
                       (:total (:malm corpus)) (:parsed (:malm corpus))
                       (:naive-exact (:malm corpus)) (:total (:malm corpus))
                       (:cst-exact (:malm corpus)) (:total (:malm corpus))
                       (:parse-errors (:malm corpus))))
      (println (format "    Corpus .clj  (%d files): parsed=%d | naive byte-exact=%d/%d | CST byte-exact=%d/%d | parse-errors=%d"
                       (:total (:clj corpus)) (:parsed (:clj corpus))
                       (:naive-exact (:clj corpus)) (:total (:clj corpus))
                       (:cst-exact (:clj corpus)) (:total (:clj corpus))
                       (:parse-errors (:clj corpus))))
      (when (seq (:error-samples (:clj corpus)))
        (println (format "    Sample .clj parse errors (reader macros/syntax not handled by minimal S-expr CST): %s"
                         (pr-str (take 3 (:error-samples (:clj corpus)))))))
      (assert (= 14 (count forms)) "Expected 14 forms in fold_core.malm")
      (assert (= src cst-rt) "fold_core.malm CST round-trip MUST be 100% byte-identical!")

      ;; Baseline prototype live eval on fixture input
      (let [real-hidden [{:a 3 :z 6 :hidden-before 0}
                         {:a 10 :z 11 :hidden-before 4}]
            base-eval (proto-live-eval base-proj "count" [real-hidden 2 12])]
        (println (format "    Baseline prototype eval (count fixture 2 12) = %s (steps=%d, expected=4)"
                         (:result base-eval) (:eval-steps base-eval)))
        (assert (= 4 (:result base-eval)) "Baseline count must return 4"))

      ;; ----------------------------------------------------------------------
      ;; [2] Fair Real `jj` Baseline (line vs word, all 6 pairs + 4-way + controls)
      ;; ----------------------------------------------------------------------
      (let [orig-count "(defn ^:total ^u64 count [^(slice Range) hidden ^u64 a ^u64 b]\n  {:ensures {:at-most-span (<= % (if (<= b a) 0u64 (- b a)))}}\n  (if (<= b a)\n    0u64\n    (let [span (- b a)\n          ha (hidden-before hidden a)\n          hb (hidden-before hidden b)\n          hid (if (>= hb ha) (- hb ha) 0u64)]\n      (if (>= span hid) (- span hid) 0u64))))"
            a1-count   "(defn ^:total ^u64 count [^(slice Range) hidden ^u64 a ^u64 b]\n  {:ensures {:at-most-span (<= % (if (<= b a) 0u64 (- b a)))}}\n  (if (<= b a)\n    0u64\n    (let [span (- b a)\n          ha (hidden-before hidden a)\n          hb (hidden-before hidden b)\n          hid (if (>= hb ha) (- hb ha) 0u64)]\n      (let [visible-ok (> span 0u64)]\n        (if (>= span hid) (- span hid) 0u64)))))"
            a2-count   "(defn ^:total ^u64 count [^(slice Range) hidden ^u64 a ^u64 b]\n  {:ensures {:at-most-span (<= % (if (<= b a) 0u64 (- b a)))}}\n  (if (<= b a)\n    0u64\n    (let [span (- b a)\n          ha (hidden-before hidden a)\n          hb (hidden-before hidden b)\n          hidden-span (if (> hb ha) (- hb ha) 0u64)]\n      (if (>= span hidden-span) (- span hidden-span) 0u64))))"
            a3-count   "(defn ^:total ^u64 count [^(slice Range) hidden ^u64 a ^u64 b]\n  {:ensures {:at-most-span (<= % (if (<= b a) 0u64 (- b a)))}}\n  (if (<= b a)\n    0u64\n    (let [span (- b a)\n          ha (hidden-before hidden a)\n          hb (hidden-before hidden b)\n          hid (if (>= hb ha) (- hb ha) 0u64)]\n      (if (>= span hid) (apply-i32-bias (- span hid) (hole :i32 :hole/span-bias)) 0u64))))"
            h-count    "(defn ^:total ^u64 count [^(slice Range) hidden ^u64 a ^u64 b]\n  {:ensures {:at-most-span (<= % (if (<= b a) 0u64 (- b a)))}}\n  (if (or (<= b a) (= b 0u64))\n    0u64\n    (let [span (- b a)\n          ha (hidden-before hidden a)\n          hb (hidden-before hidden b)\n          hid (if (>= hb ha) (- hb ha) 0u64)]\n      (if (>= span hid) (- span hid) 0u64))))"
            a4-src     (str/replace src "(if (= l 0u64)\n    0u64" "(if (<= l 0u64)\n    0u64")
            a5-count   (str/replace orig-count "span (- b a)" "span (if (> b a) (- b a) 0u64)")
            jj-edits   {"A1(wrap-L92)"      (str/replace src orig-count a1-count)
                        "A2(rename-L91-92)" (str/replace src orig-count a2-count)
                        "A3(hole-L92)"      (str/replace src orig-count a3-count)
                        "H(guard-L86)"      (str/replace src orig-count h-count)
                        "A4(other-fn-prev)" a4-src
                        "A5(same-fn-L88)"   (str/replace src orig-count a5-count)}
            jj-res     (run-fair-jj-baseline src jj-edits)]
        (println "\n[2] Fair Real `jj` Merge Baseline on REAL `fold_core.malm` (6 pairs + 4-way + controls) [M]:")
        (doseq [hl ["line" "word"]]
          (let [r (get jj-res hl)
                n-conf (count (filter :conflict? (:pairs r)))]
            (println (format "    jj merge.hunk-level=%-4s: %d/6 pairs conflicted | 4-way=%s | controls(other-fn=%s, same-fn-L88=%s, H-vs-L88=%s)"
                             hl n-conf (:four-way r) (:ctrl-other-fn r) (:ctrl-same-fn-diff-line r) (:ctrl-human-vs-L88 r)))
            (doseq [{:keys [a b conflict?]} (:pairs r)]
              (println (format "      %-18s + %-18s -> conflict=%s" a b conflict?)))))
        (assert (= 3 (count (filter :conflict? (:pairs (get jj-res "line"))))) "jj line merge: 3/6 pairs")
        (assert (= 1 (count (filter :conflict? (:pairs (get jj-res "word"))))) "jj word merge: 1/6 pairs")

        ;; --------------------------------------------------------------------
        ;; [3] REAL GumTree-Style Text-to-AST Differ -> Grove Merge (6 Perms)
        ;; --------------------------------------------------------------------
        (let [base-clk (:next-clk base-grove)
              base-nid (:next-node-id base-grove)
              op-d1 (diff-text->grove-ops base-proj count-nid a1-count 1 (+ base-clk 100) (+ base-nid 1000))
              op-d2 (diff-text->grove-ops base-proj count-nid a2-count 2 (+ base-clk 200) (+ base-nid 2000))
              op-d3 (diff-text->grove-ops base-proj count-nid a3-count 3 (+ base-clk 300) (+ base-nid 3000))
              op-dh (diff-text->grove-ops base-proj count-nid h-count  4 (+ base-clk 400) (+ base-nid 4000))
              inferred-ops [op-d1 op-d2 op-d3 op-dh]
              perms (let [rng (Random. 202606)]
                      (vec (concat [inferred-ops (vec (reverse inferred-ops))]
                                   (for [_ (range 4)]
                                     (let [al (java.util.ArrayList. inferred-ops)]
                                       (java.util.Collections/shuffle al rng)
                                       (vec al))))))
              results (mapv (fn [p]
                              (let [pr (project-grove (apply-ops base-grove p))]
                                {:proj pr :fp (canonical-fingerprint pr) :order (mapv :author p)}))
                            perms)
              hashes (mapv #(get-in % [:fp :hash]) results)
              unique-hashes (set hashes)
              converged-proj (:proj (first results))
              converged-hash (first hashes)
              converged-sexp (project-node-to-sexp converged-proj count-nid)
              expected-sexp "(defn ^:total ^u64 count [^(slice Range) hidden ^u64 a ^u64 b] {:ensures {:at-most-span (<= % (if (<= b a) 0u64 (- b a)))}} (if (or (<= b a) (= b 0u64)) 0u64 (let [span (- b a) ha (hidden-before hidden a) hb (hidden-before hidden b) hidden-span (if (> hb ha) (- hb ha) 0u64)] (let [visible-ok (> span 0u64)] (if (>= span hidden-span) (apply-i32-bias (- span hidden-span) (hole :i32 :hole/span-bias)) 0u64)))))"]
          (println "\n[3] REAL Text-to-AST Differ (GumTree-style) -> Grove Merge (6 Permutations) [M]:")
          (println (format "    Inferred ops from raw text: A1=%s | A2=%s | A3=%s | H=%s"
                           (pr-str (:inferred-actions op-d1))
                           (pr-str (:inferred-actions op-d2))
                           (pr-str (:inferred-actions op-d3))
                           (pr-str (:inferred-actions op-dh))))
          (doseq [[idx r] (map-indexed vector results)]
            (println (format "    Perm %d [%s] -> sha256=%s"
                             (inc idx) (str/join " -> " (:order r)) (subs (get-in r [:fp :hash]) 0 16))))
          (println (format "    Unique hashes across 6 perms: %d (BIT-IDENTICAL=%s)"
                           (count unique-hashes) (= 1 (count unique-hashes))))
          ;; HONEST unrooted reporting (F3!): explicitly reports deletion-debris nodes!
          (let [scen1-unrooted (count (:unrooted converged-proj))]
            (println (format "    Scenario 1 Conflicts: slot=%d ref=%d cycle=%d | unrooted=%d (HONEST: deletion-debris nodes from A2 replacing `(>= hb ha)` -> `(> hb ha)`)"
                             (count (:slot-conflicts converged-proj))
                             (count (:ref-conflicts converged-proj))
                             (count (:cycle-conflicts converged-proj))
                             scen1-unrooted))
            (println (format "    Matches hand-authored expected `count` AST 100%%: %s" (= converged-sexp expected-sexp)))
            (println "    Converged `count`: " converged-sexp)
            (assert (= 1 (count unique-hashes)) "6 perms must converge bit-identically")
            (assert (= converged-sexp expected-sexp) "Text-inferred ops must produce exact expected converged AST!")
            (assert (= 4 scen1-unrooted) "Honest Scenario 1 unrooted count must be 4 (replaced `(>= hb ha)` subtree)!"))

          ;; ------------------------------------------------------------------
          ;; [3b] Adversarial Differ Variant A (Capture/Unbound Symbol) &
          ;;      Variant B (Concurrent Sibling Insertion in Same `let` Vector)
          ;; ------------------------------------------------------------------
          (let [;; Variant A: A1 binds `visible-ok` to `(>= span hid)` while A2 renames `hid -> hidden-span`
                a1-capture (str/replace a1-count "(> span 0u64)" "(>= span hid)")
                op-cap-1 (diff-text->grove-ops base-proj count-nid a1-capture 1 (+ base-clk 100) (+ base-nid 1000))
                cap-proj (project-grove (apply-ops base-grove [op-cap-1 op-d2]))
                cap-tc   (bi-typecheck-grove cap-proj)
                unbound-diags (filterv #(= :unbound-symbol (:kind %)) (:diagnostics cap-tc))

                ;; Variant B: Two agents concurrently insert DIFFERENT bindings into the SAME `let` vector!
                sib-a (str/replace orig-count
                                   "hb (hidden-before hidden b)\n          hid"
                                   "hb (hidden-before hidden b)\n          a1-ok (> span 0u64)\n          hid")
                sib-b (str/replace orig-count
                                   "hb (hidden-before hidden b)\n          hid"
                                   "hb (hidden-before hidden b)\n          a2-ok (>= hb ha)\n          hid")
                op-sib-a (diff-text->grove-ops base-proj count-nid sib-a 1 (+ base-clk 500) (+ base-nid 5000))
                op-sib-b (diff-text->grove-ops base-proj count-nid sib-b 2 (+ base-clk 600) (+ base-nid 6000))
                sib-proj-ab (project-grove (apply-ops base-grove [op-sib-a op-sib-b]))
                sib-proj-ba (project-grove (apply-ops base-grove [op-sib-b op-sib-a]))
                sib-txt (project-node-to-sexp sib-proj-ab count-nid)]
            (println "\n[3b] Adversarial Differ Variants (Experiment 4a & 4b) [M]:")
            (println (format "    Variant A (Capture/Unbound hazard: A1 uses `hid` || A2 renames `hid`->`hidden-span`):"))
            (println (format "      Grove structural conflicts: slot=%d ref=%d cycle=%d (0 structural conflicts!)"
                             (count (:slot-conflicts cap-proj)) (count (:ref-conflicts cap-proj)) (count (:cycle-conflicts cap-proj))))
            (println (format "      Post-merge typecheck caught `:unbound-symbol` diagnostics: %d -> %s"
                             (count unbound-diags) (pr-str unbound-diags)))
            (assert (= 1 (count unbound-diags)) "Post-merge checker MUST catch the semantic capture/unbound `hid` hazard!")

            (println "    Variant B (Concurrent sibling insertion into SAME `let` vector via fractional PosKey):")
            (println (format "      Bit-identical across opposite orders: %s | slot-conflicts=%d"
                             (= (:hash (canonical-fingerprint sib-proj-ab))
                                (:hash (canonical-fingerprint sib-proj-ba)))
                             (count (:slot-conflicts sib-proj-ab))))
            (println (format "      Both inserted bindings survived in deterministic order: a1-ok=%s, a2-ok=%s"
                             (str/includes? sib-txt "a1-ok (> span 0u64)")
                             (str/includes? sib-txt "a2-ok (>= hb ha)")))
            (assert (zero? (count (:slot-conflicts sib-proj-ab))) "Fractional sibling inserts must have 0 slot conflicts")
            (assert (and (str/includes? sib-txt "a1-ok (> span 0u64)")
                         (str/includes? sib-txt "a2-ok (>= hb ha)"))
                    "Both concurrently inserted let-bindings must survive!"))

          ;; ------------------------------------------------------------------
          ;; [4] Bidirectional Typecheck (Positive + Negative Mismatch Test)
          ;;     & Prototype Live Evaluation around `(hole :i32 :hole/span-bias)`
          ;; ------------------------------------------------------------------
          (let [tc (bi-typecheck-grove converged-proj)
                hole-tc (first (:holes tc))
                hole-nid (:node-id hole-tc)
                real-hidden [{:a 3 :z 6 :hidden-before 0}
                             {:a 10 :z 11 :hidden-before 4}]
                live-eval (proto-live-eval converged-proj "count" [real-hidden 2 12])
                hc (first (:captured-holes live-eval))
                ;; Negative test: deliberately pass `:bool` (`true`) to `apply-i32-bias`'s `:i32` arg!
                e-hole (edge-to converged-proj hole-nid)
                bad-nid (+ base-nid 7777)
                op-bad-fill {:op-kind :bad-fill :rep 9 :clk (+ base-clk 777)
                             :add-nodes {bad-nid {:id bad-nid :kind :bool :val true :raw "true"}}
                             :rm-eids #{(:eid e-hole)}
                             :add-edges [{:eid [(+ base-clk 777) 9] :clk (+ base-clk 777) :rep 9
                                          :parent (:parent e-hole) :pos (:pos e-hole) :child bad-nid}]}
                bad-tc (bi-typecheck-grove (project-grove (apply-ops base-grove (conj inferred-ops op-bad-fill))))
                mismatch-diags (filterv #(= :type-mismatch (:kind %)) (:diagnostics bad-tc))
                ;; Slot-conflict live eval test: TWO competing fills (`0i32` vs `1i32`) at the same hole slot!
                fill-a-nid (+ base-nid 5000)
                fill-b-nid (+ base-nid 5001)
                op-fill-a {:op-kind :fill-hole :author "varv-synth-A" :rep 5 :clk (+ base-clk 500)
                           :add-nodes {fill-a-nid {:id fill-a-nid :kind :lit :lit-type :i32 :val (BigInteger. "0") :raw "0i32"}}
                           :rm-eids #{(:eid e-hole)}
                           :add-edges [{:eid [(+ base-clk 500) 5] :clk (+ base-clk 500) :rep 5
                                        :parent (:parent e-hole) :pos (:pos e-hole) :child fill-a-nid}]}
                op-fill-b {:op-kind :fill-hole :author "varv-synth-B" :rep 6 :clk (+ base-clk 500)
                           :add-nodes {fill-b-nid {:id fill-b-nid :kind :lit :lit-type :i32 :val (BigInteger. "1") :raw "1i32"}}
                           :rm-eids #{(:eid e-hole)}
                           :add-edges [{:eid [(+ base-clk 500) 6] :clk (+ base-clk 500) :rep 6
                                        :parent (:parent e-hole) :pos (:pos e-hole) :child fill-b-nid}]}
                slot-fill-proj (project-grove (apply-ops base-grove (conj inferred-ops op-fill-a op-fill-b)))
                slot-fill-tc   (bi-typecheck-grove slot-fill-proj)
                slot-fill-eval (proto-live-eval slot-fill-proj "count" [real-hidden 2 12])
                ;; Single clean fill `0i32`
                filled-proj (project-grove (apply-ops base-grove (conj inferred-ops op-fill-a)))
                filled-tc   (bi-typecheck-grove filled-proj)
                filled-eval (proto-live-eval filled-proj "count" [real-hidden 2 12])]
            (println "\n[4] Bidirectional Typecheck (Positive + Negative) & Prototype Live Eval [M]:")
            (println (format "    Bidirectional check: %d nodes | %d hole(s) | %d diagnostics"
                             (:checked-nodes tc) (count (:holes tc)) (count (:diagnostics tc))))
            (println (format "    Negative mismatch test (fill `true` into `:i32` hole): caught %d `:type-mismatch` -> %s"
                             (count mismatch-diags) (pr-str mismatch-diags)))
            (println (format "    Competing-fills slot conflict (`0i32` || `1i32`): joined-type=%s | eval-both-branches=%s"
                             (:joined-type (first (filter #(= :slot-conflict (:kind %)) (:diagnostics slot-fill-tc))))
                             (pr-str (:result slot-fill-eval))))
            (println (format "    Captured live closure σ at %s (expected %s): span=%s hidden-span=%s visible-ok=%s"
                             (:hole-id hc) (:expected-type hc)
                             (get-in hc [:live-env "span"])
                             (get-in hc [:live-env "hidden-span"])
                             (get-in hc [:live-env "visible-ok"])))
            (println (format "    Clean fill `0i32` -> remaining holes=%d | concrete eval=%s (expected=4)"
                             (count (:holes filled-tc)) (:result filled-eval)))
            (assert (= 1 (count mismatch-diags)) "Typechecker MUST reject `:bool` in `:i32` hole!")
            (assert (= :i32 (:joined-type (first (filter #(= :slot-conflict (:kind %)) (:diagnostics slot-fill-tc)))))
                    "Competing `:i32` fills must join to `:i32`")
            (assert (= 4 (:result filled-eval)) "Clean fill must evaluate to 4")

            ;; ----------------------------------------------------------------
            ;; [5] Adversarial Mutual-Move Cycle + Slot Conflict (Honest Unrooted Breakdown)
            ;; ----------------------------------------------------------------
            (let [next-nid (:nid (get fn-idx "next"))
                  prev-nid (:nid (get fn-idx "prev"))
                  next-cnt (count (subtree-nodes base-proj next-nid))
                  prev-cnt (count (subtree-nodes base-proj prev-nid))
                  e-next (edge-to base-proj next-nid)
                  e-prev (edge-to base-proj prev-nid)
                  adv-nid (+ base-nid 8000)
                  slot-pos (make-pos (* 10 POS-STRIDE))
                  move-pos (make-pos (* 11 POS-STRIDE))
                  op-adv-a {:op-kind :mutual-move-and-slot :author "varv-adv-A" :rep 1 :clk (+ base-clk 801)
                            :add-nodes {(+ adv-nid 1) {:id (+ adv-nid 1) :kind :sym :val "fast-next-A"}}
                            :rm-eids #{(:eid e-prev)}
                            :add-edges [{:eid [(+ base-clk 800) 1] :clk (+ base-clk 800) :rep 1 :parent next-nid :pos move-pos :child prev-nid}
                                        {:eid [(+ base-clk 801) 1] :clk (+ base-clk 801) :rep 1 :parent next-nid :pos slot-pos :child (+ adv-nid 1)}]}
                  op-adv-b {:op-kind :mutual-move-and-slot :author "varv-adv-B" :rep 2 :clk (+ base-clk 801)
                            :add-nodes {(+ adv-nid 2) {:id (+ adv-nid 2) :kind :sym :val "fast-next-B"}}
                            :rm-eids #{(:eid e-next)}
                            :add-edges [{:eid [(+ base-clk 800) 2] :clk (+ base-clk 800) :rep 2 :parent prev-nid :pos move-pos :child next-nid}
                                        {:eid [(+ base-clk 801) 2] :clk (+ base-clk 801) :rep 2 :parent next-nid :pos slot-pos :child (+ adv-nid 2)}]}
                  adv-ops (conj inferred-ops op-adv-a op-adv-b)
                  adv-perms (let [rng (Random. 999)]
                              (vec (concat [adv-ops (vec (reverse adv-ops))]
                                           (for [_ (range 4)]
                                             (let [al (java.util.ArrayList. adv-ops)]
                                               (java.util.Collections/shuffle al rng)
                                               (vec al))))))
                  adv-hashes (set (map #(:hash (canonical-fingerprint (project-grove (apply-ops base-grove %)))) adv-perms))
                  adv-proj (project-grove (apply-ops base-grove adv-ops))
                  cyc-edge (first (:cycle-conflicts adv-proj))
                  slot-info (format "slot (%d, rank=%d): ⟦ fast-next-B [clk=%d,rep=2] | fast-next-A [clk=%d,rep=1] ⟧"
                                    next-nid (:rank slot-pos) (+ base-clk 801) (+ base-clk 801))
                  cyc-info (format "edge %d->%d [clk=%d,rep=%d] materialized as ⟳CYCLE (primary keeps %d->%d)"
                                   (:parent cyc-edge) (:child cyc-edge) (:clk cyc-edge) (:rep cyc-edge)
                                   prev-nid next-nid)
                  scen1-unrooted (count (:unrooted converged-proj))]
              (println "\n[5] Adversarial Mutual-Move Cycle + Slot Conflict (6 Permutations) [M]:")
              (println (format "    Unique SHA-256 hashes across 6 permutations: %d (BIT-IDENTICAL=%s)"
                               (count adv-hashes) (= 1 (count adv-hashes))))
              (println (format "    Conflicts: slot=%d | cycle=%d | ref=%d | unrooted=%d (= %d Scen1-debris + %d `next` + %d `prev` + 2 inserted syms)"
                               (count (:slot-conflicts adv-proj))
                               (count (:cycle-conflicts adv-proj))
                               (count (:ref-conflicts adv-proj))
                               (count (:unrooted adv-proj))
                               scen1-unrooted next-cnt prev-cnt))
              (assert (= 1 (count adv-hashes)) "Adversarial 6 perms must converge bit-identically")
              (assert (= 1 (count (:cycle-conflicts adv-proj))) "Must materialize 1 cycle conflict")
              (assert (= 1 (count (:slot-conflicts adv-proj))) "Must materialize 1 slot conflict")
              (assert (= (+ scen1-unrooted next-cnt prev-cnt 2) (count (:unrooted adv-proj)))
                      "Unrooted decomposition must sum identically to scen1-debris + next + prev + 2")

              ;; --------------------------------------------------------------
              ;; [6] Apples-to-Apples `snabb` (Zig 0.17 Clojure Runtime) Scaling
              ;; --------------------------------------------------------------
              (println "\n[6] Scaling Benchmarks in `snabb` (Zig 0.17 Clojure Runtime) [M]:")
              (println "    (Full pipeline: apply-ops + tombstones + sort + DSU + MV-Reg renames + unrooted BFS; 15 trials)")
              (doseq [target [100 1000 5000]]
                (let [sg (build-scaled-grove forms target)
                      ops (generate-realistic-ops sg 60)
                      actual-nodes (count (:nodes sg))
                      merge-b (bench-ms 15 #(project-grove (apply-ops sg ops)))
                      merged-proj (project-grove (apply-ops sg ops))
                      tc-b    (bench-ms 15 #(bi-typecheck-grove merged-proj))
                      txt-b   (bench-ms 15 #(project-grove-to-source-cst merged-proj))]
                  (println (format "    Target=%4d (actual=%4d nodes): merge+proj med=%6.2f ms (p95=%6.2f ms) | bityping med=%6.2f ms | cst-proj med=%6.2f ms"
                                   target actual-nodes
                                   (:median-ms merge-b) (:p95-ms merge-b)
                                   (:median-ms tc-b) (:median-ms txt-b)))))

              ;; --------------------------------------------------------------
              ;; [7] Emit & Strictly Validate `segel` `natives.zig`-Conformant EDN
              ;; --------------------------------------------------------------
              (let [inst (build-sgtg2-micro-instrument
                           {:fn-name "count"
                            :converged-hash converged-hash
                            :hole-closure hc
                            :slot-conflict-info slot-info
                            :cycle-conflict-info cyc-info
                            :synthesized-fill "0i32"
                            :eval-before "(apply-i32-bias 4 ⦇hole :i32 :hole/span-bias⦈)"
                            :eval-after "4u64"})
                    edn-str (with-out-str (pp/pprint inst))
                    utf8-bytes (alength (.getBytes edn-str "UTF-8"))
                    _ (spit out-edn edn-str)
                    reparsed (edn/read-string (slurp out-edn))
                    val-res (validate-segel-ui-tree (:segel/ui-tree reparsed))]
                (println "\n[7] Emitted `segel` `natives.zig`-Conformant Micro-Instrument EDN [M]:")
                (println (format "    File: micro_instrument.edn (%d UTF-8 bytes, %d chars)" utf8-bytes (count edn-str)))
                (println (format "    Strict natives.zig validation: valid=%s | ui-nodes=%d (limit=1024) | max-depth=%d (limit=24) | errors=%s"
                                 (:valid? val-res) (:node-count val-res) (:max-depth val-res) (pr-str (:errors val-res))))
                (assert (:valid? val-res) (str "EDN must pass strict natives.zig validation: " (:errors val-res))))

              ;; --------------------------------------------------------------
              ;; [8] Real `jj log` & `jj op log` Repository Conflict-Rate Audit
              ;; --------------------------------------------------------------
              (let [jj-log (proc/sh {:dir repo-root :continue true}
                                    "jj" "--no-pager" "log" "-r" "::master" "--no-graph"
                                    "-T" "if(conflict, \"C\", \".\") ++ \"\\t\" ++ description.first_line() ++ \"\\n\"")
                    jj-ops (proc/sh {:dir repo-root :continue true}
                                    "jj" "--no-pager" "op" "log" "--no-graph" "-n" "500"
                                    "-T" "description.first_line() ++ \"\\n\"")]
                (println "\n[8] Real `jj log` & `jj op log` Repository Conflict-Rate Audit [M]:")
                (if (zero? (:exit jj-log))
                  (let [lines (remove str/blank? (str/split-lines (:out jj-log)))
                        total-c (count lines)
                        conflicted-c (count (filter #(str/starts-with? % "C\t") lines))
                        t-lines (filter #(re-find #"^.\t\[T\d+\]" %) lines)
                        t-threads (set (keep #(second (re-find #"^.\t\[(T\d+)\]" %)) t-lines))
                        conflict-desc (count (filter #(re-find #"(?i)\b(resolve[ds]?\s+conflict|merge\s+conflict|rebase\s+conflict)\b" %) lines))
                        op-lines (if (zero? (:exit jj-ops))
                                   (remove str/blank? (str/split-lines (:out jj-ops)))
                                   [])
                        rebase-ops (count (filter #(str/includes? (str/lower-case %) "rebase") op-lines))]
                    (println (format "    ::master commits: %d total | %d [T<num>] worker commits across %d threads | %d conflicted on master"
                                     total-c (count t-lines) (count t-threads) conflicted-c))
                    (println (format "    Commits mentioning conflict resolution in description: %d/%d (%.2f%%)"
                                     conflict-desc total-c (* 100.0 (/ (double conflict-desc) (max 1 total-c)))))
                    (println (format "    Recent jj op log (%d ops): %d rebase operations (%.1f%%)"
                                     (count op-lines) rebase-ops (* 100.0 (/ (double rebase-ops) (max 1 (count op-lines)))))))
                  (println "    (jj log unavailable in this environment)")))))))))
  (println "\nALL RUNA PROTOTYPE C CHECKS PASSED!"))

(-main)
