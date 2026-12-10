#!/usr/bin/env snabb
;; heatmap.bb's parsing and ranking on synthetic stacks (no perf needed):
;;   snabb desktop/build/heatmap/heatmap_test.bb
(require '[clojure.string :as str])
(load-file (str (babashka.fs/parent *file*) "/heatmap.bb"))

(def failures (atom 0))
(defn check [ok? what]
  (println (if ok? "ok  " "FAIL") what)
  (when-not ok? (swap! failures inc)))

;; Two stacks as perf-script's awk gives them: period, then frames leaf first.
(def collapsed
  (str "300\t\t  401000 leaf (/nonexistent/prog)\u001f\t  402000 mid (/nonexistent/prog)\u001f\t  403000 main (/nonexistent/prog)\n"
       "100\t\t  402000 mid (/nonexistent/prog)\u001f\t  403000 main (/nonexistent/prog)\n"
       "50\t\t  7fff0000 [unknown] ([JIT] tid 7)\u001f\t  403000 main (/nonexistent/prog)\n"))

(let [ss (heatmap/collapsed-samples collapsed)
      a (heatmap/analyse ss)
      by (into {} (map (juxt :sym identity) (:funcs a)))]
  (check (= 3 (count ss)) "three stacks parse")
  (check (= 450 (:total a)) "the total is the sum of periods")
  (check (= "leaf" (:sym (first (:funcs a)))) "the function with most self time ranks first")
  (check (= [300 300] ((juxt :self :total) (by "leaf"))) "leaf: self 300, total 300")
  (check (= [100 400] ((juxt :self :total) (by "mid"))) "mid: self 100, total 400 with its callee")
  (check (= [0 450] ((juxt :self :total) (by "main"))) "main: no self time, every sample under it")
  (check (= "[JIT]" (:dso (by "0x7fff0000"))) "an unknown JIT frame is named by its address")
  (let [html (heatmap/page a {:title "t"})
        frag (heatmap/fragment a {:title "t"})
        s (heatmap/summary a 10)]
    (check (and (str/includes? html "<html") (str/includes? html "leaf")) "the page lists the functions")
    (check (and (str/starts-with? frag "<div class=heatmap>") (not (str/includes? frag "<html"))) "a fragment is one div")
    (check (< 66.6 (:self-pct (first (:functions s))) 66.7) "the summary gives shares in percent")))

(when (pos? @failures) (System/exit 1))
