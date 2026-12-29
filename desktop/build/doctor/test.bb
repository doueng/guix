#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(classpath/add-classpath (str (fs/path (fs/parent (fs/absolutize *file*)) "../../lib")))
(require '[doctor :as d])

(def gb d/gb)

(def base
  {:disk {:path "/" :free (* 40 gb) :total (* 100 gb)}
   :cores [] :stale-rows [{:id "home" :state :fresh}] :tidy [{:repo "/r/guix" :actions [] :flags []}]
   :describe-action #(str "forget workspace " (:name %)) :describe-flag #(str "flag " (name (:flag %)))
   :check-problems [] :uncovered [] :alerts [] :alerts-since "2026-12-12T12:00:00Z"})

(defn section [report s] (:items (first (filter #(= s (:section %)) report))))

(deftest all-well
  (let [r (d/report base)]
    (is (= ["disk" "core dumps" "stale" "services" "workspaces" "bazel" "checks" "anomalies" "control loops" "obs alerts"] (map :section r)))
    (is (every? #(= :ok (:level %)) (mapcat :items r)))
    (is (= [] (d/auto-fixes r)))))

(deftest disk-thresholds-and-obs-delegation
  (testing "own thresholds when obs has no disk check"
    (is (= :warn (:level (first (d/disk-items {:path "/" :free (* 12 gb) :total (* 100 gb)} nil)))))
    (is (= :bad (:level (first (d/disk-items {:path "/" :free (* 4 gb) :total (* 100 gb)} nil)))))
    (is (= :ok (:level (first (d/disk-items {:path "/" :free (* 40 gb) :total (* 100 gb)} nil))))))
  (testing "obs.alert's check decides when given, so doctor and the alert agree"
    (is (= :bad (:level (first (d/disk-items {:path "/" :free (* 40 gb) :total (* 100 gb)} (constantly [{:urgency :critical}]))))))
    (is (= :ok (:level (first (d/disk-items {:path "/" :free (* 4 gb) :total (* 100 gb)} (constantly nil))))))))

(deftest cores-are-never-auto
  (let [items (section (d/report (assoc base :cores [{:path "/a/core" :bytes (* 1 gb)} {:path "/b/core.12" :bytes (* 7 gb) :from "vela --help"}]))
                       "core dumps")]
    (is (= ["rm /b/core.12" "rm /a/core"] (map (comp :cmd :fix) items)) "biggest first")
    (is (not-any? (comp :auto :fix) items))))

(deftest stale-splits-services-from-components
  (let [rows [{:id "links" :label "config links" :state :stale :why "1 file" :fix {:cmd "snabb desktop/stow-home" :run [:stow]}}
              {:id "system" :label "system generation" :state :stale :why "x changed" :fix {:cmd "make system" :manual "make system (sudo)"}}
              {:id "home:socratic-serve" :label "socratic-serve" :state :down :why "stopped and disabled" :fix {:cmd "herd start socratic-serve" :run [:herd]}}
              {:id "segel" :state :fresh}]
        r (d/report (assoc base :stale-rows rows))]
    (is (= [:warn :warn] (map :level (section r "stale"))))
    (is (= [:bad] (map :level (section r "services"))))
    (is (= [:stale-refresh] (d/auto-fixes r)))
    (is (nil? (:why (:fix (second (section r "stale"))))) "no why that repeats the command")))

(deftest workspaces-and-checks-contracts
  (let [tidy [{:repo "/r/guix" :actions [{:act :forget-workspace :name "T400-1"}]
               :flags [{:flag :unpushed :count 3} {:flag :leftover-dir :path "/tmp/x"}]}
              {:repo "/r/varv" :status {:error "no repo"}}]
        r (d/report (assoc base :tidy tidy :check-problems ["p"] :uncovered ["u"]
                           :anomalies [{:signature "s1" :severity :high :title "t1" :fix "f1"}
                                       {:signature "s2" :severity :medium :title "t2" :fix "f2"}]))]
    (is (= 3 (count (section r "workspaces"))) "unpushed stays out of doctor")
    (is (= [:jj-tidy] (d/auto-fixes r)))
    (is (= [:bad :warn] (map :level (section r "checks"))))
    (is (= [:bad :warn] (map :level (section r "anomalies"))))))

(deftest alert-dedup-recovery-and-resolution
  (let [as [{:at "2026-12-11T10:00:00Z" :key ":old" :title "Old" :text "gone"}
            {:at "2026-12-12T13:00:00Z" :key ":prebuild" :title "Builder prebuild" :text "a"}
            {:at "2026-12-13T02:00:00Z" :key ":prebuild" :title "Builder prebuild" :text "b"}
            {:at "2026-12-13T05:00:00Z" :key ":prebuild" :resolved true}
            {:at "2026-12-13T01:00:00Z" :key ":earlyoom" :resolved true}
            {:at "2026-12-13T06:00:00Z" :key ":earlyoom" :title "earlyoom" :text "x"}
            {:at "2026-12-13T04:00:00Z" :key "[:crash \"view\"]" :title "view" :text "7"}
            {:at "2026-12-13T04:00:00Z" :key "[:crash \"loop\"]" :title "loop" :text "6"}]
        items (section (d/report (assoc base :alerts as :recovered #{"view"})) "obs alerts")]
    (is (= 2 (count items)) "old, resolved-after, and recovered crash alerts are suppressed; resolved-before is kept")
    (is (every? #(= :warn (:level %)) items))))

(deftest only-an-open-past-event-can-be-marked-read
  (let [seen (atom #{})
        entry (gen/hash-map :key (gen/elements [":earlyoom" ":prebuild" "[:disk \"/\" :low]"]) :resolved gen/boolean)
        p (prop/for-all [es (gen/vector entry 0 8)]
            (let [as (map-indexed (fn [i {:keys [key resolved]}]
                                    (cond-> {:key key :at (format "2026-12-13T%02d:00:00Z" i)}
                                      resolved (assoc :resolved true)
                                      (not resolved) (assoc :title key :text "x")))
                                  es)
                  open (set (for [[k xs] (group-by :key es) :when (not (:resolved (last xs)))] k))
                  r (d/report (assoc base :alerts as))]
              (swap! seen conj [(contains? open ":earlyoom") (boolean (seq (disj open ":earlyoom")))])
              (and (= (count open) (count (filter #(= :warn (:level %)) (section r "obs alerts"))))
                   (= (if (open ":earlyoom") [:alert-ack] []) (d/auto-fixes r)))))
        res (tc/quick-check 200 p :seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis)))]
    (is (:pass? res) (pr-str (select-keys res [:seed :shrunk])))
    (is (= 4 (count @seen)) (pr-str @seen))))

(deftest subprocess-errors-surface-as-bad-not-ok
  (let [r (d/report (assoc base :stale-rows nil :stale-error "stale exited 1"
                           :tidy nil :tidy-error "jj-tidy exited 1"
                           :anomalies nil :triage-error "obs exited 1"))]
    (is (= [:bad] (map :level (section r "stale"))))
    (is (= [:bad] (map :level (section r "services"))))
    (is (= [:bad] (map :level (section r "workspaces"))))
    (is (= [:bad] (map :level (section r "anomalies"))))
    (is (= 4 (:bad (d/summary r))))))

(deftest stale-bazel-downloads-warn-with-auto-fix
  (let [r (d/report (assoc base :bazel-stale-downloads [{:path "/x/sha256/aaaa" :bytes (* 120 1000000)}]))]
    (is (= [:warn] (map :level (section r "bazel"))))
    (is (= [:bazel-bases] (d/auto-fixes r)))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
