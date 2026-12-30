#!/usr/bin/env snabb
(ns lenses-hud-e2e
  "Property-based schema/budget checks and isolated nested-segel E2E + frame-budget
  benchmark for `segel.lenses` (Tier-A HUD lenses for `malm-hole` and `varv`/`facts`).

  Always runs against a throwaway nested `segel` via `desktop/lib/nested_segel.clj`;
  never touches the user's live compositor socket."
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private repo-root
  (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))

(cp/add-classpath (str repo-root "/projects/segel/src/clj"))
(cp/add-classpath (str repo-root "/desktop/lib"))

(require '[nested-segel :as ns-segel]
         '[segel.lenses :as lenses]
         '[segel.ui :as ui])

(def ^:private lenses-clj-path
  (str repo-root "/projects/segel/src/clj/segel/lenses.clj"))

(def ^:private malm-hole-bin
  (str repo-root "/desktop/bin/malm-hole"))

(def ^:private ring-grid-malm
  (str repo-root "/projects/malm/lib/alg/ring_grid.malm"))

(def ^:private gen-ident
  (gen/fmap #(str "v" %) (gen/choose 0 999)))

(def ^:private gen-type
  (gen/elements [:u8 :u32 :u64 :i32 :i64 :usize :bool :RowSpan [:slice :u8]]))

(def ^:private gen-val
  (gen/one-of [gen/small-integer gen/boolean (gen/elements ["abc" {:head 2 :rows 8} [1 2 3]])]))

(def ^:private gen-hole-entry
  (gen/let [n-binds (gen/frequency [[4 (gen/choose 0 8)] [2 (gen/choose 12 45)] [1 (gen/choose 60 120)]])
            reached? gen/boolean
            base-idx (gen/choose 0 500)
            tys (gen/vector gen-type n-binds)
            vals (gen/vector gen-val n-binds)
            line (gen/choose 1 500)
            col (gen/choose 1 80)
            exp-t gen-type]
    (let [names (mapv #(str "v" (+ base-idx %)) (range n-binds))]
      {:id (keyword "hole" (str "h" line))
       :line line
       :col col
       :declared-type exp-t
       :expected-type exp-t
       :reached? reached?
       :hit-count (if reached? 1 0)
       :gamma (into (sorted-map) (map vector names tys))
       :sigma (if reached? (into (sorted-map) (map vector names vals)) {})})))

(def ^:private gen-hole-edn
  (gen/frequency
   [[4 (gen/let [holes (gen/vector gen-hole-entry 1 3)
                 has-fill? gen/boolean
                 fill-ok? gen/boolean
                 n-ens (gen/choose 0 5)]
         (cond-> {:ok true
                  :file "projects/malm/lib/alg/ring_grid.malm"
                  :fn "ring-grid-phys"
                  :total? true
                  :ret-type :usize
                  :args [{:head 3 :rows 10} 4]
                  :requires [{:name "valid-y" :expr "(< y rows)" :passed? true}]
                  :ensures (vec (for [i (range n-ens)]
                                  {:name (str "ens-" i) :expr "(< res rows)"}))
                  :holes holes
                  :elapsed-ms 8.4}
           has-fill? (assoc :fill-check (if fill-ok?
                                          {:expr "(+ head y)" :ok true :value 7 :ensures-passed? true}
                                          {:expr "0usize" :ok false :trap :postcondition :ensures-passed? false}))))]
    [1 (gen/return {:ok false
                    :error :type-error
                    :file "broken.malm"
                    :message "expected usize, got bool"})]]))

(def ^:private gen-status-map
  (gen/frequency
   [[1 (gen/return {:title "Varv & Facts"
                    :note "obs idle"
                    :varv {:threads [] :asks []}
                    :facts []})]
    [4 (gen/let [n-threads (gen/frequency [[4 (gen/choose 0 8)] [1 (gen/choose 15 50)]])
                 n-asks (gen/choose 0 6)
                 n-facts (gen/frequency [[4 (gen/choose 0 8)] [1 (gen/choose 15 50)]])
                 st-choices (gen/vector (gen/elements [:running :done :waiting :ask :failed :paused]) n-threads)
                 fact-tones (gen/vector (gen/elements [:ok :warn :danger nil]) n-facts)]
         {:title "Varv & Facts"
          :note "obs live"
          :varv {:queue (when (pos? n-threads) {:active (min 4 n-threads) :cap 4 :queued (max 0 (- n-threads 4))})
                 :threads (vec (map-indexed
                                (fn [i st]
                                  {:id (str "T" (+ 1000 i))
                                   :title (str "Task " i)
                                   :status st
                                   :phase "implement"
                                   :repo "guix"
                                   :worker (str "W" (+ 1300 i))
                                   :progress (when (= st :running) (/ (double (mod i 10)) 10.0))})
                                st-choices))
                 :asks (vec (for [i (range n-asks)]
                              {:id (str "a" i) :thread (str "T" (+ 1000 i))
                               :kind :question :summary (str "Confirm option " i)}))}
          :facts (vec (map-indexed
                       (fn [i tone]
                         (cond-> {:label (str "metric-" i)
                                  :value (str (* 10 (inc i)) " ms")
                                  :note "p50"}
                           tone (assoc :tone tone)
                           (zero? (mod i 2)) (assoc :meter (/ (double (mod i 10)) 10.0))))
                       fact-tones))})]]))

(defn- collect-texts
  "Collect every rendered `:text` string from a declarative UI tree."
  [tree]
  (let [acc (transient [])]
    (letfn [(walk [n]
              (when (map? n)
                (when-let [t (:text n)] (conj! acc t))
                (doseq [ch (:children n)] (walk ch))))]
      (walk tree)
      (persistent! acc))))

(defn- any-text-includes? [texts needle]
  (boolean (some #(str/includes? % needle) texts)))

(defn- hole-content-preserved?
  "Verify that rendered UI text preserves function name, contracts, Gamma/sigma bindings,
  fill-check outcome, or error details (with explicit overflow marker when truncated)."
  [h texts]
  (if-not (:ok h)
    (and (any-text-includes? texts (name (or (:error h) :error)))
         (any-text-includes? texts (or (:message h) "")))
    (let [all-contracts (concat (map #(str "req " (:name %)) (:requires h))
                                (map #(str "ens " (:name %)) (:ensures h)))
          shown-contracts (if (<= (count all-contracts) 6) all-contracts (take 5 all-contracts))
          first-h (first (:holes h))
          env-names (sort (distinct (concat (keys (:gamma first-h)) (keys (:sigma first-h)))))
          shown-envs (if (<= (count env-names) 10) env-names (take 9 env-names))]
      (and (any-text-includes? texts (:fn h))
           (every? #(any-text-includes? texts %) shown-contracts)
           (or (<= (count all-contracts) 6) (any-text-includes? texts " more"))
           (every? (fn [nm]
                     (and (any-text-includes? texts nm)
                          (if (contains? (:sigma first-h) nm)
                            (any-text-includes? texts (let [v (get (:sigma first-h) nm)]
                                                        (if (string? v) v (pr-str v))))
                            (any-text-includes? texts "<unreached>"))))
                   shown-envs)
           (or (<= (count env-names) 10) (any-text-includes? texts " more"))
           (or (nil? (:fill-check h))
               (any-text-includes? texts (:expr (:fill-check h))))))))

(defn- status-content-preserved?
  "Verify that rendered UI text preserves threads, asks, and facts (or idle when empty)."
  [s texts]
  (let [threads (get-in s [:varv :threads])
        asks (get-in s [:varv :asks])
        facts (:facts s)]
    (if (and (empty? threads) (empty? asks) (empty? facts))
      (any-text-includes? texts "idle")
      (let [t-cap (if (get-in s [:varv :queue]) 6 7)
            shown-t (if (<= (count threads) (inc t-cap)) threads (take t-cap threads))
            shown-a (if (<= (count asks) 4) asks (take 3 asks))
            shown-f (if (<= (count facts) 8) facts (take 7 facts))]
        (and (every? #(any-text-includes? texts (:id %)) shown-t)
             (every? #(any-text-includes? texts (:summary %)) shown-a)
             (every? #(any-text-includes? texts (:label %)) shown-f))))))

(defn- check-lens-properties! [seed trials]
  (let [reach (atom #{})
        mark! (fn [k pred] (when pred (swap! reach conj k)))
        p-hole
        (prop/for-all [h gen-hole-edn]
          (let [hud-data (lenses/hole-hud-data h)
                hud-tree (ui/build-ui-tree {:hud hud-data} [1600 1000])
                glass-tree (lenses/hole-ui-tree h)
                v-hud (lenses/validate-ui-tree hud-tree)
                v-glass (lenses/validate-ui-tree glass-tree)
                hud-texts (collect-texts hud-tree)
                glass-texts (collect-texts glass-tree)]
            (mark! :hole-ok (:ok h))
            (mark! :hole-err (not (:ok h)))
            (mark! :hole-fill (some? (:fill-check h)))
            (mark! :hole-overflow (some #(> (count (:gamma %)) 10) (:holes h)))
            (and (:valid? v-hud)
                 (:valid? v-glass)
                 (<= (:node-count v-hud) lenses/ui-nodes-max)
                 (<= (:node-count v-glass) lenses/ui-nodes-max)
                 (<= (:max-depth v-hud) lenses/ui-max-depth)
                 (<= (:max-depth v-glass) lenses/ui-max-depth)
                 (map? (:blur glass-tree))
                 (= :wallpaper (:backdrop glass-tree))
                 (number? (:border glass-tree))
                 (string? (:border-color glass-tree))
                 (hole-content-preserved? h hud-texts)
                 (hole-content-preserved? h glass-texts))))
        p-status
        (prop/for-all [s gen-status-map]
          (let [hud-data (lenses/status-hud-data s)
                hud-tree (ui/build-ui-tree {:hud hud-data} [1600 1000])
                glass-tree (lenses/status-ui-tree s)
                v-hud (lenses/validate-ui-tree hud-tree)
                v-glass (lenses/validate-ui-tree glass-tree)
                hud-texts (collect-texts hud-tree)
                glass-texts (collect-texts glass-tree)]
            (mark! :status-threads (seq (get-in s [:varv :threads])))
            (mark! :status-asks (seq (get-in s [:varv :asks])))
            (mark! :status-facts (seq (:facts s)))
            (mark! :status-empty (and (empty? (get-in s [:varv :threads]))
                                      (empty? (get-in s [:varv :asks]))
                                      (empty? (:facts s))))
            (and (:valid? v-hud)
                 (:valid? v-glass)
                 (<= (:node-count v-hud) lenses/ui-nodes-max)
                 (<= (:node-count v-glass) lenses/ui-nodes-max)
                 (<= (:max-depth v-hud) lenses/ui-max-depth)
                 (<= (:max-depth v-glass) lenses/ui-max-depth)
                 (map? (:blur glass-tree))
                 (= :wallpaper (:backdrop glass-tree))
                 (status-content-preserved? s hud-texts)
                 (status-content-preserved? s glass-texts))))
        r1 (tc/quick-check trials p-hole :seed seed)
        r2 (tc/quick-check trials p-status :seed (inc seed))
        want-reach #{:hole-ok :hole-err :hole-fill :hole-overflow
                     :status-threads :status-asks :status-facts :status-empty}
        missing-reach (remove @reach want-reach)]
    {:ok (and (true? (:pass? r1)) (true? (:pass? r2)) (empty? missing-reach))
     :seed seed
     :hole-trials (:num-tests r1)
     :status-trials (:num-tests r2)
     :reached (vec (sort @reach))
     :missing-reach (vec missing-reach)
     :hole-fail (when-not (:pass? r1) {:seed (:seed r1) :shrunk (get-in r1 [:shrunk :smallest]) :fail (:fail r1)})
     :status-fail (when-not (:pass? r2) {:seed (:seed r2) :shrunk (get-in r2 [:shrunk :smallest]) :fail (:fail r2)})}))

(defn- percentile [xs p]
  (let [s (vec (sort xs))
        n (count s)]
    (if (zero? n)
      0.0
      (let [idx (min (dec n) (long (Math/floor (* (/ p 100.0) (dec n)))))]
        (double (nth s idx))))))

(defn- produce-real-hole-edn [tmp-dir]
  (let [src (slurp ring-grid-malm)
        planted (str/replace-first src "(+ head y)" "(hole :usize :hole/phys-offset)")
        malm-path (str tmp-dir "/ring_grid_hole.malm")
        _ (spit malm-path planted)
        r (p/shell {:out :string :err :string :continue true}
                   malm-hole-bin malm-path
                   "--fn" "ring-grid-phys"
                   "--args" "[{:head 3 :rows 10} 4]"
                   "--fill" "(+ head y)"
                   "--edn")]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "malm-hole failed: " (:err r)) {:exit (:exit r)})))
    (edn/read-string (:out r))))

(def ^:private sample-status
  {:title "Varv & Facts"
   :note "asahi-m1 · 60 Hz"
   :varv {:queue {:active 2 :cap 4 :queued 0 :note "nominal"}
          :threads [{:id "T1106" :title "06-RUNA 80/20" :status :running :phase "implement" :repo "guix" :worker "W1385" :progress 0.85}
                    {:id "T1104" :title "SLIP equiv" :status :done :phase "landed" :repo "malm" :worker "W1378"}
                    {:id "T1105" :title "MINNE hooks" :status :waiting :phase "review" :repo "varv" :worker "W1380"}]
          :asks [{:id "a42" :thread "T1105" :kind :review :summary "Approve hook schema"}]}
   :facts [{:label "land! conflicts" :value "3.3%" :meter 0.033 :tone :ok :note "35/1062 workers"}
           {:label "CST round-trip" :value "100%" :meter 1.0 :tone :ok :note "byte-exact"}
           {:label "Frame budget" :value "16.67 ms" :meter 0.06 :tone :ok :note "60 Hz panel"}]})

(def ^:private test-display-bin
  (str repo-root "/desktop/bin/test-display"))

(defn- run-nested-segel-bench! []
  (let [tmp (str (fs/create-temp-dir {:prefix "segel-lenses-e2e-"}))
        disp (str "runa-lenses-" (rand-int 1000000))
        hole-edn (produce-real-hole-edn tmp)
        ;; Pre-start the throwaway display so nested-segel/start!'s 20 s readiness window
        ;; covers only segel's own startup rather than cold sway/dbus initialization.
        td-start (p/shell {:out :string :err :string :continue true}
                          test-display-bin "--name" disp "start")
        _ (when-not (zero? (:exit td-start))
            (fs/delete-tree tmp)
            (throw (ex-info (str "test-display start failed: " (:err td-start)) {:exit (:exit td-start)})))
        segel-handle (atom nil)]
    (try
      (reset! segel-handle (ns-segel/start! tmp disp))
      ;; Load segel.lenses inside the isolated nested segel and exercise both open-hud!
      ;; and direct natives.zig glass UI trees while timing real compositor frames.
      (let [res
            (ns-segel/ctl
             @segel-handle
             (list 'do
                   (list 'load-file lenses-clj-path)
                   (list 'let
                         ['f '(fn [s] @(ns-resolve 'segel.main s))
                          'ui-st '(fn [] @@(ns-resolve 'segel.main 'ui-state))
                          'hole-edn hole-edn
                          'status-map sample-status
                          'sample-frames
                          '(fn [n]
                             ;; Warm up 5 frames before measuring to exclude one-shot font atlas misses.
                             (dotimes [_ 5] (segel.core/render-now!))
                             (vec (for [_ (range n)]
                                    (do (segel.core/render-now!)
                                        (:last-us (segel.core/perf))))))]
                         '(do
                            (swap! @(ns-resolve 'segel.main 'wm) assoc :output [1600 1000])
                            (segel.core/set-visuals! {:blur true :glass true})
                            ;; 1. Baseline: no overlay
                            ((f 'close-overlays!))
                            (segel.core/commit-ui! nil)
                            (let [base-us (sample-frames 30)
                                  ;; 2. open-hud! + hud-update! with malm-hole closure lens
                                  t0 (segel.core/clock-us)
                                  g ((f 'open-hud!) (segel.lenses/hud-opts {:title "Malm Hole"}))
                                  hole-hud (segel.lenses/hole-hud-data hole-edn)
                                  upd1 ((f 'hud-update!) g hole-hud)
                                  t1 (segel.core/clock-us)
                                  hole-hud-open? ((f 'hud-open?))
                                  hole-hud-tree (segel.ui/build-ui-tree {:hud (:hud (ui-st))} [1600 1000])
                                  hole-hud-val (segel.lenses/validate-ui-tree hole-hud-tree)
                                  hole-hud-us (sample-frames 30)
                                  ;; 3. hud-update! with compact varv/facts status lens
                                  t2 (segel.core/clock-us)
                                  status-hud (segel.lenses/status-hud-data status-map)
                                  upd2 ((f 'hud-update!) g status-hud)
                                  t3 (segel.core/clock-us)
                                  status-hud-tree (segel.ui/build-ui-tree {:hud (:hud (ui-st))} [1600 1000])
                                  status-hud-val (segel.lenses/validate-ui-tree status-hud-tree)
                                  status-hud-us (sample-frames 30)
                                  ;; 4. Escape closes HUD and stops stale updates
                                  _ ((f 'handle-event!) {:kind :overlay-key :a 1 :b 1})
                                  after-esc-open? ((f 'hud-open?))
                                  stale-upd ((f 'hud-update!) g {:title "stale"})
                                  ;; 5. Direct natives.zig glass panel (hole-ui-tree with :blur map & :backdrop :wallpaper)
                                  t4 (segel.core/clock-us)
                                  hole-glass (segel.lenses/hole-ui-tree hole-edn {:viewport [1600 1000]})
                                  hole-glass-val (segel.lenses/validate-ui-tree hole-glass)
                                  _ (segel.core/commit-ui! (segel.lenses/wrap-viewport hole-glass [1600 1000]))
                                  t5 (segel.core/clock-us)
                                  hole-glass-us (sample-frames 30)
                                  ;; 6. Direct natives.zig glass panel (status-ui-tree)
                                  t6 (segel.core/clock-us)
                                  status-glass (segel.lenses/status-ui-tree status-map {:viewport [1600 1000]})
                                  status-glass-val (segel.lenses/validate-ui-tree status-glass)
                                  _ (segel.core/commit-ui! (segel.lenses/wrap-viewport status-glass [1600 1000]))
                                  t7 (segel.core/clock-us)
                                  status-glass-us (sample-frames 30)]
                              (segel.core/commit-ui! nil)
                              {:base-us base-us
                               :hole-hud {:open-us (- t1 t0) :updated? upd1 :open? hole-hud-open?
                                          :sections (mapv :id (:sections (:hud (ui-st))))
                                          :val hole-hud-val :frame-us hole-hud-us}
                               :status-hud {:update-us (- t3 t2) :updated? upd2
                                            :val status-hud-val :frame-us status-hud-us}
                               :esc {:open-after-esc? after-esc-open? :stale-update? stale-upd}
                               :hole-glass {:commit-us (- t5 t4) :val hole-glass-val :frame-us hole-glass-us}
                               :status-glass {:commit-us (- t7 t6) :val status-glass-val :frame-us status-glass-us}})))))]
        (when-not (map? res)
          (throw (ex-info (str "nested segel ctl returned non-map: " (pr-str res)) {})))
        (let [base-p50 (percentile (:base-us res) 50)
              base-p95 (percentile (:base-us res) 95)
              summarize (fn [k]
                          (let [m (get res k)
                                p50 (percentile (:frame-us m) 50)
                                p95 (percentile (:frame-us m) 95)
                                delta-ms (/ (- p50 base-p50) 1000.0)]
                            {:open-or-commit-ms (/ (double (or (:open-us m) (:update-us m) (:commit-us m) 0)) 1000.0)
                             :valid? (get-in m [:val :valid?])
                             :node-count (get-in m [:val :node-count])
                             :max-depth (get-in m [:val :max-depth])
                             :utf8-bytes (get-in m [:val :utf8-bytes])
                             :frame-p50-ms (/ p50 1000.0)
                             :frame-p95-ms (/ p95 1000.0)
                             :delta-p50-ms delta-ms}))
              hh (summarize :hole-hud)
              sh (summarize :status-hud)
              hg (summarize :hole-glass)
              sg (summarize :status-glass)
              all-under-budget? (every? #(<= (:delta-p50-ms %) 1.0) [hh sh hg sg])
              ok? (and (:open? (:hole-hud res))
                       (:updated? (:hole-hud res))
                       (:updated? (:status-hud res))
                       (false? (:open-after-esc? (:esc res)))
                       (false? (:stale-update? (:esc res)))
                       (every? :valid? [hh sh hg sg])
                       all-under-budget?)]
          {:ok ok?
           :base-p50-ms (/ base-p50 1000.0)
           :base-p95-ms (/ base-p95 1000.0)
           :budget-ms 16.67
           :delta-target-ms 1.0
           :under-budget? all-under-budget?
           :hole-hud hh
           :status-hud sh
           :hole-glass hg
           :status-glass sg
           :esc (:esc res)}))
      (finally
        (when-let [h @segel-handle] (ns-segel/stop! h))
        (p/shell {:out :string :err :string :continue true}
                 test-display-bin "--name" disp "stop")
        (fs/delete-tree tmp)))))

(defn- parse-opt [args flag default-val]
  (if-let [idx (first (keep-indexed (fn [i a] (when (= a flag) i)) args))]
    (Long/parseLong (nth args (inc idx)))
    default-val))

(defn -main [& args]
  (let [args (vec args)
        edn? (some #{"--edn"} args)
        props-only? (some #{"--props-only"} args)
        seed (parse-opt args "--seed"
                        (if-let [env-s (System/getenv "LENSES_SEED")]
                          (Long/parseLong env-s)
                          (System/currentTimeMillis)))
        trials (parse-opt args "--trials" 80)
        prop-res (check-lens-properties! seed trials)
        e2e-res (when-not props-only? (run-nested-segel-bench!))
        out (cond-> {:ok (and (:ok prop-res) (or props-only? (:ok e2e-res)))
                     :props prop-res}
              e2e-res (assoc :nested-segel e2e-res))]
    (if edn?
      (pp/pprint out)
      (do
        (println (if (:ok prop-res) "ok  " "FAIL")
                 "segel.lenses properties:"
                 (:hole-trials prop-res) "hole +" (:status-trials prop-res) "status trials,"
                 "seed" (:seed prop-res)
                 "reached" (count (:reached prop-res)) "/ 8 branches")
        (when-not (:ok prop-res)
          (println "  replay: LENSES_SEED=" (:seed prop-res) " projects/segel/test/lenses_hud_e2e.bb --props-only")
          (when (seq (:missing-reach prop-res)) (println "  missing-reach:" (:missing-reach prop-res)))
          (when (:hole-fail prop-res) (println "  hole-fail:" (pr-str (:hole-fail prop-res))))
          (when (:status-fail prop-res) (println "  status-fail:" (pr-str (:status-fail prop-res)))))
        (when e2e-res
          (println (if (:ok e2e-res) "ok  " "FAIL")
                   (format "nested-segel HUD lenses: base=%.3f ms | hole-hud delta=%.3f ms (%d nodes, d=%d) | status-hud delta=%.3f ms (%d nodes, d=%d) | hole-glass delta=%.3f ms (%d nodes, d=%d) | status-glass delta=%.3f ms (%d nodes, d=%d)"
                           (:base-p50-ms e2e-res)
                           (get-in e2e-res [:hole-hud :delta-p50-ms])
                           (get-in e2e-res [:hole-hud :node-count])
                           (get-in e2e-res [:hole-hud :max-depth])
                           (get-in e2e-res [:status-hud :delta-p50-ms])
                           (get-in e2e-res [:status-hud :node-count])
                           (get-in e2e-res [:status-hud :max-depth])
                           (get-in e2e-res [:hole-glass :delta-p50-ms])
                           (get-in e2e-res [:hole-glass :node-count])
                           (get-in e2e-res [:hole-glass :max-depth])
                           (get-in e2e-res [:status-glass :delta-p50-ms])
                           (get-in e2e-res [:status-glass :node-count])
                           (get-in e2e-res [:status-glass :max-depth]))))))
    (if (:ok out) 0 1)))

(when (= (System/getProperty "babashka.file") *file*)
  (System/exit (apply -main *command-line-args*)))
