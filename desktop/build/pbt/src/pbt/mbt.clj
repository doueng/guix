(ns pbt.mbt
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [quint.core :as quint]))

(defn- picks [m]
  (into {} (for [[k v] m :when (= "Some" (get v "tag"))] [(keyword k) (quint/itf-value (get v "value"))])))

(defn trace-states
  [text]
  (vec (for [st (get (json/parse-string text) "states")]
         (into {:action (get st "mbt::actionTaken") :picks (picks (get st "mbt::nondetPicks"))}
               (for [[k v] (dissoc st "#meta" "mbt::actionTaken" "mbt::nondetPicks")]
                 [(keyword (last (str/split k #"::"))) (quint/itf-value v)])))))

(defn traces
  [file main n & {:keys [seed max-steps] :or {seed 1 max-steps 30}}]
  (let [dir (fs/create-temp-dir {:prefix "pbt-mbt"})]
    (try
      (let [{:keys [exit out err]} (p/sh {:dir (str dir)} "quint" "run" "--main" main "--mbt" "--max-samples" (str n)
                                         "--n-traces" (str n) "--max-steps" (str max-steps) "--seed" (str seed)
                                         "--out-itf" "t{seq}.itf.json" (str (fs/absolutize file)))]
        (when-not (zero? exit) (throw (ex-info (str "quint run failed: " out err) {})))
        (vec (for [f (sort-by #(parse-long (re-find #"\d+" (fs/file-name %))) (fs/glob dir "t*.itf.json"))]
               (trace-states (slurp (str f))))))
      (finally (fs/delete-tree dir)))))

(defn divergence-signature
  [{:keys [action problem quint real]}]
  [(first action) problem
   (vec (sort (for [k (keys quint) :when (not= (get quint k) (get real k))] k)))])

(defn replay
  [{:keys [file main replay]} n & opts]
  (let [f @(requiring-resolve replay)
        ts (apply traces file main n opts)
        ds (vec (keep-indexed (fn [i t] (some-> (f t) (assoc :trace i))) ts))]
    {:traces (count ts)
     :steps (reduce + (map (comp dec count) ts))
     :actions (into (sorted-map) (frequencies (keep :action (mapcat rest ts))))
     :divergences ds
     :signatures (frequencies (map divergence-signature ds))}))
