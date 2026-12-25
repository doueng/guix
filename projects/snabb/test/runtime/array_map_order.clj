;; array-map keeps insertion order at any size, as Clojure's PersistentArrayMap
;; does, and a repeated key keeps its first position with its last value.
;; Property: for generated key/value sequences (up to 40 pairs, duplicates
;; likely), keys, vals and seq of (apply array-map kvs) equal an ordered
;; model. A fixed seed replays; pass another as the first argument.
;;   build/snabb test/runtime/array_map_order.clj [SEED]
(let [seed (parse-long (or (first *command-line-args*) "1"))
      rnd (java.util.Random. seed)
      model (fn [kvs]
              (reduce (fn [[ks m] [k v]]
                        [(if (contains? m k) ks (conj ks k)) (assoc m k v)])
                      [[] {}] (partition 2 kvs)))
      bad (for [c (range 300)
                :let [n (.nextInt rnd 41)
                      range-k (inc (.nextInt rnd 60))
                      kvs (vec (mapcat (fn [i] [(.nextInt rnd range-k) i]) (range n)))
                      [ks m] (model kvs)
                      am (apply array-map kvs)
                      want (map (fn [k] [k (m k)]) ks)]
                :when (not (and (= ks (vec (keys am)))
                                (= (map m ks) (vec (vals am)))
                                (= (seq want) (seq am))
                                (= (count ks) (count am))))]
            {:case c :kvs kvs})]
  (if (empty? bad)
    (println "array_map_order: ok 300 cases")
    (do (println "array_map_order: FAIL" (pr-str (first bad))) (System/exit 1))))
