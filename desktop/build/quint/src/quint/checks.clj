(ns quint.checks
  (:refer-clojure :exclude [test])
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [quint.core :as quint]
            [quint.view :as view]))

(defn models
  [dir only]
  (cond->> (map #(assoc % :path (str (fs/path dir (:file %)))) (edn/read-string (slurp (str (fs/path dir "checks.edn")))))
    (seq only) (filter #(contains? (set only) (:main %)))))

(defn- line [ok? & words]
  (str (if ok? "ok   " "FAIL ") (str/join " " (remove str/blank? words))))

(defn- typecheck [path]
  (let [{:keys [ok? errors]} (quint/typecheck path)]
    {:check :typecheck :path path :ok? ok? :errors errors
     :report (cons (line ok? "typecheck" (fs/file-name path))
                   (for [{:keys [message file line col]} errors] (str "  " file ":" line ":" col " " message)))}))

(defn- test [path main]
  (let [{:keys [ok? passed failed errors traces]} (quint/test path {:main main :seed "0x1" :max-samples 20})]
    {:check :test :path path :main main :ok? ok? :failed failed :traces traces
     :report (concat [(line ok? "test" (fs/file-name path) main
                            (str "(" (count passed) " passed" (when (seq failed) (str ", failed: " (str/join " " failed))) ")"))]
                     (map #(str "  " (:message %)) errors)
                     (for [[t tr] traces] (str "  " t " ended in " (pr-str (last tr)))))}))

(defn- simulate [path main invariants]
  (let [{:keys [ok? status trace errors]} (quint/run path {:main main :invariants invariants :seed "0x1"
                                                           :max-samples 1000 :max-steps 30})]
    {:check :run :path path :main main :ok? ok? :status status :trace trace
     :report (concat [(line ok? "run" (fs/file-name path) main (name status))]
                     (map #(str "  " (:message %)) errors)
                     (when trace [(str "  ended in " (pr-str (last trace)))]))}))

(defn quick
  [models]
  (->> (concat (for [path (distinct (map :path models))] #(typecheck path))
               (for [{:keys [path main]} (distinct (map #(select-keys % [:path :main]) models))] #(test path main))
               (for [{:keys [path main invariants]} models :when (seq invariants)] #(simulate path main invariants)))
       (mapv future-call)
       (mapv deref)))

(defn model-check
  [models]
  (for [[{:keys [path main states] :as m} tla]
        ;; Each compile starts an Apalache JVM; cap concurrency to avoid OOM/gRPC RST_STREAM.
        (map vector models
             (let [jobs (max 1 (or (some-> (System/getenv "QUINT_COMPILE_JOBS") parse-long) 3))
                   compile #(future (quint/compile-tla (:path %) (:main %) (concat (:invariants %) (:properties %))))]
               (into [] (mapcat #(mapv deref (mapv compile %))) (partition-all jobs models))))
        r (quint/model-check path main (assoc m :tla tla))
        :let [counted? (or (nil? states) (= states (:states r)))
              ok? (and (:ok? r) counted?)]]
    (assoc r :check :model-check :path path :main main :ok? ok?
           :report (concat [(line ok? (fs/file-name path) main (:rule r)
                                  (cond (not (:states r)) ""
                                        counted? (str " (" (:states r) " states)")
                                        :else (str " (" (:states r) " states, checks.edn says " states ")")))]
                           (when-not (:ok? r) [(or (:out r) "")])
                           (when (:trace r) [(pr-str (:trace r))])))))

(defn- parse-args
  [args]
  (loop [[a & more] args opts {:flags #{} :only []}]
    (cond
      (nil? a) opts
      (= "--view" a) (recur (rest more) (assoc opts :view (first more)))
      (= "--chart" a) (recur (rest more) (assoc opts :chart (first more)))
      (str/starts-with? a "--") (recur more (update opts :flags conj a))
      :else (recur more (update opts :only conj a)))))

(defn -main
  [dir & args]
  (let [{:keys [flags only view chart]} (parse-args args)
        v (when view (view/load-view view))
        ms (models dir only)
        report! (fn [results]
                  (doseq [r results]
                    (doseq [l (:report r)] (println l))
                    (when (and v (:trace r))
                      (println (view/render-trace v (:trace r) :rule (:rule r)))))
                  results)
        results (concat (when-not (flags "--mc") (report! (quick ms)))
                        (when-not (flags "--quick")
                          (doall (map #(first (report! [%])) (model-check (filter #(seq (concat (:invariants %) (:properties %))) ms))))))]
    (when (and v chart)
      (let [fail-traces (concat (keep :trace results)
                                (for [r results [_ tr] (:traces r)] tr))
            sampled (mapcat (fn [{:keys [path main]}] (quint/sample-traces path main)) ms)
            traces (concat sampled fail-traces)
            broken (reduce (fn [acc r]
                             (if (and (not (:ok? r)) (:trace r) (:rule r))
                               (let [sts (if (map? (:trace r)) (:states (:trace r)) (:trace r))]
                                 (if-let [last-st (last sts)]
                                   (update acc last-st (fnil conj #{}) (:rule r))
                                   acc))
                               acc))
                           {} results)
            {:keys [mermaid warnings]} (view/render-mermaid v traces :broken broken)]
        (spit chart mermaid)
        (println (str "chart written: " chart))
        (doseq [w warnings] (println (str "  warn: " w)))))
    (System/exit (if (every? :ok? results) 0 1))))
