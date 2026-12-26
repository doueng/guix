(ns malm.ledger
  (:require [malm.check :as c]
            [malm.facts :as facts]))

(defn- calls [body]
  (->> (tree-seq coll? seq body)
       (keep #(when (and (map? %) (= :call (:op %))) (:name %)))
       distinct sort vec))

(defn- param [f i [_ ty nm]]
  [nm (c/tname ty) (cond ((or (:refs f) #{}) i) :mut-ref
                         ((or (:crefs f) #{}) i) :ref
                         :else :value)])

(defn- fn-entry [f status effs cg]
  (apply array-map
         (concat [:name (:name f)
                  :pub? (boolean (:pub f))
                  :params (vec (map-indexed #(param f %1 %2) (:params f)))
                  :ret (c/tname (:ret f))
                  :effects (cond-> (sorted-set)
                             (seq (:refs f)) (conj :mut-params)
                             (:alloc f) (conj :alloc)
                             (:total f) (conj :total)
                             (:opaque f) (conj :opaque))
                  :calls (calls (:body f))
                  :requires (count (:requires f))
                  :ensures (count (:ensures f))]
                 (when effs [:effect-witnesses effs])
                 (when cg [:ir-before (:ir-before cg)
                           :ir-after (:ir-after cg)
                           :code-bytes (:code-bytes cg)
                           :inlined (:inlined cg)
                           :not-inlined (:not-inlined cg)
                           :loops (:loops cg)])
                 (when status [:verify status]))))

(defn ledger
  "The ledger of checked program chk from file; verify, when given, maps
  a defn's name to its malm verify status. codegen, when given, maps
  a defn's name to its Zig+LLVM codegen facts."
  [file chk & [verify codegen]]
  (let [fn-names (into {} (map (juxt :z :name) (:fns chk)))
        eff-map (facts/analyze-effects chk)]
    (array-map
     :file file
     :uses (vec (for [i (:imports chk) :when (:malm-path i)] {:alias (:alias i) :path (:malm-path i)}))
     :consts (vec (for [k (:consts chk)] {:name (:name k) :type (c/tname (:ty k)) :value (:v k)}))
     :structs (vec (for [s (:structs chk)]
                     (cond-> {:name (:name s)
                              :fields (vec (for [[nm _ t] (:fields s)] [nm (c/tname t)]))
                              :invariant (count (:invariant s))}
                       (:linear s) (assoc :linear true)
                       (seq (:methods s)) (assoc :methods (into (sorted-map) (for [[k z] (:methods s)] [k (get fn-names z z)]))))))
     :arrays (vec (for [a (:arrays chk)] {:name (:name a) :len (:len a) :elem (c/tname (:elem a))}))
     :enums (vec (for [e (:enums chk)] {:name (:name e) :variants (:variants e)}))
     :unions (vec (for [u (:unions chk)] {:name (:name u) :variants (:variants u)
                                          :payloads (into (sorted-map) (update-vals (:payload u) c/tname))}))
     :fns (vec (for [f (:fns chk)] (fn-entry f (get verify (:name f)) (get eff-map (:name f)) (get codegen (:name f)))))
     :generics (vec (for [g (:generics chk)]
                      {:name (:name g)
                       :fns (vec (for [f (:fns g)]
                                   (fn-entry f nil (get eff-map (str (:name g) "/" (:name f))) nil)))}))
     :machines (vec (map :name (:machines chk))))))
