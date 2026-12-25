(ns spejare.facts)

(defn- facts-fn [sym]
  (some-> (find-ns 'snabb.facts) (ns-resolve sym)))

(def ^:private spejare-producer-id 11)

(def ^:private ring
  (delay
    (when-not (= "1" (System/getenv "VIRKE_FACTS_DISABLE"))
      (try
        (when-let [open (facts-fn 'ring-open)]
          (open (str "spejare-" (.pid (java.lang.ProcessHandle/current))) spejare-producer-id))
        (catch Throwable _ nil)))))

(defn audit!
  [task n facts]
  (when-let [r @ring]
    (try
      (let [push! (facts-fn 'ring-push!)
            eid ((facts-fn 'entity-id) "spejare/step" (str task "/" n))]
        (doseq [[a v] facts :when (some? v)]
          (push! r eid a (if (keyword? v) (name v) v))))
      (catch Throwable _ nil))))
