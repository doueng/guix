;; Promise: a program the checker accepts compiles under Zig, and the native
;; binary computes what the reference interpreter says the program means:
;; the same value, or the same trap (overflow, division by zero, a cast that
;; does not fit) in Zig's safe mode. In fast mode a program that does not trap
;; gives the same value. A program the checker rejects gets a Malm error,
;; never a crash.
;; Oracle: malm.interp, written from the language rules (differential).
;; One trial is a batch of programs compiled into one binary per mode, and
;; each case runs in its own process. Soak: MALM_PROPS=full snabb test.
(ns malm.diff-test
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.check :as c]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.corpus :as corpus]
            [malm.gen :as g]
            [malm.props :as props]
            [malm.zig :as z]))

(defn observe
  "Reach claims at the arithmetic boundaries where Malm's meaning and Zig's
  lowering can part (T500), at the optional and slice steps where they
  branch or trap (M3), at a break out of an expression (T512), and at
  allocation, a write to a buf, free! and a call of a generic's defn from
  outside it (T518): each marks the precondition, never the bug."
  [f t a b]
  (case f
    ("as" "trunc")
    (let [[lo hi] (c/int-range b)]
      (props/reached! :cast-from-min (and (c/signed? b) (= a lo)))
      (props/reached! :cast-from-max (= a hi)))
    "or-else" (props/reached! (if (nil? a) :or-else-fallback-runs :or-else-value))
    "if-some" (props/reached! (if (nil? a) :if-some-nil :if-some-bound))
    "subslice" (let [[lo hi] a] (props/reached! :subslice-bounds-trap (not (<= 0 lo hi b))))
    "sget" (props/reached! (if (< -1 a b) :slice-read :slice-index-trap))
    ;; a break that leaves an expression, not only a block, ran
    "break" (props/reached! :break-in-expression a)
    ;; G/f from outside G: its parameters inferred from expected types
    "call" (props/reached! :generic-call (str/includes? a "/"))
    ;; the interpreter's alloc never gives nil: the native one must not either
    "alloc" (props/reached! (if (pos? a) :alloc-nil-never :alloc-empty))
    "buf-set" (props/reached! :buf-write)
    ;; freeing no elements does nothing, as Zig's Allocator.free
    "free!" (props/reached! (if (zero? a) :free-empty :free-full))
    (let [[lo hi] (c/int-range t)
          s? (c/signed? t)
          pair? (fn [x y] (or (and (= a x) (= b y)) (and (= a y) (= b x))))]
      (props/reached! :rem-mixed-signs (and (= "rem" f) (not (zero? b)) (not (zero? (rem a b))) (not= (neg? a) (neg? b))))
      (props/reached! :rem-min-neg1 (and (= "rem" f) s? (= a lo) (= b -1)))
      (props/reached! :quot-min-neg1 (and (= "quot" f) s? (= a lo) (= b -1)))
      (props/reached! :mul-min-neg1 (and (#{"*" "*%"} f) s? (pair? lo -1)))
      (props/reached! :add-max-1 (and (#{"+" "+%"} f) (pair? hi 1)))
      (props/reached! :sub-min-1 (and (#{"-" "-%"} f) (= a lo) (= b 1)))
      (props/reached! :bit-op-extremes (and (#{"bit-and" "bit-or" "bit-xor"} f) (#{lo hi} a) (#{lo hi} b))))))

(defn classify
  "{:rejected code}, {:checked typed :expect outcome}, or {:crash msg}."
  [text]
  (try
    (let [t (m/checked text)]
      {:checked t :expect (let [r (binding [malm.interp/*observe* observe] (malm.interp/run t))]
                            (if (:trap r) r {:value (str (:value r))}))})
    (catch clojure.lang.ExceptionInfo x
      (if-let [code (:malm/error (ex-data x))] {:rejected code} {:crash (ex-message x)}))
    (catch Exception x {:crash (str x)})))

(defn nodes [e] (cons e (mapcat nodes (malm.emit/children e))))

(defn break-out-of-loop?
  "Some loop in the tree breaks to a block outside it."
  [t]
  (some (fn [f]
          (some (fn [lp] (let [inner (set (keep :label (filter #(= :block (:op %)) (nodes lp))))]
                           (some #(and (= :break (:op %)) (not (inner (:label %)))) (nodes lp))))
                (filter #(= :loop (:op %)) (nodes (:body f)))))
        (:fns t)))

(defn case-at-line
  "Index of the case whose struct holds line n of the batch source."
  [src n]
  (let [starts (keep-indexed (fn [i l] (when (str/starts-with? l "const c") i)) (str/split-lines src))]
    (dec (count (filter #(< % n) starts)))))

(defn run-batch
  "nil when every case agrees, else a map saying what broke."
  [texts]
  (let [cs (mapv classify texts)
        crash (first (filter :crash cs))
        ok (vec (keep-indexed (fn [i c] (when (:checked c) (assoc c :text (texts i)))) cs))]
    (doseq [c cs]
      (props/reached! :rejected (:rejected c))
      (when-let [x (:expect c)] (props/reached! (or (:trap x) :value)))
      (when (:checked c)
        (props/reached! :break-out-of-loop (break-out-of-loop? (:checked c)))
        (props/reached! :set (some #(= :set (:op %)) (mapcat (comp nodes :body) (:fns (:checked c)))))
        ;; a write in a later operand: the case emit/hoist exists for
        (props/reached! :set-in-later-operand
                        (some #(and (#{:prim :call :aget :aset :struct-lit} (:op %))
                                    (some malm.emit/mutates? (rest (malm.emit/children %))))
                              (mapcat (comp nodes :body) (:fns (:checked c)))))
        (props/reached! :set-in-loop
                        (some #(and (= :loop (:op %)) (some (fn [x] (= :set (:op x))) (nodes (:body %))))
                              (mapcat (comp nodes :body) (:fns (:checked c)))))
        ;; M3: a recur or break as a match arm; a slice of a slice; a slice
        ;; passed to a function
        (let [ns (mapcat (comp nodes :body) (:fns (:checked c)))]
          (props/reached! :match-in-tail (some #(and (= :match (:op %)) (some (fn [[_ b]] (#{:recur :break} (:op b))) (:cases %))) ns))
          (props/reached! :subslice-of-slice (some #(and (= :subslice (:op %)) (not (:array? %))) ns))
          (props/reached! :slice-param (some #(and (= :call (:op %)) (some (fn [x] (c/slice? (:ty x))) (:args %))) ns))
          ;; a break out of an expression through a block it does not
          ;; target: the emitter must jump past that block's Zig label
          (props/reached! :break-across-block
                          (some (fn [b] (and (= :block (:op b))
                                             (some #(and (= :break (:op %)) (:escape %) (not= (:label b) (:label %))) (nodes (:body b)))))
                                ns)))
        (props/reached! :beyond-i64 (some-> (get-in c [:expect :value]) bigint (> Long/MAX_VALUE)))))
    (if crash
      {:crash crash}
      (when (seq ok)
        (let [src (e/emit-batch (map :checked ok))]
          (or (first
               (for [[mode stem] [["ReleaseSafe" "batch-safe"] ["ReleaseFast" "batch-fast"]]
                     :let [{:keys [bin error]} (z/build! src stem mode)]
                     r [(if error
                          (let [line (some-> (re-find #"\.zig:(\d+):" error) second parse-long)
                                i (when line (case-at-line src line))]
                            {:zig-rejected (first (str/split-lines error)) :mode mode
                             :program (when (and i (>= i 0)) (:text (ok i)))})
                          (first
                           (for [[i c] (map-indexed vector ok)
                                 ;; reading an uninit element, or a freed buf's, is undefined
                                 ;; behaviour that only the interpreter sees: nothing to compare
                                 :when (not (#{:uninit :freed} (:trap (:expect c))))
                                 :when (or (= mode "ReleaseSafe") (:value (:expect c)))
                                 :let [got (z/outcome bin (str i))]
                                 :when (not= got (:expect c))]
                             {:mode mode :program (:text c) :interpreter (:expect c) :native got})))]
                     :when r]
                 r))
              nil))))))

(def batch-size 40)

(def prop-agree
  (prop/for-all [texts (gen/vector g/gen-program 1 batch-size)]
    (nil? (run-batch texts))))

(defn explain [texts] (run-batch texts))

(def reach
  #{:value :overflow :div-zero :cast :rejected :break-out-of-loop :beyond-i64 :rem-mixed-signs
    :rem-min-neg1 :quot-min-neg1 :mul-min-neg1 :add-max-1 :sub-min-1 :bit-op-extremes
    :cast-from-min :cast-from-max :set :set-in-later-operand :set-in-loop
    :match-in-tail :subslice-of-slice :slice-param :or-else-fallback-runs :or-else-value
    :if-some-nil :if-some-bound :subslice-bounds-trap :slice-read :slice-index-trap
    :break-in-expression :break-across-block
    :generic-call :buf-write :alloc-nil-never :free-empty})

(defn corpus-ok?
  "The seed corpus (test/malm/corpus.clj), the bugs found so far, agrees
  first and on every run."
  []
  (if-let [why (run-batch corpus/programs)]
    (do (println "FAIL seed corpus:" (pr-str why)) false)
    (do (println (str "ok   seed corpus: " (count corpus/programs) " programs, safe and fast")) true)))

(defn -main []
  (and (corpus-ok?)
       (props/check "compiled programs agree with the interpreter" 12 prop-agree
                    :explain explain
                    :reach reach)))
