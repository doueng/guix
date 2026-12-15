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
            [malm.core :as m]
            [malm.emit :as e]
            [malm.gen :as g]
            [malm.props :as props]
            [malm.zig :as z]))

(defn classify
  "{:rejected code}, {:checked typed :expect outcome}, or {:crash msg}."
  [text]
  (try
    (let [t (m/checked text)]
      {:checked t :expect (let [r (binding [malm.interp/*observe*
                                            (fn [f _ a b]
                                              (props/reached! :rem-mixed-signs
                                                              (and (= "rem" f) (not (zero? b))
                                                                   (not (zero? (rem a b))) (not= (neg? a) (neg? b)))))]
                                    (malm.interp/run t))]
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

(defn -main []
  (props/check "compiled programs agree with the interpreter" 12 prop-agree
               :explain explain
               :reach #{:value :overflow :div-zero :cast :rejected :break-out-of-loop :beyond-i64 :rem-mixed-signs}))
