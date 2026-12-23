;; Promises of the proof gates:
;; 1. A Z3 verdict depends on the query and its rlimit, not on machine load:
;;    the same rlimit gives the same verdict with busy cores, and a verdict
;;    reached at rlimit R stays at a larger R (Z3 retraces the same steps).
;; 2. malm verify --fail-on-unknown exits 1 exactly when some function is not
;;    PROVED (a plain run of the same rlimit is the oracle), and
;;    --expect-manifest exits 1 exactly when a verdict recorded by
;;    --manifest-out got weaker; a run against its own manifest passes.
;; 3. malm quint runs at once on machines of the same name each check their
;;    own spec: the result is the invariant's truth over the reachable
;;    states (a model: a counter wrapping at w meets x < t iff w <= t).
;; 4. Quint export of any generated program yields Quint or an explicit
;;    unsupported error, never a host exception; a machine with such
;;    a form reports :stage :export and an SMT reason instead of throwing.
;; Soak: MALM_PROPS=full snabb test.
(ns malm.gates-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.core :as m]
            [malm.gen :as g]
            [malm.main :as main]
            [malm.props :as props]
            [malm.quint :as q]
            [malm.smt :as smt]
            [malm.verify-diff-test :as vd]))

(def hog-query
  "A 64-bit factoring query Z3 cannot finish soon: each hog burns one core."
  (str "(declare-const x (_ BitVec 64))(declare-const y (_ BitVec 64))"
       "(assert (and (= (bvmul x y) #x1d6329f1c35ca4bf) (bvugt x #x0000000000000001) (bvugt y #x0000000000000001)"
       " (bvult x #x00000000ffffffff) (bvult y #x00000000ffffffff)))(check-sat)"))

(defn with-hogs
  "(f) while n Z3 processes keep n cores busy; they are killed and reaped
  after (snabb holds a pidfd for a child until then: a soak ran out of them)."
  [n f]
  (let [ps (vec (for [_ (range n)]
                  (let [p (.start (doto (ProcessBuilder. [(smt/z3-bin) "-T:600" "-in"])
                                    (.redirectErrorStream true)
                                    (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD)))]
                    (doto (.getOutputStream p) (.write (.getBytes ^String hog-query)) (.close))
                    p)))]
    (try (f) (finally (doseq [p ps] (.destroyForcibly ^Process p))
                      (doseq [p ps] (.waitFor ^Process p))))))

(defn verdicts [chk rlimit]
  (binding [smt/*cache?* false]
    (into {} (map (juxt :fn :status) (smt/verify-program chk {:rlimit rlimit})))))

;; Spans 1 step (nothing decided) to well past what these programs need.
(def rlimit-menu [1 2000 20000 200000 2000000])

(def gen-provable-program
  "A generated program whose functions have real Z3 overflow/postcondition
  obligations that hold for all valid inputs: unknown at rlimit 1, proved
  well before rlimit 200000."
  (gen/let [bound (gen/elements [100 500 1000 4000 10000])
            c (gen/elements [-50 -7 -1 0 1 7 25 50])
            scale (gen/elements [2 3 5 7])
            op (gen/elements ["+" "-"])
            shape (gen/elements [:linear :branch :loop])
            k (gen/elements [2 3 4])]
    (let [lo (- bound)
          hi bound
          safe-lo (- (+ (* scale bound) (* 2 bound) 200))]
      (case shape
        :linear
        (str "(defn ^i32 lin [^i32 x ^i32 y]\n"
             "  {:requires [(>= x " lo "i32) (<= x " hi "i32) (>= y " lo "i32) (<= y " hi "i32)]\n"
             "   :ensures [(>= % " safe-lo "i32)]}\n"
             "  (" op " (* x " scale "i32) (+ y " c "i32)))\n"
             "(defn ^i32 main [] (lin " (quot bound 2) "i32 " (quot bound 3) "i32))\n")
        :branch
        (str "(defn ^i32 clamp-step [^i32 x ^i32 y]\n"
             "  {:requires [(>= x " lo "i32) (<= x " hi "i32) (>= y " lo "i32) (<= y " hi "i32)]\n"
             "   :ensures [(>= % " safe-lo "i32)]}\n"
             "  (let [d (" op " x y)]\n"
             "    (if (> d 0i32) (- d y) (+ d x))))\n"
             "(defn ^i32 main [] (clamp-step " (quot bound 4) "i32 " (quot bound 5) "i32))\n")
        :loop
        (str "(defn ^i32 acc-sum [^i32 x ^i32 y]\n"
             "  {:requires [(>= x -5000i32) (<= x 5000i32) (>= y -5000i32) (<= y 5000i32)]\n"
             "   :ensures [(>= % -100000i32)]}\n"
             "  (loop [^i32 i 0i32 ^i32 s 0i32] {:max " k "}\n"
             "    (if (< i " k "i32)\n"
             "      (recur (+ i 1i32) (+ s (" op " x y)))\n"
             "      (+ s " c "i32))))\n"
             "(defn ^i32 main [] (acc-sum 10i32 20i32))\n")))))

(def prop-rlimit
  (prop/for-all [text (gen/frequency [[5 gen-provable-program]
                                      [2 (gen/scale #(+ 8 %) g/gen-clean-encodable-program)]
                                      [1 vd/gen-mut-program]])
                 ;; each program on a budget that leaves work undecided and
                 ;; on one that mostly decides it
                 tight (gen/elements [1 2000])
                 ample (gen/frequency [[3 (gen/elements [20000 200000])]
                                       [1 (gen/elements rlimit-menu)]])
                 hogs (gen/elements [0 2 6])]
    (let [chk (m/checked-library text)
          budgets [tight ample]
          quiet (mapv #(verdicts chk %) budgets)
          loaded (with-hogs hogs #(mapv (partial verdicts chk) budgets))
          raised (verdicts chk (* 100 (apply max 20000 budgets)))]
      (props/reached! :under-load (pos? hogs))
      (props/reached! :proved-at-limit (some #{:proved} (mapcat vals quiet)))
      (props/reached! :unknown-at-limit (some #{:unknown} (mapcat vals quiet)))
      (props/reached! :decided-by-raise (some (fn [[f s]] (and (= :unknown s) (not= :unknown (raised f)))) (mapcat seq quiet)))
      (and (= quiet loaded)
           (every? (fn [[f s]] (or (= :unknown s) (= s (raised f)))) (mapcat seq quiet))))))

(defn run-cli
  "[exit edn-result] of malm args with --edn."
  [& args]
  (let [o (java.io.StringWriter.)
        c (binding [*out* o *err* (java.io.StringWriter.)] (apply main/-main (concat args ["--edn"])))]
    [c (edn/read-string (str o))]))

(def prop-strict-exit
  ;; quick-check's first sizes give programs Z3 decides in no steps at all
  (prop/for-all [text (gen/frequency [[5 gen-provable-program]
                                      [2 (gen/scale #(+ 8 %) g/gen-clean-encodable-program)]
                                      [1 vd/gen-mut-program]])
                 ;; budgets held against the manifest: one that leaves
                 ;; obligations unknown, and one that mostly proves them
                 lows (gen/tuple (gen/return 1) (gen/elements [2000 20000 200000 2000000]))
                 high (gen/elements [200000 2000000])]
    (let [dir (str (fs/create-temp-dir {:prefix "malm-gates-"}))
          file (str dir "/p.malm")
          mf (str dir "/m.edn")
          _ (spit file text)
          [high-exit _] (run-cli "verify" file "--no-cache" "--rlimit" (str high) "--manifest-out" mf)
          [self _] (run-cli "verify" file "--no-cache" "--rlimit" (str high) "--expect-manifest" mf)
          high-v (:verdicts (edn/read-string (slurp mf)))
          low-ok? (fn [low]
                    (let [[plain {rs :results}] (run-cli "verify" file "--no-cache" "--rlimit" (str low))
                          [strict sres] (run-cli "verify" file "--no-cache" "--fail-on-unknown" "--rlimit" (str low))
                          [vs-low _] (run-cli "verify" file "--no-cache" "--rlimit" (str low) "--expect-manifest" mf)
                          low-v (into {} (map (juxt :fn :status) rs))
                          not-proved (vec (keep #(when (not= :proved (:status %)) (:fn %)) rs))
                          weaker? (some (fn [[f s]] (and (= :proved s) (not= :proved (low-v f)))) high-v)]
                      (props/reached! :strict-catches-unknown (and (zero? plain) (seq not-proved)))
                      (props/reached! :strict-all-proved (and (seq rs) (empty? not-proved)))
                      (props/reached! :manifest-regressed weaker?)
                      (and (= strict (if (or (= 1 plain) (seq not-proved)) 1 0))
                           (= (set not-proved) (set (:unproved sres)))
                           (= vs-low (if (or (= 1 plain) weaker?) 1 0)))))
          ok (mapv low-ok? lows)]
      (fs/delete-tree dir)
      (and (= self high-exit)
           (every? true? ok)))))

(defn counter-machine
  "Machine Cnt: x counts up from 0 and wraps to 0 at w; the invariant is
  x < t. :break steps through a block, :alloc calls a helper Quint does not
  export."
  [[w t body]]
  (str "(defstruct C [^u8 x])\n"
       "(defn ^:alloc ^u8 one [^u8 v] (if-some [b (alloc u8 1usize)] (do (free! b) v) v))\n"
       "(defn ^C c-init [] (C 0u8))\n"
       "(defn ^bool c-inv [^C c] (< (. c :x) " t "u8))\n"
       (case body
         :plain (str "(defn ^C c-inc [^C c] (if (< (+ (. c :x) 1u8) " w "u8) (C (+ (. c :x) 1u8)) (C 0u8)))\n")
         :break (str "(defn ^C c-inc [^C c] (block :b (do (if (< (+ (. c :x) 1u8) " w "u8) (break :b (C (+ (. c :x) 1u8))) (C 0u8)) (C 0u8))))\n")
         :alloc (str "(defn ^:alloc ^C c-inc [^C c] (if (< (+ (. c :x) (one 1u8)) " w "u8) (C (+ (. c :x) 1u8)) (C 0u8)))\n"))
       "(defmachine Cnt {:state C :init c-init :invariant c-inv :actions {:inc c-inc}})\n"))

;; balanced between w <= t (held) and w > t (violated), including exact boundaries
(defn gen-machine [gen-held? gen-body]
  (gen/let [w (gen/elements [2 3 5 7 8])
            held? gen-held?
            t (if held?
                (gen/elements [w (inc w) 9])
                (gen/elements [(dec w) 1]))
            body gen-body]
    [w t body]))

(def gen-machines
  "What runs at once: a held and a violated machine, one that does not
  export, in any order, and sometimes one more."
  (let [exported (gen/elements [:plain :break])]
    (gen/let [trio (gen/tuple (gen-machine (gen/return true) exported)
                              (gen-machine (gen/return false) exported)
                              (gen-machine gen/boolean (gen/return :alloc)))
              more (gen/vector (gen-machine gen/boolean (gen/elements [:plain :break :alloc])) 0 1)]
      (gen/shuffle (into trio more)))))

(def prop-parallel-quint
  (prop/for-all [ms gen-machines]
    (let [chks (mapv #(m/checked-library (counter-machine %)) ms)
          runs (mapv deref (mapv #(future (q/run-quint % {:samples 10 :steps 12})) chks))
          smts (mapv q/verify-machine-smt (keep-indexed #(when (= :alloc (nth (nth ms %1) 2)) %2) chks))
          outcome (fn [[w t body] chk r]
                    (if (= :alloc body)
                      (and (= :export (:stage r)) (false? (:ok? r)))
                      (and (= (<= w t) (:ok? r))
                           (= (q/emit-quint chk (first (:machines chk))) (slurp (:qnt r))))))
          ok (mapv outcome ms chks runs)]
      (props/reached! :concurrent-mixed (and (> (count ms) 1) (< 1 (count (set (map (fn [[w t]] (<= w t)) ms))))))
      (props/reached! :violated (some (fn [[w t b]] (and (not= :alloc b) (> w t))) ms))
      (props/reached! :held (some (fn [[w t b]] (and (not= :alloc b) (<= w t))) ms))
      (props/reached! :block-break (some #(= :break (nth % 2)) ms))
      (props/reached! :unsupported-machine (seq smts))
      ;; only run-quint's own scratch directories, never a shared parent
      (doseq [r runs
              :let [d (some-> (:qnt r) fs/parent)]
              :when (and d (str/starts-with? (str (fs/file-name d)) "malm-quint-"))]
        (fs/delete-tree d))
      (and (every? true? ok)
           (apply distinct? nil (keep :qnt runs))
           (every? #(and (false? (:proved? %)) (string? (:reason %))) smts)))))

(defn export-outcome
  "What Quint export of text gives: :ok, :unsupported, :rejected (the
  checker's error) or [:crash class message]."
  [text]
  (if-let [chk (try (m/checked text) (catch clojure.lang.ExceptionInfo _ nil))]
    (try (q/emit-quint-fns chk "P") :ok
         (catch clojure.lang.ExceptionInfo x
           (if (:malm/unsupported (ex-data x)) :unsupported [:crash "ExceptionInfo" (ex-message x)]))
         (catch Exception x [:crash (.getName (class x)) (ex-message x)]))
    :rejected))

(def gen-break-program
  "A small program with a break. gen-program's breaks mostly stand in programs
  that Quint export does not support for some other reason."
  (gen/let [t (gen/elements ["i32" "u8" "i64"])
            [k v w] (gen/vector (gen/choose 0 100) 3)
            shape (gen/elements ["(do (if (< x K) (break :b V) W) W)"
                                 "(let [y (if (< x K) (break :b V) x)] (+% y W))"
                                 "(if (< x K) (break :b V) W)"])]
    (str "(defn ^" t " f [^" t " x] (block :b "
         (str/replace shape #"[KVW]" #(str ({"K" k "V" v "W" w} %) t))
         "))\n(defn ^" t " main [] (f 1" t "))")))

(def prop-export-total
  (prop/for-all [texts (gen/tuple g/gen-program gen-break-program)]
    (every? (fn [text]
              (let [o (export-outcome text)]
                (props/reached! :exported-break (and (= :ok o) (str/includes? text "(break ")))
                (props/reached! :unsupported-reported (= :unsupported o))
                (contains? #{:ok :unsupported :rejected} o)))
            texts)))

(defn -main []
  (every? true?
          [(props/check "Z3 verdicts are the same under load and monotone in rlimit" 12 prop-rlimit
                        :reach #{:under-load :proved-at-limit :unknown-at-limit :decided-by-raise})
           (props/check "verify --fail-on-unknown and --expect-manifest exit codes" 16 prop-strict-exit
                        :reach #{:strict-catches-unknown :strict-all-proved :manifest-regressed})
           (props/check "parallel malm quint runs check their own spec" 8 prop-parallel-quint
                        :reach #{:concurrent-mixed :violated :held :block-break :unsupported-machine})
           (props/check "Quint export reports unsupported forms, never crashes" 120 prop-export-total
                        :reach #{:exported-break :unsupported-reported})]))
