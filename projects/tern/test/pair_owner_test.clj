(ns pair-owner-test
  (:require [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [tern.pair.owner :as owner]))

(def views [:varv :utkik])

(defn apply-step
  [held who action]
  (case action :stop nil :start who held))

(defn tick
  [held shown who rows]
  (let [rows (when (= who shown) rows)
        a (owner/step held who rows)]
    [(apply-step held who a) a]))

(def gen-run
  (gen/let [start (gen/elements [nil :varv :utkik :manual])
            phases (gen/vector (gen/tuple (gen/elements [nil :varv :utkik])
                                          (gen/choose 3 40)
                                          (gen/vector (gen/elements views) 0 12))
                               1 8)]
    {:start start :phases phases}))

(defn run-ok?
  [{:keys [start phases]}]
  (reduce
   (fn [held [shown rows order]]
     (let [
           syncs (concat order views views)
           [held' bad]
           (reduce (fn [[h bad] who]
                     (let [[h' a] (tick h shown who rows)]
                       [h' (or bad
                               (and (#{:stop :resize} a) (not= h who))
                               (and (= :manual h) (not= h h')))]))
                   [held false] syncs)
           [held'' changed] (reduce (fn [[h ch] who]
                                      (let [[h' a] (tick h shown who rows)]
                                        [h' (or ch (#{:stop :start} a))]))
                                    [held' false] views)
           want (cond (= :manual held') :manual (nil? shown) nil :else shown)]
       (if (or bad changed (not= held'' held') (not= want held'))
         (reduced ::fail)
         held')))
   start phases))

(def p (prop/for-all [r gen-run] (not= ::fail (run-ok? r))))

(let [n (or (some-> (first *command-line-args*) parse-long) 500)
      seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis))
      r (tc/quick-check n p {:seed seed})]
  (println (if (:pass? r) "ok  " "FAIL") "pair owner:" n "runs, seed" seed
           (if (:pass? r) "" (pr-str (get-in r [:shrunk :smallest]))))
  (System/exit (if (:pass? r) 0 1)))
