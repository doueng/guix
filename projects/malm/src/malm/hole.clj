(ns malm.hole
  "Standalone typed-hole inspector for pure ^:total Malm functions.

  Given a `.malm` source containing `(hole :type :hole/id)` (or `(hole Type :hole/id)`)
  and concrete example arguments, delegates static typechecking to `malm.check` and
  non-hole execution to `malm.interp/ev`, returning static typing context Gamma,
  expected hole type, live runtime closure sigma, and enclosing `:ensures` contracts."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.expand :as x]
            [malm.interp :as interp]
            [malm.read :as r]))

;; Avoid requiring malm.core so CLI startup skips malm.emit (Zig codegen).
(defn- load-imported-module [dir rel-path counter]
  (let [p (str (fs/normalize (fs/path dir rel-path)))
        _ (when (contains? c/*loading-paths* p)
            (throw (ex-info (str "cyclic module import: " p) {:malm/error :E222 :span [0 0]})))
        s (try (slurp p)
               (catch Exception _
                 (throw (ex-info (str "cannot read imported module " p) {:malm/error :E301 :span [0 0]}))))
        parent (str (or (fs/parent p) "."))]
    (binding [c/*source-dir* parent
              c/*load-module* load-imported-module
              c/*loading-paths* (conj c/*loading-paths* p)]
      (try (-> s r/read-all x/expand-all (c/check-program {:require-main? false :module? true :counter counter}))
           (catch clojure.lang.ExceptionInfo x
             (let [d (ex-data x)]
               (throw (if (and (:malm/error d) (not (:malm/file d)))
                        (ex-info (ex-message x) (assoc d :malm/file p :malm/source s) x)
                        x))))))))

(defn- checked-library [s dir]
  (binding [c/*source-dir* (or dir ".")
            c/*load-module* load-imported-module]
    (-> s r/read-all x/expand-all (c/check-program {:require-main? false}))))

(defn- malm-errors [file s ex]
  (let [d (ex-data ex)
        file (:malm/file d file)
        s (:malm/source d s)]
    (vec (for [e (or (:malm/errors d) [(assoc d :message (ex-message ex))])
               :let [{:keys [malm/error span]} e
                     [l col] (r/line-col s (first span))]]
           (cond-> {:code error :message (:message e) :file file :line l :col col :span span}
             (:fn e) (assoc :fn (:fn e)))))))

(defn- explain-malm [file s ex]
  (str/join "\n" (for [{:keys [code message file line col]} (malm-errors file s ex)]
                    (str file ":" line ":" col ": error " (name code) ": " message))))

(def ^:private hole-sentinel-prefix "__malm_hole_")

(defn- hole-form?
  "True when read-AST node N is `(hole <type> <id>)`."
  [n]
  (and (= :list (:k n))
       (= 3 (count (:items n)))
       (= :sym (:k (first (:items n))))
       (= "hole" (:v (first (:items n))))))

(defn- type-node->tag-text
  "Convert a hole's type argument (`:i32`, `RowSpan`, `(slice u8)`, `(? u64)`) to Malm tag text."
  [tn]
  (cond
    (= :kw (:k tn)) (:v tn)
    (= :sym (:k tn)) (:v tn)
    (= :list (:k tn)) (or (r/type-text tn)
                          (throw (ex-info (str "invalid hole type " (r/print-node tn))
                                          {:malm/error :E206 :span (or (:span tn) [0 0])})))
    :else (throw (ex-info (str "invalid hole type " (r/print-node tn))
                          {:malm/error :E206 :span (or (:span tn) [0 0])}))))

(defn- type-node->malm-ast
  "Convert a hole's type argument into a node accepted by `(zeroes T)` in `malm.check`."
  [tn]
  (if (= :kw (:k tn))
    {:k :sym :v (:v tn) :span (:span tn)}
    tn))

(defn- hole-id-keyword [id-node]
  (case (:k id-node)
    :kw (keyword (:v id-node))
    :sym (keyword (:v id-node))
    (throw (ex-info (str "hole id must be a keyword or symbol, got " (r/print-node id-node))
                    {:malm/error :E207 :span (or (:span id-node) [0 0])}))))

(defn- rewrite-holes
  "Replaces each `(hole T :id)` in expanded read-AST FORMS with a call to a unique synthetic
  `^:total` sentinel function returning `(zeroes T)` so `malm.check` verifies full program types
  and infers exact Gamma without modifying `malm.check`."
  [src forms]
  (let [holes (atom [])
        cur-fn (atom nil)
        bind-names (atom {})]
    (letfn [(record-bind-name! [s]
              ;; Reverse map from Zig identifier back to source hyphenated name for readable Gamma/sigma.
              (let [z (str/replace s "-" "_")]
                (swap! bind-names assoc z s)))
            (walk [n]
              (cond
                (hole-form? n)
                (let [[_ t-node id-node] (:items n)
                      idx (count @holes)
                      sentinel (str hole-sentinel-prefix idx "__")
                      tag-txt (type-node->tag-text t-node)
                      hid (hole-id-keyword id-node)
                      span (or (:span n) [0 0])
                      [line col] (r/line-col src (first span))]
                  (swap! holes conj {:index idx
                                     :sentinel sentinel
                                     :id hid
                                     :tag-text tag-txt
                                     :type-ast (type-node->malm-ast t-node)
                                     :fn-name @cur-fn
                                     :span span
                                     :line line
                                     :col col})
                  {:k :list
                   :items [{:k :sym :v sentinel :span span}]
                   :span span})

                (= :list (:k n))
                (let [[h & more] (:items n)
                      op (when (= :sym (:k h)) (:v h))]
                  (cond
                    (= op "defn")
                    (let [nm-node (first more)
                          fn-name (when (= :sym (:k nm-node)) (:v nm-node))
                          prev @cur-fn]
                      (reset! cur-fn fn-name)
                      (when (and (>= (count more) 2) (= :vec (:k (second more))))
                        (doseq [p (:items (second more))]
                          (when (= :sym (:k p)) (record-bind-name! (:v p)))))
                      (let [out (update n :items #(mapv walk %))]
                        (reset! cur-fn prev)
                        out))

                    (#{"let" "let-mut" "loop"} op)
                    (do
                      (when (and (seq more) (= :vec (:k (first more))))
                        (doseq [[k _] (partition 2 (:items (first more)))]
                          (when (= :sym (:k k)) (record-bind-name! (:v k)))))
                      (update n :items #(mapv walk %)))

                    (= op "if-some")
                    (do
                      (when (and (seq more) (= :vec (:k (first more))) (= :sym (:k (first (:items (first more))))))
                        (record-bind-name! (:v (first (:items (first more))))))
                      (update n :items #(mapv walk %)))

                    (= op "for-range")
                    (do
                      (when (and (seq more) (= :vec (:k (first more))) (= :sym (:k (first (:items (first more))))))
                        (record-bind-name! (:v (first (:items (first more))))))
                      (update n :items #(mapv walk %)))

                    :else
                    (update n :items #(mapv walk %))))

                (:items n)
                (update n :items #(mapv walk %))

                :else n))]
      (let [rewritten (mapv walk forms)
            sentinels (mapv (fn [{:keys [sentinel tag-text type-ast span]}]
                              {:k :list
                               :span span
                               :items [{:k :sym :v "defn" :span span}
                                       {:k :sym :v sentinel :tag tag-text :flags ["total"] :span span}
                                       {:k :vec :items [] :span span}
                                       {:k :list :items [{:k :sym :v "zeroes" :span span} type-ast] :span span}]})
                            @holes)]
        {:forms (into sentinels rewritten)
         :holes @holes
         :bind-names @bind-names}))))

(defn- zig->source-name
  "Map `malm.check`'s uniquified Zig identifier (`rem_to_end_15`) back to the Malm source name."
  [bind-names z]
  (or (get bind-names z)
      (when-let [[_ base] (re-matches #"^(.*)_\d+$" z)]
        (or (get bind-names base) (str/replace base "_" "-")))
      (str/replace z "_" "-")))

(defn- collect-static-contexts
  "Walks checked IR of function F to extract exact static Gamma (source-name -> Malm type)
  and checked expected type at each hole sentinel call."
  [f hole-by-sentinel bind-names]
  (let [param-names (into bind-names (for [[z _ s] (:params f)] [z s]))
        init-gamma (into (sorted-map) (for [[z ty s] (:params f)] [s ty]))
        found (atom {})]
    (letfn [(walk [e gamma]
              (when (map? e)
                (case (:op e)
                  :call
                  (do
                    (when-let [h (get hole-by-sentinel (:fn e))]
                      (swap! found assoc (:sentinel-z h)
                             {:gamma gamma
                              :expected-type (:ty e)}))
                    (doseq [a (:args e)] (walk a gamma)))

                  (:let :let-mut :loop)
                  (let [g2 (reduce (fn [g [z ty init]]
                                     (walk init g)
                                     (assoc g (zig->source-name param-names z) ty))
                                   gamma (:binds e))]
                    (walk (:body e) g2))

                  :for
                  (do
                    (walk (:lo e) gamma)
                    (walk (:hi e) gamma)
                    (walk (:body e) (assoc gamma (zig->source-name param-names (:z e)) (:ty (:lo e)))))

                  :if
                  (do (walk (:c e) gamma) (walk (:a e) gamma) (walk (:b e) gamma))

                  :if-some
                  (do
                    (walk (:e e) gamma)
                    (let [inner-ty (if (c/opt? (:ty (:e e))) (second (:ty (:e e))) (:ty (:e e)))]
                      (walk (:a e) (assoc gamma (zig->source-name param-names (:z e)) inner-ty)))
                    (walk (:b e) gamma))

                  :do
                  (do
                    (doseq [s (:stmts e)] (walk s gamma))
                    (walk (:ret e) gamma))

                  :match
                  (do
                    (walk (:e e) gamma)
                    (doseq [[tag branch] (:cases e)]
                      (let [z (get (:binds e) tag)]
                        (walk branch (if z
                                       (assoc gamma (zig->source-name param-names z) (:ty branch))
                                       gamma)))))

                  :block (walk (:body e) gamma)
                  :break (walk (:v e) gamma)
                  :defer (walk (:body e) gamma)
                  :on-err (walk (:body e) gamma)
                  :prim (doseq [a (:args e)] (walk a gamma))
                  :recur (doseq [a (:args e)] (walk a gamma))
                  (:as :trunc :field :len :some :try :nan? :prove :consume :cref :aget-ref :free :alloc)
                  (do (when (:e e) (walk (:e e) gamma))
                      (when (:v e) (walk (:v e) gamma))
                      (when (:n e) (walk (:n e) gamma)))
                  (:or-else :with :arr-repeat)
                  (do (when (:e e) (walk (:e e) gamma))
                      (when (:v e) (walk (:v e) gamma)))
                  (:struct-lit :arr-lit :simd-vec :simd-fma :gpu-dot :gpu-clamp :gpu-mix :gpu-smoothstep)
                  (doseq [a (:args e)] (walk a gamma))
                  (:sget :aget)
                  (do (walk (:arr e) gamma) (walk (:idx e) gamma))
                  :aset
                  (do (walk (:arr e) gamma) (walk (:idx e) gamma) (walk (:v e) gamma))
                  :subslice
                  (do (walk (:s e) gamma) (walk (:lo e) gamma) (walk (:hi e) gamma))
                  :set
                  (do (doseq [step (:path e)] (when (:idx step) (walk (:idx step) gamma)))
                      (walk (:v e) gamma))
                  nil)))]
      (walk (:body f) init-gamma)
      {:contexts @found :name-map param-names})))

(defn- contains-hole?
  "True when checked IR expression E contains a call to any hole sentinel (or to a function
  whose body contains one)."
  [e hole-sentinels hole-fns]
  (boolean
    (some (fn [x]
            (and (map? x)
                 (= :call (:op x))
                 (or (contains? hole-sentinels (:fn x))
                     (contains? hole-fns (:fn x)))))
          (tree-seq coll? seq e))))

(defn- indet? [v]
  (and (map? v) (true? (:malm.hole/indet v))))

(defn- pretty-val
  "Converts `malm.interp` struct field strings (`\"f_head\"`) back to source keywords (`:head`)."
  [fz->kw v]
  (cond
    (map? v)
    (if (every? string? (keys v))
      (into (sorted-map) (for [[k val] v]
                           [(get fz->kw k (keyword (str/replace k #"^f_" "")))
                            (pretty-val fz->kw val)]))
      v)
    (vector? v) (mapv #(pretty-val fz->kw %) v)
    :else v))

(defn- snapshot-env
  "Deref any let-mut cells and map Zig identifiers back to source names."
  [env name-map fz->kw]
  (into (sorted-map)
        (for [[z v] env
              :when (string? z)
              :let [val (if (interp/cell? v) @(::interp/cell v) v)]]
          [(zig->source-name name-map z) (pretty-val fz->kw val)])))

(defn- ev-spine
  "Evaluates IR expression E, delegating every hole-free subtree directly to `malm.interp/ev`
  and only stepping through the spine leading to `(hole ...)` nodes to capture live sigma."
  [prog env e hole-by-sentinel hole-fns name-map fz->kw captures hole-cache]
  (let [hole-sentinels (set (keys hole-by-sentinel))
        has-hole? (fn [ex]
                    (let [hit (get @hole-cache ex ::miss)]
                      (if (not= hit ::miss)
                        hit
                        (let [v (contains-hole? ex hole-sentinels hole-fns)]
                          (swap! hole-cache assoc ex v)
                          v))))
        step (fn [en ex] (ev-spine prog en ex hole-by-sentinel hole-fns name-map fz->kw captures hole-cache))]
    (if-not (has-hole? e)
      (interp/ev prog env e)
      (case (:op e)
        :call
        (if-let [h (get hole-by-sentinel (:fn e))]
          (let [snap (snapshot-env env name-map fz->kw)]
            (swap! captures update (:sentinel-z h) (fnil conj []) snap)
            {:malm.hole/indet true
             :hole-id (:id h)
             :expected-type (:ty e)})
          (let [callee (get (:by-z prog) (:fn e))
                args (mapv #(step env %) (:args e))]
            (if (some indet? args)
              {:malm.hole/indet true :op :call :fn (:name callee) :args args}
              (let [cvals (into {} (for [[z a] (:cbind e)] [z (interp/cparam-val env a)]))
                    cenv (merge cvals (zipmap (map first (:params callee)) args))]
                (doseq [req (:requires callee)]
                  (when-not (interp/ev prog cenv req) (interp/trap :precondition)))
                (step cenv (:body callee))))))

        :let
        (let [env' (reduce (fn [cur [z _ init]] (assoc cur z (step cur init))) env (:binds e))]
          (step env' (:body e)))

        :let-mut
        (let [env' (reduce (fn [cur [z _ init]] (assoc cur z {::interp/cell (atom (step cur init))})) env (:binds e))]
          (step env' (:body e)))

        :if
        (let [cv (step env (:c e))]
          (if (indet? cv)
            {:malm.hole/indet true :op :if :cond cv
             :then (step env (:a e))
             :else (step env (:b e))}
            (if cv (step env (:a e)) (step env (:b e)))))

        :if-some
        (let [v (step env (:e e))]
          (cond
            (indet? v) {:malm.hole/indet true :op :if-some :val v}
            (nil? v) (step env (:b e))
            :else (step (assoc env (:z e) v) (:a e))))

        :do
        (do
          (doseq [s (:stmts e)] (step env s))
          (step env (:ret e)))

        :loop
        (let [env0 (reduce (fn [cur [z _ init]] (assoc cur z (step cur init))) env (:binds e))
              mx (or (:max e) 10000)]
          (loop [cur env0, iters 0]
            (let [r (step cur (:body e))]
              (if (and (interp/recur-signal? r) (= (:id e) (::interp/recur r)))
                (if (>= iters mx)
                  (interp/trap :bound)
                  (recur (into cur (map (fn [[z] v] [z v]) (:binds e) (::interp/args r))) (inc iters)))
                r))))

        :recur
        {::interp/recur (:id e)
         ::interp/args (mapv #(step env %) (:args e))}

        :prim
        (let [f (:f e)]
          (case f
            "and"
            (let [a (step env (first (:args e)))]
              (cond (indet? a) {:malm.hole/indet true :op :and :args [a]}
                    a (step env (second (:args e)))
                    :else false))
            "or"
            (let [a (step env (first (:args e)))]
              (cond (indet? a) {:malm.hole/indet true :op :or :args [a]}
                    a true
                    :else (step env (second (:args e)))))
            "not"
            (let [a (step env (first (:args e)))]
              (if (indet? a) {:malm.hole/indet true :op :not :arg a} (not a)))
            (let [vs (mapv #(step env %) (:args e))]
              (if (some indet? vs)
                {:malm.hole/indet true :op (keyword f) :args vs}
                (let [lit-args (mapv (fn [a v] {:op :lit :v v :ty (:ty a)}) (:args e) vs)]
                  (interp/ev prog env (assoc e :args lit-args)))))))

        (:as :trunc)
        (let [v (step env (:e e))]
          (if (indet? v)
            {:malm.hole/indet true :op (:op e) :to (:ty e) :val v}
            (interp/ev prog env (assoc e :e {:op :lit :v v :ty (:ty (:e e))}))))

        :struct-lit
        (let [vs (mapv #(step env %) (:args e))]
          (if (some indet? vs)
            {:malm.hole/indet true :op :struct-lit :struct (:struct e) :fields (zipmap (:fzs e) vs)}
            (interp/check-struct-inv prog env (:struct e) (zipmap (:fzs e) vs))))

        :field
        (let [sv (step env (:e e))]
          (if (indet? sv)
            {:malm.hole/indet true :op :field :field (:fz e) :target sv}
            (get sv (:fz e))))

        :with
        (let [sv (step env (:e e))
              vv (step env (:v e))]
          (if (or (indet? sv) (indet? vv))
            {:malm.hole/indet true :op :with :field (:fz e) :target sv :val vv}
            (interp/check-struct-inv prog env (:struct e) (assoc sv (:fz e) vv))))

        :some
        (let [v (step env (:v e))]
          (if (indet? v) {:malm.hole/indet true :op :some :val v} v))

        :or-else
        (let [v (step env (:e e))]
          (cond (indet? v) {:malm.hole/indet true :op :or-else :val v}
                (nil? v) (step env (:v e))
                :else v))

        :block
        (try
          (step env (:body e))
          (catch clojure.lang.ExceptionInfo x
            (if (= (:label e) (::interp/break (ex-data x))) (::interp/v (ex-data x)) (throw x))))

        :break
        (let [v (step env (:v e))]
          (throw (ex-info "break" {::interp/break (:label e) ::interp/v v})))

        :arr-lit
        (let [vs (mapv #(step env %) (:args e))]
          (if (some indet? vs) {:malm.hole/indet true :op :arr-lit :elems vs} vs))

        :match
        (let [v (step env (:e e))]
          (if (indet? v)
            {:malm.hole/indet true :op :match :target v}
            (let [[tag payload] (case (:kind e)
                                  :union v
                                  :err-union (if (contains? v ::interp/err) ["err" (::interp/err v)] ["ok" (::interp/ok v)])
                                  [v nil])
                  z (get (:binds e) tag)
                  branch (some (fn [[k b]] (when (= k tag) b)) (:cases e))]
              (step (cond-> env z (assoc z payload)) branch))))

        (interp/ev prog env e)))))

(defn coerce-arg
  "Coerces user-supplied EDN argument V to `malm.interp`'s runtime representation for Malm type T
  (struct maps with keyword or hyphenated keys -> Zig field strings, strings -> u8 byte vectors)."
  [checked t v]
  (cond
    (nil? v) nil
    (c/opt? t) (coerce-arg checked (second t) v)
    (c/slice? t)
    (let [et (second t)]
      (cond
        (and (= et :u8) (string? v)) (mapv #(bit-and (int %) 0xff) v)
        (sequential? v) (mapv #(coerce-arg checked et %) v)
        :else v))
    (contains? (:struct-map checked) t)
    (let [st (get (:struct-map checked) t)
          field-lookup (into {} (for [[fnm fz fty] (:fields st)
                                      k [fnm fz (keyword fnm) (keyword fz)]]
                                  [k [fz fty]]))]
      (if (map? v)
        (let [coerced (reduce-kv (fn [acc k val]
                                   (if-let [[fz fty] (get field-lookup k)]
                                     (assoc acc fz (coerce-arg checked fty val))
                                     (assoc acc (if (keyword? k) (name k) (str k)) val)))
                                 {}
                                 v)]
          ;; Fill defaults for omitted fields if the struct defines defaults
          (into (interp/zero-val checked t) coerced))
        v))
    (contains? (:array-map checked) t)
    (let [et (:elem (get (:array-map checked) t))]
      (if (sequential? v) (mapv #(coerce-arg checked et %) v) v))
    (contains? (:enum-map checked) t)
    (if (keyword? v) (name v) v)
    :else v))

(defn- format-contract-clause [idx cl]
  {:name (or (:clause-name cl) (str "clause-" idx))
   :expr (or (:clause-text cl) (pr-str cl))})

(defn- substitute-fill-in-source
  "Replaces the target `(hole ...)` in SRC with FILL-EXPR text for `--fill` verification."
  [src hole fill-expr]
  (let [[s e] (:span hole)]
    (str (subs src 0 s) fill-expr (subs src e))))

(defn inspect-source
  "Inspect typed holes in Malm source text SRC.
  OPTS: {:file str :dir str :fn str? :args [...] :fill str? :hole-id kw?}.
  Returns structured EDN map with :ok, :fn, :total?, :requires, :ensures, :holes, :result."
  [src {:keys [file dir fn-name args fill hole-id] :or {file "<source>" dir "."}}]
  (let [t0 (System/nanoTime)]
    (try
      (let [raw-forms (-> src r/read-all x/expand-all)
            {:keys [forms holes bind-names]} (rewrite-holes src raw-forms)]
        (if (empty? holes)
          {:ok false :error :no-hole :file file
           :message "no (hole TYPE :hole/id) form found in source"}
          (let [checked (binding [c/*source-dir* dir
                                  c/*load-module* load-imported-module]
                          (c/check-program forms {:require-main? false}))
                z-by-name (into {} (map (juxt :name :z) (:fns checked)))
                holes (mapv (fn [h] (assoc h :sentinel-z (get z-by-name (:sentinel h) (:sentinel h)))) holes)
                hole-by-sentinel (into {} (map (juxt :sentinel-z identity) holes))
                hole-sentinels (set (keys hole-by-sentinel))
                target-fn-name (or fn-name
                                   (let [fn-names (distinct (keep :fn-name holes))]
                                     (when (= 1 (count fn-names)) (first fn-names))))
                _ (when-not target-fn-name
                    (throw (ex-info (str "multiple functions contain holes; specify --fn ("
                                         (str/join ", " (distinct (keep :fn-name holes))) ")")
                                    {:hole/error :ambiguous-fn})))
                f (first (filter #(= target-fn-name (:name %)) (:fns checked)))
                _ (when-not f
                    (throw (ex-info (str "function not found: " target-fn-name)
                                    {:hole/error :unknown-fn})))
                _ (when-not (:total f)
                    (throw (ex-info (str "function " target-fn-name " is not marked ^:total; malm-hole requires pure ^:total functions")
                                    {:hole/error :not-total})))
                fn-holes (filterv #(= target-fn-name (:fn-name %)) holes)
                hole-fns (set (for [other (:fns checked)
                                    :when (contains-hole? (:body other) hole-sentinels #{})]
                                (:z other)))
                {:keys [contexts name-map]} (collect-static-contexts f hole-by-sentinel bind-names)
                fz->kw (into {} (for [[_ st] (:struct-map checked)
                                      [fnm fz _] (:fields st)]
                                  [fz (keyword fnm)]))
                prog (interp/prepare checked)
                coerced-args (when (some? args)
                               (when (not= (count args) (count (:params f)))
                                 (throw (ex-info (str "arity mismatch for " target-fn-name ": expected "
                                                      (count (:params f)) " args, got " (count args))
                                                 {:hole/error :arity})))
                               (vec (map-indexed (fn [i a]
                                                   (coerce-arg checked (second (nth (:params f) i)) a))
                                                 args)))
                captures (atom {})
                req-results (atom [])
                eval-res
                (when (some? coerced-args)
                  (let [env (zipmap (map first (:params f)) coerced-args)]
                    (doseq [[idx req] (map-indexed vector (:requires f))]
                      (let [ok? (boolean (interp/ev prog env req))]
                        (swap! req-results conj (assoc (format-contract-clause idx req) :passed? ok?))
                        (when-not ok?
                          (throw (ex-info (str "precondition failed: " (or (:clause-name req) (:clause-text req)))
                                          {:hole/error :precondition
                                           :clause (format-contract-clause idx req)})))))
                    (try
                      (let [v (ev-spine prog env (:body f) hole-by-sentinel hole-fns name-map fz->kw captures (atom {}))]
                        {:indeterminate? (indet? v) :value (pretty-val fz->kw v)})
                      (catch clojure.lang.ExceptionInfo x
                        (if-let [k (::interp/trap (ex-data x))]
                          {:trap k}
                          (throw x))))))
                hole-reports
                (mapv (fn [h]
                        (let [ctx (get contexts (:sentinel-z h))
                              hits (get @captures (:sentinel-z h) [])]
                          {:id (:id h)
                           :line (:line h)
                           :col (:col h)
                           :declared-type (keyword (:tag-text h))
                           :expected-type (:expected-type ctx)
                           :reached? (boolean (seq hits))
                           :hit-count (count hits)
                           :gamma (or (:gamma ctx) (sorted-map))
                           :sigma (first hits)
                           :hits hits}))
                      (if (seq fn-holes) fn-holes holes))
                fill-check
                (when (and fill (some? coerced-args))
                  (let [target-h (or (when hole-id (first (filter #(= hole-id (:id %)) holes)))
                                     (first fn-holes)
                                     (first holes))
                        filled-src (substitute-fill-in-source src target-h fill)]
                    (try
                      (let [fchk (checked-library filled-src dir)
                            f-filled (first (filter #(= target-fn-name (:name %)) (:fns fchk)))
                            f-args (vec (map-indexed (fn [i a] (coerce-arg fchk (second (nth (:params f-filled) i)) a)) args))
                            r (interp/call-fn fchk target-fn-name f-args)]
                        (if (contains? r :trap)
                          {:expr fill :ok false :trap (:trap r) :ensures-passed? (not= :postcondition (:trap r))}
                          {:expr fill :ok true :value (:value r) :ensures-passed? true}))
                      (catch clojure.lang.ExceptionInfo x
                        {:expr fill :ok false :error (ex-message x)}))))
                elapsed-ms (/ (double (- (System/nanoTime) t0)) 1e6)]
            (cond-> {:ok true
                     :file file
                     :fn target-fn-name
                     :total? true
                     :params (mapv (fn [[_ ty s]] {:name s :type ty}) (:params f))
                     :ret-type (:ret f)
                     :args args
                     :requires (if (seq @req-results)
                                 @req-results
                                 (vec (map-indexed format-contract-clause (:requires f))))
                     :ensures (vec (map-indexed format-contract-clause (:ensures f)))
                     :holes hole-reports
                     :result eval-res
                     :elapsed-ms (Double/parseDouble (format "%.2f" elapsed-ms))}
              fill-check (assoc :fill-check fill-check)))))
      (catch clojure.lang.ExceptionInfo x
        (let [d (ex-data x)]
          (cond
            (:malm/error d)
            {:ok false
             :error (if (str/starts-with? (name (:malm/error d)) "E1") :parse-error :type-error)
             :file file
             :message (explain-malm file src x)
             :details (malm-errors file src x)}
            (:hole/error d)
            {:ok false :error (:hole/error d) :file file :message (ex-message x) :details (dissoc d :hole/error)}
            :else
            {:ok false :error :internal :file file :message (ex-message x)}))))))

(defn inspect-file
  "Inspect typed holes in Malm source file at PATH."
  [path opts]
  (let [p (str (fs/normalize (fs/absolutize path)))
        src (slurp p)
        dir (str (or (fs/parent p) "."))]
    (inspect-source src (assoc opts :file path :dir dir))))

(defn format-human
  "Render an `inspect-source` result map into concise human-readable terminal output."
  [res]
  (if-not (:ok res)
    (str "malm-hole error (" (name (or (:error res) :unknown)) "): " (:message res))
    (let [sb (StringBuilder.)
          ln (fn [& xs] (.append sb (apply str xs)) (.append sb "\n"))]
      (ln "malm-hole: " (:fn res) " (" (:file res) ") ^:total -> " (pr-str (:ret-type res))
          " [" (:elapsed-ms res) " ms]")
      (when (some? (:args res))
        (ln "  args: " (pr-str (:args res))))
      (when (seq (:requires res))
        (ln "  :requires:")
        (doseq [{:keys [name expr passed?]} (:requires res)]
          (ln "    " name ": " expr (when (some? passed?) (if passed? " [ok]" " [FAIL]")))))
      (when (seq (:ensures res))
        (ln "  :ensures:")
        (doseq [{:keys [name expr]} (:ensures res)]
          (ln "    " name ": " expr)))
      (doseq [{:keys [id line col expected-type reached? hit-count gamma sigma]} (:holes res)]
        (ln "  hole " id " <= " (pr-str expected-type)
            " at line " line ":" col
            " (reached=" reached? ", hits=" hit-count ")")
        (ln "    Gamma (static types):")
        (doseq [[k ty] gamma]
          (ln "      " k " : " (pr-str ty)))
        (if reached?
          (do
            (ln "    sigma (live closure):")
            (doseq [[k v] sigma]
              (ln "      " k " = " (pr-str v))))
          (ln "    sigma (live closure): <not reached>")))
      (when-let [fc (:fill-check res)]
        (ln "  fill " (:expr fc) " => "
            (if (:ok fc)
              (str "ok, value=" (pr-str (:value fc)) " (ensures passed)")
              (str "FAIL: " (or (:trap fc) (:error fc))))))
      (str/trim-newline (.toString sb)))))

(defn parse-cli-args
  "Parse `malm-hole` CLI arguments into {:file :fn-name :args :fill :hole-id :edn?} or {:usage true}."
  [argv]
  (loop [xs (vec argv), pos [], opts {:edn? false}]
    (if-let [a (first xs)]
      (case a
        ("-h" "--help") {:usage true}
        "--edn" (recur (subvec xs 1) pos (assoc opts :edn? true))
        "--fn" (if (< (count xs) 2) {:error "--fn requires a function name"}
                 (recur (subvec xs 2) pos (assoc opts :fn-name (second xs))))
        "--args" (if (< (count xs) 2) {:error "--args requires an EDN vector"}
                   (recur (subvec xs 2) pos (assoc opts :args-raw (second xs))))
        "--fill" (if (< (count xs) 2) {:error "--fill requires a Malm expression"}
                   (recur (subvec xs 2) pos (assoc opts :fill (second xs))))
        "--hole" (if (< (count xs) 2) {:error "--hole requires a hole id"}
                   (recur (subvec xs 2) pos (assoc opts :hole-id (edn/read-string (second xs)))))
        (if (str/starts-with? a "-")
          {:error (str "unknown flag: " a)}
          (recur (subvec xs 1) (conj pos a) opts)))
      (let [file (first pos)
            fn-name (or (:fn-name opts) (second pos))
            args-raw (or (:args-raw opts) (nth pos 2 nil))]
        (cond
          (nil? file) {:usage true}
          :else
          (try
            (let [parsed-args (when args-raw
                                (let [v (edn/read-string args-raw)]
                                  (when-not (vector? v)
                                    (throw (ex-info "--args must be an EDN vector" {})))
                                  v))]
              (assoc opts :file file :fn-name fn-name :args parsed-args))
            (catch Exception e
              {:error (str "invalid --args EDN: " (ex-message e))})))))))

(defn -main [& argv]
  (let [parsed (parse-cli-args argv)]
    (cond
      (:usage parsed)
      (do
        (println "usage: malm-hole FILE [--fn FN] [--args '[arg ...]'] [--fill 'EXPR'] [--hole :hole/id] [--edn]")
        (println "       malm-hole FILE [FN] ['[arg ...]'] [--edn]")
        2)

      (:error parsed)
      (do
        (binding [*out* *err*] (println (str "malm-hole: " (:error parsed))))
        2)

      (not (fs/regular-file? (:file parsed)))
      (do
        (let [err {:ok false :error :io-error :file (:file parsed) :message (str "file not found: " (:file parsed))}]
          (if (:edn? parsed)
            (pp/pprint err)
            (binding [*out* *err*] (println (format-human err)))))
        1)

      :else
      (let [res (inspect-file (:file parsed) parsed)]
        (if (:edn? parsed)
          (pp/pprint res)
          (println (format-human res)))
        (if (:ok res) 0 1)))))
