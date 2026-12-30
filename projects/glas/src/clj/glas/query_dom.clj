#!/usr/bin/env snabb
;; GLAS Prototype B — Zero-Screenshot Live EDN-DOM Query Harness (`skal` / `spejare` / `vimium-cljs` / `second-brain`)
;; Directly reads GLAS's exported EDN DOM (with verified Malm bounding boxes) and benchmarks:
;;   1. EDN read latency + structured query latency (warm median & cold)
;;   2. Heading outline extraction with exact screen (x, y, w, h) hit-boxes
;;   3. Clickable link hint-target extraction (native vimium-cljs without Chrome MV3!)
;;   4. Table extraction (zero-fetch second-brain semantic clipping!)

(require '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn now-ns [] (System/nanoTime))

(defn query-dom [doc]
  (let [nodes (:nodes doc)
        headings (->> nodes
                      (filter #(#{:h1 :h2 :h3 :h4} (:tag %)))
                      (mapv (fn [n]
                              {:tag (:tag n)
                               :id (:dom-id n)
                               :text (:text n)
                               :box (:box n)})))
        links (->> nodes
                   (filter #(and (= :a (:tag %)) (some? (:href %))))
                   (map-indexed (fn [idx n]
                                  (let [{:keys [x y w h]} (:box n)]
                                    {:hint idx
                                     :href (:href n)
                                     :text (:text n)
                                     :click-xy [(+ x (/ w 2.0)) (+ y (/ h 2.0))]})))
                   vec)
        tables (->> nodes (filter #(= :table (:tag %))) vec)
        rows   (->> nodes (filter #(= :tr (:tag %))) vec)
        cells  (->> nodes (filter #(#{:th :td} (:tag %))) vec)
        trusted-ok? (every? #(= :untrusted-web (:trust %)) nodes)]
    {:title (:title doc)
     :dom-rev (:dom-rev doc)
     :dom-nodes-total (get-in doc [:stats :dom-nodes])
     :exported-nodes (count nodes)
     :all-untrusted-tagged? trusted-ok?
     :heading-count (count headings)
     :link-count (count links)
     :table-count (count tables)
     :row-count (count rows)
     :cell-count (count cells)
     :sample-headings (vec (take 4 headings))
     :sample-links (vec (take 4 links))}))

(defn bench-file [path]
  (let [raw (slurp path)
        t0 (now-ns)
        doc (edn/read-string raw)
        t1 (now-ns)
        res (query-dom doc)
        t2 (now-ns)
        ;; Warm benchmark: 20 iterations of EDN parse + query
        parse-times (mapv (fn [_]
                            (let [s (now-ns)
                                  _ (edn/read-string raw)]
                              (- (now-ns) s)))
                          (range 20))
        query-times (mapv (fn [_]
                            (let [s (now-ns)
                                  _ (query-dom doc)]
                              (- (now-ns) s)))
                          (range 50))
        med (fn [xs] (nth (sort xs) (quot (count xs) 2)))]
    (println (format "EDN DOM Query: %s (%d bytes, %d exported nodes / %d total DOM nodes, all-tainted=%s)"
                     path (count raw) (:exported-nodes res) (:dom-nodes-total res) (:all-untrusted-tagged? res)))
    (println (format "  title=\"%s\" dom-rev=%s" (:title res) (:dom-rev res)))
    (println (format "  extracted: %d headings, %d clickable links, %d tables (%d rows, %d cells)"
                     (:heading-count res) (:link-count res)
                     (:table-count res) (:row-count res) (:cell-count res)))
    (println (format "  cold edn-read: %.2f ms | warm median edn-read: %.2f ms | warm query-only (over exported vec): %.1f us"
                     (/ (- t1 t0) 1e6)
                     (/ (med parse-times) 1e6)
                     (/ (med query-times) 1e3)))
    (when-not (:all-untrusted-tagged? res)
      (binding [*out* *err*] (println "FAIL: missing :trust :untrusted-web tag on exported node!"))
      (System/exit 1))
    (println "  sample headings (zero-screenshot hit-boxes):")
    (doseq [h (:sample-headings res)]
      (println (format "    %-3s @ (%.1f, %.1f, %.1fx%.1f) \"%s\""
                       (name (:tag h))
                       (double (get-in h [:box :x]))
                       (double (get-in h [:box :y]))
                       (double (get-in h [:box :w]))
                       (double (get-in h [:box :h]))
                       (let [s (or (:text h) "")]
                         (if (> (count s) 64) (str (subs s 0 61) "...") s)))))
    (println "  sample vimium-cljs link hint targets:")
    (doseq [l (:sample-links res)]
      (println (format "    [%2d] click=(%.1f, %.1f) href=%s text=\"%s\""
                       (:hint l)
                       (double (first (:click-xy l)))
                       (double (second (:click-xy l)))
                       (:href l)
                       (let [s (or (:text l) "")]
                         (if (> (count s) 48) (str (subs s 0 45) "...") s)))))))

(let [args *command-line-args*]
  (when (empty? args)
    (println "usage: query_dom.clj <page1.edn> [page2.edn ...]")
    (System/exit 2))
  (doseq [p args]
    (bench-file p)
    (println)))
