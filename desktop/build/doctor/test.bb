#!/usr/bin/env snabb
;; make doctor's report (T464): from facts to sections, fixes and text.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[clojure.test :refer [deftest is testing run-tests]]
         '[clojure.string :as str])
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
    (is (= ["disk" "core dumps" "stale" "services" "workspaces" "checks" "anomalies" "obs alerts"] (map :section r)))
    (is (every? #(= :ok (:level %)) (mapcat :items r)))
    (is (= [] (d/auto-fixes r)))
    (is (str/ends-with? (d/render r) "All well."))))

(deftest disk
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
    (is (str/includes? (:text (first items)) "from vela --help"))
    (is (= "/a/core 44 MB" (:text (first (d/core-items [{:path "/a/core" :bytes 44040192}])))) "not 0.0 GB")
    (is (not-any? (comp :auto :fix) items))))

(deftest stale-splits-services-from-components
  (let [rows [{:id "links" :label "config links" :state :stale :why "1 file" :fix {:cmd "snabb desktop/stow-home" :run [:stow]}}
              {:id "system" :label "system generation" :state :stale :why "x changed" :fix {:cmd "make system" :manual "make system (sudo)"}}
              {:id "home:socratic-serve" :label "socratic-serve" :state :down :why "stopped and disabled" :fix {:cmd "herd start socratic-serve" :run [:herd]}}
              {:id "segel" :state :fresh}]
        r (d/report (assoc base :stale-rows rows))]
    (is (= ["config links: 1 file" "system generation: x changed"] (map :text (section r "stale"))))
    (is (= [:bad] (map :level (section r "services"))))
    (is (= [:stale-refresh] (d/auto-fixes r)))
    (is (nil? (:why (:fix (second (section r "stale"))))) "no why that repeats the command")))

(deftest workspaces-from-jj-tidy
  (let [tidy [{:repo "/r/guix" :actions [{:act :forget-workspace :name "T400-1"}]
               :flags [{:flag :unpushed :count 3} {:flag :leftover-dir :path "/tmp/x"}]}
              {:repo "/r/varv" :status {:error "no repo"}}]
        items (section (d/report (assoc base :tidy tidy)) "workspaces")]
    (is (= ["guix: forget workspace T400-1" "guix: flag leftover-dir" "varv: jj-tidy could not read it: no repo"]
           (map :text items)) "unpushed trunks stay jj-tidy's own report")
    (is (= [:jj-tidy] (keep (comp :auto :fix) items)))))

(deftest anomalies-from-obs-triage
  (let [items (section (d/report (assoc base :anomalies [{:signature "recurring:socratic-serve" :severity :medium
                                                          :title "socratic-serve failed on 5 of the last 7 days" :fix "read why"}]))
                       "anomalies")]
    (is (= [[:warn "socratic-serve failed on 5 of the last 7 days [recurring:socratic-serve]" "read why"]]
           (map (juxt :level :text (comp :cmd :fix)) items)))))

(deftest checks-drift
  (let [items (section (d/report (assoc base :check-problems ["Makefile: x has no rule"] :uncovered ["desktop/bin/new"])) "checks")]
    (is (= [:bad :warn] (map :level items)))))

(deftest alerts-newest-per-key-within-the-day
  (let [as [{:at "2026-12-11T10:00:00Z" :key ":old" :title "Old" :text "gone"}
            {:at "2026-12-12T13:00:00Z" :key ":prebuild" :title "Builder prebuild" :text "failed a"}
            {:at "2026-12-13T02:00:00Z" :key ":prebuild" :title "Builder prebuild" :text "failed b"}
            {:at "2026-12-13T01:00:00Z" :key ":earlyoom" :title "earlyoom killed 3" :text "ld"}]
        texts (map :text (section (d/report (assoc base :alerts as)) "obs alerts"))]
    (is (= 2 (count texts)))
    (is (str/starts-with? (first texts) "earlyoom killed 3, last 2026-12-13T01:00"))
    (is (str/includes? (second texts) "(2 times)"))
    (is (str/ends-with? (second texts) "failed b"))))

(deftest a-crash-alert-about-a-service-that-ran-again-is-history
  (let [as [{:at "2026-12-13T16:41:00Z" :key "[:crash \"view\"]" :title "view was disabled" :text "7 exits"}
            {:at "2026-12-13T16:41:00Z" :key "[:crash \"loop\"]" :title "loop is crash-looping" :text "6 exits"}]
        texts (map :text (section (d/report (assoc base :alerts as :recovered #{"view"})) "obs alerts"))]
    (is (= 1 (count texts)))
    (is (str/starts-with? (first texts) "loop is crash-looping"))))

(deftest a-resolved-alert-is-history
  (let [as [{:at "2026-12-13T02:23:06Z" :key ":prebuild" :title "Builder prebuild" :text "b890 failed"}
            {:at "2026-12-13T05:23:00Z" :key ":prebuild" :resolved true}
            {:at "2026-12-13T06:00:00Z" :key ":earlyoom" :title "earlyoom killed 1 process" :text "x"}
            {:at "2026-12-13T05:00:00Z" :key ":earlyoom" :resolved true}]
        texts (map :text (section (d/report (assoc base :alerts as)) "obs alerts"))]
    (is (= 1 (count texts)) "the prebuild alert a later build resolved is gone")
    (is (str/starts-with? (first texts) "earlyoom killed 1 process") "a resolve before an alert does not hide it")))

(deftest render-lists-only-what-needs-care
  (let [r (d/report (assoc base :cores [{:path "/a/core" :bytes gb}]
                           :stale-rows [{:id "links" :label "config links" :state :stale :why "1 file" :fix {:cmd "snabb desktop/stow-home" :run [:stow]}}]))
        out (d/render r)]
    (is (str/includes? out "✓ disk        /: 40.0 GB free"))
    (is (str/includes? out "fix: snabb desktop/stow-home  [auto]"))
    (is (str/includes? out "fix: rm /a/core"))
    (is (str/includes? out "make doctor FIX=1 runs the [auto] fixes: stale refresh"))))

(deftest subprocess-errors-surface-as-bad-not-ok
  (let [r (d/report (assoc base :stale-rows nil :stale-error "stale exited 1"
                           :tidy nil :tidy-error "jj-tidy exited 1"
                           :anomalies nil :triage-error "obs exited 1"))]
    (is (= [:bad] (map :level (section r "stale"))))
    (is (= [:bad] (map :level (section r "services"))))
    (is (= [:bad] (map :level (section r "workspaces"))))
    (is (= [:bad] (map :level (section r "anomalies"))))
    (is (not (str/includes? (d/render r) "All well.")))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
