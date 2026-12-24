#!/usr/bin/env snabb
;; Properties of desktop/lib/control_loops.clj: each verdict is :bad exactly when
;; the loop's own counters show it did not do its job, and never :bad when the
;; service is absent (doctor must stay quiet on a desktop without j313 or segel).
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs]
         '[clojure.edn :as edn] '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(classpath/add-classpath (str (fs/path (fs/parent (fs/absolutize *file*)) "../../lib")))
(require '[control-loops :as cl])
(import '[java.time Instant])

(def seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 300))

(defn check [name p]
  (let [r (tc/quick-check trials p :seed seed)]
    (when-not (:pass? r) (println name "seed" seed (pr-str (:shrunk r))))
    (:pass? r)))

;; Swarm: small counts collide on zero often, so idle and busy windows both occur.
(def small (gen/frequency [[3 (gen/return 0)] [2 (gen/choose 1 3)] [1 (gen/choose 4 100000)]]))
(def perf-keys [:client-commits :full-damage :frames])
(defn perf-pair-gen []
  (gen/let [base (gen/vector (gen/choose 0 1000000) 3)
            d (gen/vector small 3)
            drop-key (gen/frequency [[8 (gen/return nil)] [1 (gen/elements perf-keys)]])
            absent (gen/frequency [[8 (gen/return nil)] [1 (gen/elements [:before :after])]])]
    (let [before (zipmap perf-keys base)
          after (zipmap perf-keys (map + base d))
          strip #(if drop-key (dissoc % drop-key) %)]
      {:before (when-not (= absent :before) (strip before))
       :after (when-not (= absent :after) (strip after))
       :d (zipmap perf-keys d) :dropped drop-key :absent absent})))

(deftest segel-idle-is-bad-exactly-on-uncommitted-full-damage
  (is (check "segel-idle"
             (prop/for-all [{:keys [before after d dropped absent]} (perf-pair-gen) ms (gen/choose 500 5000)]
               (let [{:keys [level]} (cl/segel-idle-item before after ms)]
                 (cond absent (= :ok level)
                       dropped (= :warn level)
                       :else (= level (if (and (zero? (:client-commits d)) (pos? (:full-damage d))) :bad :ok))))))))

(def factd-status-gen
  (gen/one-of [(gen/return nil)
               (gen/let [failed small torn small sealed (gen/choose 0 400) cap (gen/elements [nil 384 500])
                         old? (gen/frequency [[6 (gen/return false)] [1 (gen/return true)]])]
                 (cond-> {:failed-ring-batches failed :sealed-count sealed}
                   (not old?) (assoc :torn-bytes torn)
                   cap (assoc :manifest-segs-max cap)))]))

(deftest factd-bad-exactly-on-lost-data-or-dead-frames
  (is (check "factd"
             (prop/for-all [st factd-status-gen age (gen/one-of [(gen/return nil) (gen/return :error) (gen/choose 0 600)]) segel? gen/boolean]
               (let [levels (set (map :level (cl/factd-items st age segel?)))
                     {:keys [failed-ring-batches torn-bytes sealed-count manifest-segs-max]} st
                     lost? (or (pos? (or failed-ring-batches 0)) (pos? (or torn-bytes 0)) (and segel? (nil? age)))
                     warn? (or (nil? torn-bytes) (nil? manifest-segs-max) (= :error age)
                               (>= (/ (double sealed-count) manifest-segs-max) cl/manifest-warn-ratio))]
                 (if (nil? st)
                   (= #{:warn} levels)
                   (and (= lost? (contains? levels :bad))
                        (= warn? (contains? levels :warn))
                        (= (not (or lost? warn?)) (= #{:ok} levels)))))))))

;; Weighted toward an active, mostly healthy scheduler so each dead-loop
;; condition is often the only one, and pol-age clusters near the threshold.
(def j313-gen
  (gen/let [state (gen/frequency [[4 (gen/return "enabled")] [1 (gen/elements ["disabled" nil])]])
            stats? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
            pol-age (gen/frequency [[1 (gen/return nil)] [3 (gen/choose 0 30000)]
                                    [3 (gen/fmap #(+ cl/j313-max-age-ms %) (gen/choose -3 3))]])
            focus-age (gen/frequency [[1 (gen/return nil)] [4 (gen/choose 0 600000)]])
            tgid (gen/frequency [[1 (gen/elements [0 nil])] [4 (gen/return 4242)]])
            comp small foc small normal small]
    {:state state
     :stats (when stats? {:dispatches {:compositor comp :focused foc :normal normal}})
     :policy {:age-ms pol-age} :focus {:age-ms focus-age :compositor-tgid tgid}}))

(deftest j313-bad-exactly-when-active-and-a-loop-is-dead
  (is (check "j313"
             (prop/for-all [st (gen/one-of [(gen/return nil) j313-gen])]
               (let [{:keys [state stats policy focus]} st
                     {:keys [compositor focused]} (:dispatches stats)
                     active? (and (= "enabled" state) stats)
                     dead? (or (nil? (:age-ms policy)) (> (:age-ms policy) cl/j313-max-age-ms)
                               (nil? (:age-ms focus)) (not (pos? (or (:compositor-tgid focus) 0)))
                               (zero? (+ (or compositor 0) (or focused 0))))]
                 (= (:level (cl/j313-item st)) (if (and active? dead?) :bad :ok)))))))

(def now (Instant/parse "2026-12-21T12:00:00Z"))
(defn ago [h] (str (.minusSeconds now (long (* 3600 h)))))

(deftest sim-hunter-bad-exactly-on-a-failed-or-stale-night
  (is (check "sim-hunter"
             (prop/for-all [fetched-h (gen/one-of [(gen/return nil) (gen/choose 0 6)])
                            missing-h (gen/one-of [(gen/return nil) (gen/choose 0 72)])
                            run (gen/one-of [(gen/return nil) (gen/return {:error "not a last-run.edn map"})
                                             (gen/let [h (gen/choose 0 72) ok? gen/boolean]
                                               {:at (ago h) :ok? ok? :error "boom" :h h})])]
               (let [cache (when fetched-h {:fetched-at (ago fetched-h) :last-run run
                                            :missing-since (some-> missing-h ago)})
                     fresh? (and fetched-h (< fetched-h cl/sim-cache-stale-hours))
                     clean? (if (nil? run)
                              (and missing-h (< missing-h cl/sim-stale-hours))
                              (and (:ok? run) (< (:h run) cl/sim-stale-hours)))]
                 (= (:level (cl/sim-hunter-item cache now))
                    (cond (not fresh?) :warn clean? :ok :else :bad)))))))

;; What a remote command can print: a real last-run.edn, `nil`, prose that starts like
;; EDN, scalars, cut-off maps and several forms. The oracle knows which it built.
(def status-answer-gen
  (gen/let [run (gen/let [h (gen/choose 0 72) ok? gen/boolean e gen/string]
                  {:at (ago h) :ok? ok? :error e})
            words (gen/vector (gen/elements ["sim-hunter:" "0" "recorded" "findings" "{" "}" "\"" "#x" "nil"]) 0 6)
            tail (gen/elements ["" "\n"])
            cut (gen/choose 1 20)
            [kind out] (gen/elements [[:run (pr-str run)] [:never "nil"] [:bad (str "sim-hunter: " (str/join " " words))]
                                      [:bad "42"] [:bad ":unreadable"] [:bad "{}"] [:bad ""]
                                      [:bad (subs (pr-str run) 0 cut)] [:bad (str (pr-str run) " trailing")]
                                      [:bad (str "nil " (pr-str run))]])
            exit (gen/frequency [[5 (gen/return 0)] [1 (gen/elements [1 127 255])]])]
    {:kind (if (zero? exit) kind :bad) :run run :answer {:exit exit :out (str out tail) :err ""}}))

(deftest sim-status-is-a-run-or-nil-or-a-structured-error
  (let [seen (atom {})]
    (is (check "sim-status"
               (prop/for-all [{:keys [kind run answer]} status-answer-gen]
                 (let [got (cl/parse-sim-status answer)
                       line (cl/sim-hunter-problem got now)]
                   (swap! seen update kind (fnil inc 0))
                   (and (= got (edn/read-string (pr-str got)))
                        (case kind
                          :run (= run got)
                          :never (and (nil? got) (str/includes? line "never written"))
                          :bad (and (= [:error] (keys got)) (string? (:error got))
                                    (str/includes? line "status unreadable"))))))))
    (is (every? #(pos? (get @seen % 0)) [:run :never :bad]) (pr-str @seen))))

(println "control-loops PBT seed" seed)
(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
