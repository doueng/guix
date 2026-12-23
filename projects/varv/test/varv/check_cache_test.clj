(ns varv.check-cache-test
  "Pure require-closure parsing and real-temp-dir cache hit/invalidation invariants
  for varv.check-cache."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [varv.check-cache :as cc]))

(deftest require-closure-and-cache-invalidation
  (let [tmp (str (fs/create-temp-dir {:prefix "check-cache-test"}))]
    (try
      (fs/create-dirs (fs/path tmp "src" "demo"))
      (fs/create-dirs (fs/path tmp "test" "demo"))
      (spit (str (fs/path tmp "src" "demo" "leaf.clj")) "(ns demo.leaf)\n(def x 1)\n")
      (spit (str (fs/path tmp "src" "demo" "mid.clj")) "(ns demo.mid (:require [demo [leaf :as l]]))\n(def y l/x)\n")
      (spit (str (fs/path tmp "src" "demo" "other.clj")) "(ns demo.other)\n(def z 9)\n")
      (spit (str (fs/path tmp "test" "demo" "mid_test.clj")) "(ns demo.mid-test (:require [demo.mid :as m]))\n")
      (spit (str (fs/path tmp "test" "demo" "other_test.clj")) "(ns demo.other-test (:require [demo.other :as o]))\n")
      (let [g (cc/scan-graph tmp)]
        (testing "transitive closure includes prefix-list requires and excludes unrelated namespaces"
          (is (= '#{demo.mid-test demo.mid demo.leaf} (cc/transitive-deps g 'demo.mid-test)))
          (is (= '#{demo.other-test demo.other} (cc/transitive-deps g 'demo.other-test))))
        (testing "editing leaf invalidates mid-test key but keeps other-test key unchanged"
          (let [k-mid-1 (cc/ns-key tmp g 'demo.mid-test :budget "fast")
                k-other-1 (cc/ns-key tmp g 'demo.other-test :budget "fast")
                _ (spit (str (fs/path tmp "src" "demo" "leaf.clj")) "(ns demo.leaf)\n(def x 2)\n")
                g2 (cc/scan-graph tmp)
                k-mid-2 (cc/ns-key tmp g2 'demo.mid-test :budget "fast")
                k-other-2 (cc/ns-key tmp g2 'demo.other-test :budget "fast")]
            (is (not= k-mid-1 k-mid-2))
            (is (= k-other-1 k-other-2))))
        (testing "affected-test-namespaces selects only reverse dependents"
          (is (= '[demo.mid-test]
                 (cc/affected-test-namespaces tmp g '[demo.mid-test demo.other-test] ["src/demo/leaf.clj"])))
          (is (= '[]
                 (cc/affected-test-namespaces tmp g '[demo.mid-test demo.other-test] ["README.md"])))))
      (finally
        (fs/delete-tree tmp)))))
