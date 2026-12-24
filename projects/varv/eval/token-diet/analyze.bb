#!/usr/bin/env snabb
;; Turn scan.bb's EDN into the T416 tables: usage by role, by component, by
;; workflow, cache misses, limit-hit windows and the rollover simulation.
;; Usage: bb analyze.bb SESSIONS.edn [CACHE-READ-WEIGHT]   (default 0.05, Opus 5.5)
(require '[clojure.string :as str] '[clojure.pprint :refer [pprint]] '[babashka.fs :as fs] '[babashka.process :refer [shell]])

(def S (read-string (slurp (first *command-line-args*))))
(def crw (parse-double (or (second *command-line-args*) "0.05")))
(defn ctx [c] (or (:ctx-carry c) (+ (:in c) (:c5 c) (:c1 c) (:cr c))))
(defn patch-synth [cs]
  (reduce (fn [acc c] (if (and (= "<synthetic>" (:model c)) (seq acc))
                        (conj acc (assoc (peek acc) :out 0 :ts (:ts c) :synthetic true :in 0 :c1 0 :c5 0 :cr 0 :ctx-carry (ctx (peek acc))))
                        (if (= "<synthetic>" (:model c)) acc (conj acc c)))) [] cs))
(def S (mapv #(update % :calls patch-synth) S))
(defn usage [cs] (+ (* crw (reduce + (map :cr cs))) (* 2 (reduce + (map #(+ (:c1 %) (:c5 %) (:in %)) cs))) (* 5 (reduce + (map :out cs)))))
(defn role [s]
  (let [fp (or (:first-prompt s) "") cwd (or (:cwd s) "") f (:file s)]
    (cond (str/includes? f "/subagents/") :cc-subagent
          (str/includes? fp "Use the Read tool to view these screenshot") :look
          (re-find #"^\[Mail [^\]]*\] \[T\d+ brief" fp) :worker
          (re-find #"This is a continuation session" fp) (if (re-find #"workspaces/T\d+" cwd) :worker-continuation :router-continuation)
          (str/starts-with? fp "You are an independent reviewer") :reviewer
          (re-find #"workspaces/T\d+" cwd) :delegate
          (= cwd (str (fs/home))) :router
          :else :other)))
(def by-role (group-by role S))
(def all (mapcat :calls S))
(def total (usage all))
(defn pct [x] (format "%.1f%%" (* 100.0 x)))
(defn q [xs ps] (let [v (vec (sort xs))] (mapv #(v (min (dec (count v)) (int (* % (count v))))) ps)))

(println "Usage weights: cache read" crw "x, cache write 2x (1h TTL), output 5x, input 1x")
(println "Total" (long (/ total 1e6)) "M input-equivalent tokens over" (count S) "sessions")
(println "\n# By role")
(doseq [[r ss] (sort-by (comp - usage #(mapcat :calls %) val) by-role)]
  (println (format "%-22s %4d sessions %6d calls %7s" (name r) (count ss) (count (mapcat :calls ss)) (pct (/ (usage (mapcat :calls ss)) total)))))

(println "\n# By component")
(let [inst #(java.time.Instant/parse %)
      miss (for [s S :let [cs (:calls s)] i (range 1 (count cs)) :let [c (cs i)]
                 :when (and (not (:synthetic c)) (> (ctx c) 30000) (> (+ (:c1 c) (:c5 c)) (* 0.5 (ctx c))))]
             (+ (:c1 c) (:c5 c)))
      w (reduce + (map #(+ (:c1 %) (:c5 %) (:in %)) all))]
  (doseq [[k v] [["cache reads" (* crw (reduce + (map :cr all)))]
                 ["cache writes after a cold cache (miss)" (* 2 (reduce + miss))]
                 ["cache writes of new content" (* 2 (- w (reduce + miss)))]
                 ["output (incl. thinking)" (* 5 (reduce + (map :out all)))]
                 ["  of which thinking" (* 5 (reduce + (map :think all)))]]]
    (println (format "%-40s %7s" k (pct (/ v total))))))

(println "\n# Worker context per call (tokens), p50 p90 max")
(println (q (map ctx (mapcat :calls (concat (:worker by-role) (:worker-continuation by-role)))) [0.5 0.9 0.999]))

(println "\n# Rollover simulation (Workers): saving vs today's 350k")
(defn seq-of [s] (let [cs (:calls s)] (vec (for [i (range (count cs))] {:g (if (zero? i) (ctx (cs 0)) (max 0 (- (ctx (cs i)) (ctx (cs (dec i)))))) :out (:out (cs i))}))))
(defn sim [sq R calls reor]
  (loop [i 0 tot 0 acc {:read 0 :write 0 :out 0}]
    (if (= i (count sq)) acc
        (let [{:keys [g out]} (sq i) t (+ tot g)
              [t acc] (if (> t R) [(+ 7000 reor) (-> acc (update :read + (* calls (+ 7000 (/ reor 2)))) (update :write + reor) (update :out + (* calls 400)))] [t acc])]
          (recur (inc i) t (-> acc (update :read + tot) (update :write + (max 0 (- t tot))) (update :out + out)))))))
(defn wc [{:keys [read write out]}] (+ (* crw read) (* 2 write) (* 5 out)))
(let [seqs (mapv seq-of (filter (comp seq :calls) (concat (:worker by-role) (:worker-continuation by-role))))
      b (wc (apply merge-with + (map #(sim % 1e12 0 0) seqs)))]
  (doseq [R [250000 200000 150000 120000 100000] [calls reor] [[5 12400] [10 30000] [20 60000]]]
    (println (format "rollover at %dk, re-orientation %d calls/%dk tokens: %s" (quot R 1000) calls (quot reor 1000)
                     (pct (- 1 (/ (wc (apply merge-with + (map #(sim % R calls reor) seqs))) b)))))))