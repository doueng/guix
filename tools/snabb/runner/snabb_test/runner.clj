(ns snabb-test.runner
  "Runs the clojure.test namespaces of a snabb_test. With shard_count set, Bazel
  starts one process per shard, and each runs its own share of the test vars."
  (:require [clojure.test :as t]))

(defn shard
  "This process's {:index :total} from Bazel's test environment ENV, nil when unsharded."
  [env]
  (let [total (some-> (get env "TEST_TOTAL_SHARDS") parse-long)]
    (when (and total (> total 1))
      (let [index (some-> (get env "TEST_SHARD_INDEX") parse-long)]
        (when-not (and index (< -1 index total))
          (throw (ex-info (str "TEST_SHARD_INDEX is not in 0.." (dec total)) {:index index :total total})))
        {:index index :total total}))))

(defn- test-vars-of [ns-sym]
  ;; A hook decides itself which tests run, so its namespace cannot be divided.
  (when (ns-resolve ns-sym 'test-ns-hook)
    (throw (ex-info (str ns-sym " defines test-ns-hook and cannot be sharded") {:ns ns-sym})))
  (filter (comp :test meta) (vals (ns-interns ns-sym))))

(defn- run-vars [ns-sym vars]
  (binding [t/*report-counters* (ref t/*initial-report-counters*)]
    (t/do-report {:type :begin-test-ns :ns (the-ns ns-sym)})
    (t/test-vars vars)
    (t/do-report {:type :end-test-ns :ns (the-ns ns-sym)})
    @t/*report-counters*))

(defn run-shard
  "Run the test vars of NAMESPACES whose place in the sorted list of their
  qualified names is INDEX modulo TOTAL. Returns the summary clojure.test's
  run-tests does. Throws when NAMESPACES hold no tests at all; a shard left
  empty because there are fewer tests than shards passes."
  [namespaces {:keys [index total]}]
  (let [vars (into {} (map (juxt identity test-vars-of)) namespaces)
        names (sort (map (comp str symbol) (mapcat val vars)))
        mine (set (take-nth total (drop index names)))]
    (when (empty? names)
      (throw (ex-info "no tests found" {:namespaces namespaces})))
    (let [counters (for [n (distinct namespaces)
                         :let [vs (filter (comp mine str symbol) (vars n))]
                         :when (seq vs)]
                     (run-vars n vs))
          summary (assoc (apply merge-with + t/*initial-report-counters* counters) :type :summary)]
      (println (str "\nShard " (inc index) " of " total ": " (count mine) " of " (count names) " tests"))
      (t/do-report summary)
      summary)))

(defn run-and-exit!
  "Run the tests of NAMESPACES, or this shard's share, and exit 0 when all pass."
  [namespaces]
  (let [env (System/getenv)
        shard (shard env)]
    ;; Bazel fails a sharded test whose runner does not touch this file, since
    ;; every shard would then run the whole suite.
    (some-> (get env "TEST_SHARD_STATUS_FILE") (spit ""))
    (apply require namespaces)
    (let [{:keys [fail error]} (if shard (run-shard namespaces shard) (apply t/run-tests namespaces))]
      (shutdown-agents)
      (System/exit (if (zero? (+ fail error)) 0 1)))))
