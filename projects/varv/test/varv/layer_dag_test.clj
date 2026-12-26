(ns varv.layer-dag-test
  "Structural invariant (#2861 Golden Principle): VARV_LAYERS in BUILD.bazel is
  a real DAG — no static :require or dynamic requiring-resolve edge in src/varv
  may create an intra-varv cycle or invert a declared VARV_LAYERS boundary."
  (:require [babashka.fs :as fs]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [varv.check-cache :as cc]))

(defn- file->ns [rel]
  (-> rel
      (str/replace #"^src/" "")
      (str/replace #"\.cljc?$" "")
      (str/replace "/" ".")
      (str/replace "_" "-")
      symbol))

(defn- parse-varv-layers
  "Parse VARV_LAYERS from BUILD.bazel into {layer {:srcs [...] :deps [...]}}."
  [text]
  (let [block (second (re-find #"(?s)VARV_LAYERS\s*=\s*\{(.*?)\n\}" text))
        entries (re-seq #"(?s)\"(varv_[a-z0-9_]+)\"\s*:\s*\((.*?)\n    \)," (or block ""))]
    (into {}
          (for [[_ layer body] entries
                :let [srcs (vec (for [[_ s] (re-seq #"\"(src/[^\"]+\.cljc?)\"" body)] s))
                      deps (vec (for [[_ d] (re-seq #"\":(varv_[a-z0-9_]+)\"" body)] d))]]
            [layer {:srcs srcs :deps deps}]))))

(defn- transitive-layer-deps [layers layer]
  (loop [seen #{layer}
         queue (vec (get-in layers [layer :deps]))]
    (if (empty? queue)
      seen
      (let [d (peek queue)
            q (pop queue)]
        (if (seen d)
          (recur seen q)
          (recur (conj seen d) (into q (get-in layers [d :deps]))))))))

(defn- find-cycles
  "Return vectors of cycle paths for directed graph G ({node #{deps}})."
  [g]
  (let [nodes (sort (keys g))
        cycles (atom [])]
    (letfn [(dfs [u visiting visited path]
              (let [visiting (conj visiting u)
                    path (conj path u)]
                (doseq [v (sort (get g u))
                        :when (contains? g v)]
                  (cond
                    (visiting v)
                    (swap! cycles conj (conj (vec (drop-while #(not= % v) path)) v))
                    (not (@visited v))
                    (dfs v visiting visited path)))
                (swap! visited conj u)))]
      (let [visited (atom #{})]
        (doseq [n nodes :when (not (@visited n))]
          (dfs n #{} visited []))))
    @cycles))

(deftest varv-layers-has-no-cycles-or-upward-edges
  (let [root (str (fs/cwd))
        build-file (str (fs/path root "BUILD.bazel"))
        layers (parse-varv-layers (slurp build-file))
        ns->layer (into {}
                        (for [[layer {:keys [srcs]}] layers
                              s srcs]
                          [(file->ns s) layer]))
        raw-graph (cc/scan-graph root)
        varv-nodes (set (filter #(str/starts-with? (str %) "varv.") (keys raw-graph)))
        ;; Keep intra-varv edges among production namespaces (src/varv/**).
        prod-nodes (set (for [f (fs/glob (fs/path root "src/varv") "**.clj*")]
                          (file->ns (str (fs/relativize root f)))))
        graph (into {}
                    (for [n prod-nodes]
                      [n (set/intersection (get raw-graph n #{}) prod-nodes)]))]
    (is (pos? (count layers)) "parsed VARV_LAYERS from BUILD.bazel")
    (testing "zero intra-varv cycles (including dynamic requiring-resolve edges)"
      (let [cycles (find-cycles graph)]
        (is (empty? cycles)
            (str "Found intra-varv dependency cycle(s) — break them by extracting shared code into a lower layer or injecting callbacks from varv.main:\n  "
                 (str/join "\n  " (map pr-str cycles))))))
    (testing "every layered varv namespace only depends on its own layer or declared transitive deps"
      (let [violations
            (for [[src dsts] (sort-by key graph)
                  :let [src-layer (get ns->layer src)]
                  :when src-layer
                  :let [allowed (transitive-layer-deps layers src-layer)]
                  dst (sort dsts)
                  :let [dst-layer (get ns->layer dst)]
                  :when (and dst-layer (not (allowed dst-layer)))]
              (format "%s (%s) -> %s (%s); allowed layers: %s"
                      src src-layer dst dst-layer (sort allowed)))]
        (is (empty? violations)
            (str "VARV_LAYERS boundary violation(s) — move shared helpers down or invert dependency via injection:\n  "
                 (str/join "\n  " violations)))))))
