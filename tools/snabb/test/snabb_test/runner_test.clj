(ns snabb-test.runner-test
  "Sharding a suite must not change what it tests: over all shards each test
  runs once, with its fixtures, and the results add up to clojure.test's own."
  (:require [clojure.test :as t :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [snabb-test.runner :as runner]))

(def ^:private gen-suite
  "Namespaces as {test-name outcome}, some empty, some sharing test names, and a shard count."
  (gen/let [size (gen/elements [1 3 40])
            suite (gen/vector (gen/map (gen/fmap #(symbol (str "t" %)) (gen/choose 0 size))
                                       (gen/elements [:pass :fail :error]))
                              1 4)
            total (gen/elements [2 3 4 7 50])]
    {:suite suite :total total}))

(defn- plant!
  "Intern SUITE as real namespaces whose tests and fixtures log to LOG. Returns their names."
  [suite log]
  (vec (map-indexed
        (fn [i tests]
          (let [n (symbol (str "snabb-test.planted" i))]
            (when (find-ns n) (remove-ns n))
            (create-ns n)
            (intern n 'not-a-test 1)
            (alter-meta! (the-ns n) assoc
                         ::t/once-fixtures [(fn [f] (swap! log conj [:once n]) (f))]
                         ::t/each-fixtures [(fn [f] (swap! log conj [:each n]) (f))])
            (doseq [[sym outcome] tests]
              (intern n (with-meta sym {:ns (the-ns n)
                                        :test (fn []
                                                (swap! log conj [:test n sym])
                                                (case outcome
                                                  :pass (t/is true)
                                                  :fail (t/is false)
                                                  :error (throw (ex-info "planted" {}))))})
                      nil))
            n))
        suite)))

(defn- quietly [f]
  (let [out (java.io.StringWriter.)]
    (binding [t/*test-out* out *out* out] (f))))

(defn- runs [kind log] (frequencies (filter (comp #{kind} first) log)))

(deftest shards-together-run-what-the-unsharded-suite-runs
  (let [reached (atom #{})
        seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis))
        result
        (tc/quick-check
         200
         (prop/for-all [{:keys [suite total]} gen-suite]
           (let [log (atom [])
                 nss (plant! suite log)
                 whole (quietly #(apply t/run-tests nss))
                 whole-log @log
                 _ (reset! log [])
                 tests (reduce + (map count suite))
                 shards (quietly
                         #(mapv (fn [i]
                                  (try (runner/run-shard nss (runner/shard {"TEST_TOTAL_SHARDS" (str total)
                                                                            "TEST_SHARD_INDEX" (str i)}))
                                       (catch clojure.lang.ExceptionInfo _ :no-tests)))
                                (range total)))]
             (if (zero? tests)
               (do (swap! reached conj :no-tests)
                   (every? #{:no-tests} shards))
               (do (swap! reached into (cond-> []
                                         (< tests total) (conj :empty-shard)
                                         (> tests total) (conj :full-shards)
                                         (pos? (:fail whole)) (conj :fail)
                                         (pos? (:error whole)) (conj :error)))
                   (and (= (dissoc whole :type) (apply merge-with + (map #(dissoc % :type) shards)))
                        (= (runs :test whole-log) (runs :test @log))
                        (= (runs :each whole-log) (runs :each @log))
                        (>= 1 (- (apply max (map :test shards)) (apply min (map :test shards)))))))))
         :seed seed)]
    (is (:pass? result) (str "replay with PROP_SEED=" seed " " (pr-str (select-keys (:shrunk result) [:smallest]))))
    (is (= #{:no-tests :empty-shard :full-shards :fail :error} @reached) "the generator missed a case")))
