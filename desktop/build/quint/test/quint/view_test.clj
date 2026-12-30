(ns quint.view-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [quint.view :as view]))

(deftest format-label-supports-flat-nested-and-parallel-regions
  (is (= "Paying" (view/format-label "Paying")))
  (is (= "Active / Verify" (view/format-label ["Active" "Verify"])))
  (is (= "Playback: Playing | Volume: Muted"
         (view/format-label {:Volume "Muted" :Playback "Playing"}))))

(deftest render-trace-projects-plain-english-and-liveness-loops
  (let [v {:state (fn [{:keys [n mode]}] (str (name mode) " (n=" n ")"))
           :step (fn [a b] (if (> (:n b) (:n a)) "increments" "resets"))}
        out (view/render-trace v {:states [{:n 0 :mode :Idle} {:n 1 :mode :Busy} {:n 0 :mode :Idle}]
                                  :loop 0}
                               :rule "neverDown")]
    (is (str/includes? out "Broken rule `neverDown`"))
    (is (str/includes? out "1. Idle (n=0)"))
    (is (str/includes? out "2.  --[increments]--> Busy (n=1)"))
    (is (str/includes? out "3.  --[resets]--> Idle (n=0)"))
    (is (str/includes? out "loops back to step 1 (Idle (n=0))"))))

(deftest project-graph-preserves-breaks-vs-may-break-and-flags-crowded-charts
  (testing "identical labels that disagree on broken rules become :may-break with warning"
    (let [v {:state (fn [{:keys [phase]}] (name phase))
             :step (fn [_ to] (str "enter " (name (:phase to))))}
          s0 {:phase :Active :bad? false}
          s1 {:phase :Active :bad? true}
          s2 {:phase :Done :bad? true}
          {:keys [mermaid states warnings]} (view/render-mermaid v [[s0 s1 s2]]
                                                                 :broken {s1 #{"capRespected"}
                                                                          s2 #{"landsSettled"}})]
      (is (= :may-break (get-in (first states) [:fault :status])))
      (is (= :breaks (get-in (second states) [:fault :status])))
      (is (some #(str/includes? % "merges states with different rule outcomes") warnings))
      (is (str/includes? mermaid "[MAY BREAK: capRespected]"))
      (is (str/includes? mermaid "[BREAKS: landsSettled]"))))
  (testing "self-loops collapse and >max-arrows emits a readability warning"
    (let [v {:state (fn [x] (str "S" (:n x)))
             :step (fn [_ _] "step")}
          chain (mapv #(hash-map :n %) (range 5))
          {:keys [edges warnings]} (view/project-graph v [chain [{:n 0} {:n 0}]] :max-arrows 3)]
      (is (= 4 (count edges)) "self-loop on S0 is suppressed")
      (is (some #(str/includes? % "chart has 4 arrows (> 3)") warnings)))))

(def ^:private repo-root
  (str (fs/canonicalize (fs/path (fs/parent (fs/absolutize *file*)) "../../../../.."))))

(deftest load-view-loads-varv-workflow-view
  (let [vpath (str (fs/path repo-root "projects/varv/verify/quint/workflow_view.clj"))
        v (view/load-view vpath)
        trace [{:status :Active :phase :Implement :landing false :landed false}
               {:status :Active :phase :Verify :landing false :landed false}
               {:status :Done :phase :Review :landing false :landed false}
               {:status :Done :phase :Review :landing false :landed true}]
        {:keys [mermaid edges warnings]} (view/render-mermaid v [trace])]
    (is (empty? warnings))
    (is (= 3 (count edges)))
    (is (str/includes? mermaid "title: \"varv wf lifecycle\""))
    (is (str/includes? mermaid "final gate passes"))
    (is (str/includes? mermaid "lands on trunk"))))
