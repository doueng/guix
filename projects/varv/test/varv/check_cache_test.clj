(ns varv.check-cache-test
  "Pure require-closure parsing and real-temp-dir cache hit/invalidation invariants
  for varv.check-cache."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [varv.check-cache :as cc]))

(deftest require-closure-and-cache-invalidation
  (let [tmp (str (fs/create-temp-dir {:prefix "check-cache-test"}))]
    (try
      (fs/create-dirs (fs/path tmp "src" "demo"))
      (fs/create-dirs (fs/path tmp "test" "demo"))
      (fs/create-dirs (fs/path tmp "test" "varv"))
      (fs/create-dirs (fs/path tmp "bin"))
      (fs/create-dirs (fs/path tmp "config"))
      (spit (str (fs/path tmp "src" "root_ns.clj")) "(ns root-ns)\n(def r 1)\n")
      (spit (str (fs/path tmp "src" "demo" "leaf.clj")) "(ns demo.leaf)\n(def x 1)\n")
      (spit (str (fs/path tmp "src" "demo" "dyn.clj")) "(ns demo.dyn)\n(def d 1)\n")
      (spit (str (fs/path tmp "src" "demo" "mid.clj"))
            "(ns demo.mid (:require [demo [leaf :as l]] [root-ns :as r]))\n(def y [l/x r/r ((requiring-resolve 'demo.dyn/d))])\n")
      (spit (str (fs/path tmp "src" "demo" "other.clj")) "(ns demo.other)\n(def z 9)\n")
      (spit (str (fs/path tmp "test" "demo" "mid_test.clj")) "(ns demo.mid-test (:require [demo.mid :as m]))\n")
      (spit (str (fs/path tmp "test" "demo" "other_test.clj")) "(ns demo.other-test (:require [demo.other :as o]))\n")
      (spit (str (fs/path tmp "test" "varv" "hermetic.clj")) "(ns varv.hermetic)\n")
      (spit (str (fs/path tmp "test" "demo" "herm_test.clj")) "(ns demo.herm-test (:require [varv.hermetic :as h]))\n")
      (spit (str (fs/path tmp "bin" "varv")) "#!/bin/sh\necho v1\n")
      (spit (str (fs/path tmp "config" "init.clj")) "(def init-v 1)\n")
      (let [g (cc/scan-graph tmp)]
        (testing "transitive closure includes prefix-list requires, root-level src files, and dynamic requiring-resolve deps"
          (is (= '#{demo.mid-test demo.mid demo.leaf demo.dyn root-ns}
                 (cc/transitive-deps g 'demo.mid-test)))
          (is (= '#{demo.other-test demo.other} (cc/transitive-deps g 'demo.other-test))))
        (testing "editing leaf, root-level ns, or dynamic requiring-resolve target invalidates mid-test key only"
          (let [k-mid-1 (cc/ns-key tmp g 'demo.mid-test :budget "fast")
                k-other-1 (cc/ns-key tmp g 'demo.other-test :budget "fast")
                _ (spit (str (fs/path tmp "src" "demo" "dyn.clj")) "(ns demo.dyn)\n(def d 2)\n")
                g2 (cc/scan-graph tmp)
                k-mid-2 (cc/ns-key tmp g2 'demo.mid-test :budget "fast")
                k-other-2 (cc/ns-key tmp g2 'demo.other-test :budget "fast")
                _ (spit (str (fs/path tmp "src" "root_ns.clj")) "(ns root-ns)\n(def r 2)\n")
                g3 (cc/scan-graph tmp)
                k-mid-3 (cc/ns-key tmp g3 'demo.mid-test :budget "fast")]
            (is (not= k-mid-1 k-mid-2))
            (is (not= k-mid-2 k-mid-3))
            (is (= k-other-1 k-other-2))))
        (testing "namespaces depending on varv.hermetic invalidate on bin/ and config/ edits"
          (let [k-herm-1 (cc/ns-key tmp g 'demo.herm-test :budget "fast")
                _ (spit (str (fs/path tmp "bin" "varv")) "#!/bin/sh\necho v2\n")
                g-bin (cc/scan-graph tmp)
                k-herm-2 (cc/ns-key tmp g-bin 'demo.herm-test :budget "fast")
                _ (spit (str (fs/path tmp "config" "init.clj")) "(def init-v 2)\n")
                g-cfg (cc/scan-graph tmp)
                k-herm-3 (cc/ns-key tmp g-cfg 'demo.herm-test :budget "fast")]
            (is (not= k-herm-1 k-herm-2))
            (is (not= k-herm-2 k-herm-3))))
        (testing "affected-test-namespaces selects only reverse dependents"
          (is (= '[demo.mid-test]
                 (cc/affected-test-namespaces tmp g '[demo.mid-test demo.other-test] ["src/demo/dyn.clj"])))
          (is (= '[demo.mid-test]
                 (cc/affected-test-namespaces tmp g '[demo.mid-test demo.other-test] ["src/root_ns.clj"])))
          (is (= '[]
                 (cc/affected-test-namespaces tmp g '[demo.mid-test demo.other-test] ["README.md"])))))
      (finally
        (fs/delete-tree tmp)))))

(deftest real-repo-dynamic-requires
  (let [root (str (fs/cwd))
        g (cc/scan-graph root)]
    (testing "real repo tracks top-down dynamic requiring-resolve deps without layer cycles"
      (is (contains? (cc/transitive-deps g 'varv.main) 'varv.super))
      (is (contains? (cc/transitive-deps g 'varv.main) 'varv.image))
      (is (contains? (cc/transitive-deps g 'varv.main) 'varv.queue))
      (is (not (contains? (cc/transitive-deps g 'varv.super) 'varv.web)))
      (is (not (contains? (cc/transitive-deps g 'varv.session) 'varv.super.sandbox))))))
