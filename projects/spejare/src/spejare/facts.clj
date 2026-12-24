(ns spejare.facts
  "Mirrors what the broker did into virke's fact store, for `facts q`. Only
  codes and counts go in, never prompts, labels or typed text. A missing or
  broken store never stops the broker. VIRKE_FACTS_DISABLE=1 turns it off.")

(defn- facts-fn [sym]
  (some-> (find-ns 'snabb.facts) (ns-resolve sym)))

;; One ring per process, since a ring takes a single writer; factd removes it
;; once the process is gone. 11 is a producer code virke has not named.
(def ^:private ring
  (delay
    (when-not (= "1" (System/getenv "VIRKE_FACTS_DISABLE"))
      (try
        (when-let [open (facts-fn 'ring-open)]
          (open (str "spejare-" (.pid (java.lang.ProcessHandle/current))) 11))
        (catch Throwable _ nil)))))

(defn audit!
  "Records FACTS (attribute to value) about step N of TASK."
  [task n facts]
  (when-let [r @ring]
    (try
      (let [push! (facts-fn 'ring-push!)
            eid ((facts-fn 'entity-id) "spejare/step" (str task "/" n))]
        (doseq [[a v] facts :when (some? v)]
          (push! r eid a (if (keyword? v) (name v) v))))
      (catch Throwable _ nil))))
