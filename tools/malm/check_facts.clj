(ns tools.malm.check-facts
  "Check a malm-facts/1 JSON file against forbidden transitive effects and
  per-function code_bytes / ir_after budgets."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- format-witness [eff-name eff]
  (let [w (str/join " -> " (:witness eff))
        why (:reason eff)]
    (str eff-name ": " w (when (seq why) (str " (" why ")")))))

(defn- format-diagnostics [f]
  (concat
   (for [ni (:not_inlined f)]
     (str "    not-inlined " (:callee ni)
          (when (> (or (:count ni) 1) 1) (str " (x" (:count ni) ")"))
          ": " (:reason ni)))
   (for [lp (:loops f) :when (= "not_vectorized" (:status lp))]
     (str "    loop not vectorized: " (:reason lp)))))

(defn check-doc
  "Validate parsed malm-facts/1 document against spec map:
   {:require-codegen bool
    :forbid-effects [\"allocates\" ...]
    :allow-effects {\"allocates\" [\"fn1\"]}
    :max-code-bytes {\"fn\" 512}
    :max-ir-after {\"fn\" 120}}
  Returns vector of failure strings (empty when passing)."
  [doc {:keys [require-codegen forbid-effects allow-effects max-code-bytes max-ir-after]}]
  (let [errs (atom [])
        fail! #(swap! errs conj %)]
    (when (not= "malm-facts/1" (:schema doc))
      (fail! (str "unexpected schema: " (pr-str (:schema doc)) " (expected \"malm-facts/1\")")))
    (when (and require-codegen (not (:codegen doc)))
      (fail! (str "codegen=false for " (:file doc) " (require_codegen=true)")))
    (let [fns (:functions doc)
          by-name (into {} (map (juxt :name identity) fns))
          allow-sets (into {} (for [[eff names] allow-effects] [eff (set names)]))]
      ;; 1. Forbidden transitive effects
      (doseq [f fns
              eff-name forbid-effects
              :let [eff-kw (keyword eff-name)
                    eff (get-in f [:effects eff-kw])
                    allowed (get allow-sets eff-name #{})]
              :when (and (:present eff) (not (contains? allowed (:name f))))]
        (fail! (str (:file doc) " " (:name f) ": forbidden effect " (format-witness eff-name eff))))
      ;; 2. Per-function code_bytes budgets
      (doseq [[fn-name limit] (sort-by key max-code-bytes)]
        (if-let [f (get by-name fn-name)]
          (let [got (:code_bytes f)]
            (cond
              (nil? got)
              (fail! (str (:file doc) " " fn-name ": missing code_bytes (budget " limit ")"))
              (> got limit)
              (fail! (str/join "\n"
                               (cons (str (:file doc) " " fn-name ": " got " code_bytes > budget " limit)
                                     (format-diagnostics f))))))
          (fail! (str (:file doc) ": budgeted function not found: " fn-name))))
      ;; 3. Per-function ir_after budgets
      (doseq [[fn-name limit] (sort-by key max-ir-after)]
        (if-let [f (get by-name fn-name)]
          (let [got (:ir_after f)]
            (cond
              (nil? got)
              (fail! (str (:file doc) " " fn-name ": missing ir_after (budget " limit ")"))
              (> got limit)
              (fail! (str/join "\n"
                               (cons (str (:file doc) " " fn-name ": " got " ir_after > budget " limit)
                                     (format-diagnostics f))))))
          (fail! (str (:file doc) ": budgeted function not found: " fn-name)))))
    @errs))

(defn -main [& [facts-path spec-edn]]
  (when-not (and facts-path spec-edn)
    (binding [*out* *err*]
      (println "usage: check_facts.clj <facts.json> <spec.edn>"))
    (System/exit 2))
  (let [doc (json/parse-string (slurp facts-path) true)
        spec (edn/read-string (slurp spec-edn))
        errs (check-doc doc spec)]
    (if (empty? errs)
      (do
        (println (str "ok   " (:file doc)
                      " (" (count (:functions doc)) " fns, codegen=" (boolean (:codegen doc))
                      (when (seq (:forbid-effects spec))
                        (str ", forbid=" (str/join "," (:forbid-effects spec))))
                      (when (seq (:max-code-bytes spec))
                        (str ", code-budgets=" (count (:max-code-bytes spec))))
                      (when (seq (:max-ir-after spec))
                        (str ", ir-budgets=" (count (:max-ir-after spec))))
                      ")"))
        (System/exit 0))
      (do
        (binding [*out* *err*]
          (doseq [e errs] (println (str "FAIL " e))))
        (System/exit 1)))))

(apply -main *command-line-args*)
