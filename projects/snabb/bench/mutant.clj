(alter-var-root #'clojure.core/rest (constantly next))
(alter-var-root #'clojure.core/conj
                (fn [conj*] (fn ([] []) ([c] c) ([c x] (if (vector? c) (vec (cons x c)) (conj* c x)))
                              ([c x & xs] (reduce conj* (conj* c x) xs)))))
