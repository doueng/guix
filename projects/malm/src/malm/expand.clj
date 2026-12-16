;; Phase 1: macros. A top-level (defmacro name [args] body...) is Clojure,
;; compiled by snabb's eval into a function on plain data. A call to it gets
;; its arguments as data (lists, vectors, symbols, keywords, integers; a
;; suffixed integer such as 42u32 arrives as the symbol 42u32) and returns data,
;; which becomes nodes again. Each node the macro made keeps the call site's
;; span and names the macro in :from, so errors point at both.
(ns malm.expand
  (:require [malm.read :as r]))

(def max-expansions
  "Expansions per top-level form, a bound on runaway macros."
  1000)

(defn node->data [n]
  (let [d (case (:k n)
            :list (apply list (map node->data (:items n)))
            :vec (mapv node->data (:items n))
            :map (apply array-map (map node->data (:items n)))
            :sym (symbol (:v n))
            :kw (keyword (:v n))
            :bool (:v n)
            :int (if (:ty n) (symbol (str (:v n) (name (:ty n)))) (:v n))
            :float (if (:ty n) (symbol (str (:text n) (name (:ty n)))) (:v n))
            :str (:v n))
        m (cond-> {}
            (:tag n) (assoc :tag (symbol (:tag n)))
            (seq (:flags n)) (assoc :malm/flags (:flags n)))]
    (if (seq m) (with-meta d m) d)))

(defn data->node [d span from]
  (let [base {:span span :from from}
        n (cond
            (or (seq? d) (list? d)) (assoc base :k :list :items (mapv #(data->node % span from) d))
            (vector? d) (assoc base :k :vec :items (mapv #(data->node % span from) d))
            (map? d) (assoc base :k :map :items (vec (mapcat (fn [[k v]] [(data->node k span from) (data->node v span from)]) d)))
            (boolean? d) (assoc base :k :bool :v d)
            (integer? d) (assoc base :k :int :v d)
            (string? d) (assoc base :k :str :v d)
            ;; a double a macro computed: its shortest printed form, which
            ;; reads back to the same double
            (and (double? d) (r/parse-float (str d))) (assoc base :k :float :v d :text (str d))
            ;; symbols and keywords a macro builds pass the reader's checks
            ;; (E101 dots, E102 bad keywords, E103 numbers), so a macro can
            ;; produce nothing the reader would refuse (T500)
            (or (keyword? d) (symbol? d))
            (let [tok (if (keyword? d) (str ":" (subs (str d) 1)) (str d))]
              (when-not (and (seq tok) (= (count tok) (r/token-end tok 0)))
                (r/fail :E108 (str "macro returned " (pr-str d) ", which Malm cannot read back") span))
              (merge (try (r/atom-node tok span)
                          (catch clojure.lang.ExceptionInfo x
                            (throw (ex-info (ex-message x) (assoc (ex-data x) :from from)))))
                     base))
            :else (r/fail :E108 (str "macro returned " (pr-str d) ", which Malm cannot express") span))
        m (meta d)
        t (some-> m :tag str)
        kw-fls (keep (fn [[k v]]
                       (when (and (true? v) (keyword? k) (not= k :tag) (not= k :malm/flags))
                         (subs (str k) 1)))
                     m)
        fls (vec (distinct (concat (:malm/flags m) kw-fls)))]
    (cond-> n
      t (assoc :tag t)
      (seq fls) (assoc :flags fls))))

(defn head [n]
  (when (and (= :list (:k n)) (= :sym (:k (first (:items n)))))
    (:v (first (:items n)))))

(defn define-macro
  "The function a defmacro node defines."
  [n]
  (let [[_ nm args & body] (:items n)]
    (when-not (and (= :sym (:k nm)) (= :vec (:k args)))
      (r/fail :E109 "defmacro wants a name and an argument vector" (:span n)))
    {:name (:v nm)
     :span (:span n)
     ;; a body the host cannot compile is the macro's error, at its span (T500)
     :f (try (eval (list* 'fn (node->data args) (map node->data body)))
             (catch Exception e
               (r/fail :E109 (str "defmacro " (:v nm) " does not compile: " (ex-message e)) (:span n))))}))

(defn expand
  "n with every macro call expanded, outermost first."
  [macros n budget]
  (let [h (head n)]
    (cond
      (and h (macros h))
      (do (when (<= @budget 0) (r/fail :E110 (str "more than " max-expansions " expansions") (:span n)))
          (swap! budget dec)
          (let [{:keys [f span]} (macros h)
                out (try (apply f (map node->data (rest (:items n))))
                         (catch Exception e
                           (r/fail :E111 (str "macro " h " threw: " (ex-message e)) (:span n))))]
            (recur macros (data->node out (:span n) {:macro h :span span}) budget)))
      (#{:list :vec :map} (:k n)) (update n :items (fn [xs] (mapv #(expand macros % budget) xs)))
      :else n)))

(defn splice-do [n]
  (if (= "do" (head n))
    (mapcat splice-do (rest (:items n)))
    [n]))

(defn expand-all
  "The program's forms without its defmacros, every macro call expanded.
  A top-level (do ...) produced by a macro splices into top-level forms."
  [forms]
  (loop [forms forms macros {} out []]
    (if-let [[f & more] (seq forms)]
      (if (= "defmacro" (head f))
        (let [m (define-macro f)] (recur more (assoc macros (:name m) m) out))
        (let [e (expand macros f (atom max-expansions))]
          (if (= "do" (head e))
            (recur (concat (splice-do e) more) macros out)
            (recur more macros (conj out e)))))
      out)))
