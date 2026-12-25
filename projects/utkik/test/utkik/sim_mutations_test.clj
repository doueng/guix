(ns utkik.sim-mutations-test
  "Proof that utkik.sim-test would notice: each bug in sim/mutations.edn is
  planted in the running source, found by the same cases, cut to a short
  tape and taken out again."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [utkik.sim.world :as world]))

(defn- load-source! [text] (binding [*ns* *ns*] (load-string text)))

(defn- without-chunk
  "The first of TAPE less N stimuli in a row that FAILS? still accepts, or nil."
  [fails? tape n]
  (some (fn [k] (let [less (into (subvec tape 0 k) (subvec tape (min (count tape) (+ k n))))]
                  (when (fails? less) less)))
        (range 0 (count tape) n)))

(defn- shorten
  "TAPE with chunks taken out, large ones first, while FAILS? accepts it.
  test.check takes one stimulus at a time and needs minutes for that."
  [fails? tape]
  (loop [tape tape n (max 1 (quot (count tape) 2))]
    (if-let [less (without-chunk fails? tape n)]
      (recur less (max 1 (min n (quot (count less) 2))))
      (if (= 1 n) tape (recur tape (quot n 2))))))

(defn- hunt
  "The violation the simulation reports first, with its shortened tape, or nil
  after 400 cases."
  []
  (some (fn [i]
          (let [c (gen/generate world/g-case 30 (+ 919 i))
                kind-of #(:kind (:violation (world/run-tape %)))]
            (when-let [kind (kind-of c)]
              ;; Shortening may not wander off to another failure.
              {:kind kind :runs (inc i)
               :case (assoc c :tape (shorten #(= kind (kind-of (assoc c :tape %))) (:tape c)))})))
        (range 400)))

(deftest planted-bugs-are-caught
  (doseq [{:keys [name file edits caught-as]} (edn/read-string (slurp (io/resource "utkik/sim/mutations.edn")))]
    (testing name
      (let [source (slurp (io/resource file))]
        (doseq [[from _] edits]
          (is (some? (str/index-of source from)) "the code to break is there")
          (is (= (str/index-of source from) (str/last-index-of source from)) "and only once"))
        (try
          (load-source! (reduce (fn [s [from to]] (str/replace-first s from to)) source edits))
          (let [{:keys [kind runs case]} (hunt)]
            (println "planted" name "->" kind "in case" runs "shortened to" (pr-str case))
            (is (contains? caught-as kind))
            (is (>= 15 (count (:tape case)))))
          (finally (load-source! source)))))))
