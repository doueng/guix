(ns spejare.gate-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [spejare.gate :as gate]
            [spejare.paths :as paths]
            [spejare.props :as props]))

(def gen-hash
  (gen/one-of [(gen/elements ["0" "1" "7fffffffffffffff" "8000000000000000" "ffffffffffffffff"
                              "0000000000000001" "0x1" "FFFFFFFFFFFFFFFF"])
               (gen/fmap #(apply str %) (gen/vector (gen/elements "0123456789abcdef") 1 16))]))

(def gen-proposal
  (gen/let [mode (gen/elements gate/modes)
            kind (gen/elements gate/kinds)
            e gen-hash
            other gen-hash
            fresh (gen/frequency [[2 (gen/return true)] [1 (gen/return false)]])
            preempted (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])
            cap gen/boolean]
    {:mode mode :kind kind :expected-hash e :current-hash (if fresh e other)
     :preempted preempted :valid-cap cap}))

(defn- u64 [s] (BigInteger. ^String (str/replace s #"^0x" "") 16))

(defn- allowed
  [{:keys [mode kind expected-hash current-hash preempted valid-cap]}]
  (let [draws (#{:annotate :clear-annotations} kind)
        risky (#{:form-submit :credential-inject :payment-confirm} kind)]
    (cond
      draws #{:ok}
      (= mode :read-only-annotate) #{:read-only-violation}
      (and risky (not valid-cap)) #{:approval-required}
      :else (or (not-empty (cond-> #{}
                             preempted (conj :human-preempted)
                             (not= (u64 expected-hash) (u64 current-hash)) (conj :stale-version)))
                #{:ok}))))

(deftest every-proposal-gets-the-designs-answer
  (props/check "gate decisions" 1500 #{:ok :read-only-violation :stale-version :human-preempted :approval-required}
               (prop/for-all [p gen-proposal]
                 (let [d (gate/decide p)]
                   (props/reached! d)
                   (contains? (allowed p) d)))))

(def gen-token
  (gen/one-of [(gen/elements ["" "abi" "enter" "decide" "mark" "0" "1" "2" "8" "9" "255" "256" "-1" "+1" "0x1"
                              "0000000000000001" "-000000000000001" "9223372036854775807" "9223372036854775808"
                              "-9223372036854775808" "18446744073709551616" "ok" "\t"])
               (gen/fmap str gen/small-integer)
               (gen/fmap #(apply str %) (gen/vector (gen/fmap char (gen/choose 32 126)) 1 40))]))

(deftest a-garbled-request-is-never-ok
  (props/check "garbled requests" 800 #{:malformed :out-of-range}
               (prop/for-all [op (gen/elements ["decide" "mark" "enter" "complete" ""])
                              args (gen/one-of [(gen/vector gen-token 0 7)
                                                (gen/fmap #(vec (repeat % "1")) (gen/elements [9 2100 5000]))])]
                 (let [words (remove str/blank? (mapcat #(str/split % #"\s+") (cons op args)))
                       ints (map parse-long (rest words))
                       a (gate/ask (str/join " " (cons op args)))]
                   (when (= -101 a) (props/reached! :malformed))
                   (when (= 5 a) (props/reached! :out-of-range))
                   (or (not= 0 a)
                       (case (first words)
                         "enter" (and (= 3 (count ints))
                                      (contains? #{[0 0 0] [0 0 1] [0 1 0] [0 1 1] [1 1 0] [1 1 1] [2 0 1] [2 1 1]}
                                                 (vec ints)))
                         "complete" (and (= 2 (count ints))
                                         (contains? #{[0 0] [0 1] [1 1]} (vec ints)))
                         "decide" (and (= 6 (count ints)) (<= 0 (first ints) 2) (<= 0 (second ints) 10)
                                       (or (< (second ints) 2) (= (nth words 3) (nth words 4))))
                         false))))))

(deftest enter-and-complete-contracts
  (props/check "enter-mode and decide-complete" 300 #{:enter-ok :enter-refused :complete-ok :complete-refused}
               (prop/for-all [mode (gen/elements gate/modes)
                              cap gen/boolean
                              cage gen/boolean
                              mutated gen/boolean
                              verified gen/boolean]
                 (let [em (gate/enter-mode mode cap cage)
                       dc (gate/decide-complete mutated verified)
                       want-em (case mode
                                 :read-only-annotate :ok
                                 :assisted-control (if cap :ok :approval-required)
                                 :caged-background (if cage :ok :invalid-action))
                       want-dc (if (and mutated (not verified)) :invalid-action :ok)]
                   (props/reached! (if (= :ok em) :enter-ok :enter-refused))
                   (props/reached! (if (= :ok dc) :complete-ok :complete-refused))
                   (and (= em want-em) (= dc want-dc))))))

(def out-size [1600 1000])

(def gen-coord
  (gen/frequency [[3 (gen/elements [-1 0 1 999 1000 1001 1599 1600 1601 -9223372036854775808 9223372036854775807])]
                  [3 (gen/choose 0 1700)]
                  [1 gen/large-integer]]))

(def gen-op
  (gen/let [kind (gen/elements gate/shapes)
            [a b c d] (gen/vector gen-coord 4)
            tame (gen/frequency [[2 (gen/return true)] [1 (gen/return false)]])]
    (let [[a b c d] (if tame [(mod a 800) (mod b 500) (inc (mod c 700)) (inc (mod d 400))] [a b c d])]
      (case kind
        :ring {:kind :ring :x a :y b :r c}
        :box {:kind :box :x a :y b :w c :h d}
        :arrow {:kind :arrow :x1 a :y1 b :x2 c :y2 d}
        :label {:kind :label :x a :y b}))))

(defn- points
  [{:keys [kind x y w h x1 y1 x2 y2]}]
  (case kind
    :box [[x y] [(+' x w -1) (+' y h -1)]]
    :arrow [[x1 y1] [x2 y2]]
    [[x y]]))

(deftest only-marks-on-the-screen-pass
  (props/check "marks" 1200 #{:drawn :off-screen :over-the-cap}
               (prop/for-all [op gen-op
                              index (gen/one-of [(gen/elements [0 1 62 63 64 65]) (gen/choose 0 200)])]
                 (let [[w h] out-size
                       inside (every? (fn [[x y]] (and (<= 0 x) (< x w) (<= 0 y) (< y h))) (points op))
                       sized (case (:kind op)
                               :box (and (pos? (:w op)) (pos? (:h op)))
                               :ring (<= 1 (:r op) w)
                               true)
                       d (gate/decide-mark op out-size index)]
                   (props/reached! (cond (>= index 64) :over-the-cap (not inside) :off-screen (= :ok d) :drawn :else :sized))
                   (= d (if (and inside sized (< index 64)) :ok :invalid-action))))))

(deftest wire-enums-match-malm-declaration-order
  (let [src (slurp (io/file paths/project "malm/spejare_gate.malm"))
        enums (into {}
                    (for [[_ enum-name body] (re-seq #"(?s)\(defenum\s+(\w+)\s+u8\s+(\[[^\]]+\])\)" src)]
                      [enum-name (edn/read-string body)]))]
    (is (= (enums "SessionMode") gate/modes))
    (is (= (enums "ActionKind") gate/kinds))
    (is (= (enums "Decision") gate/decisions))
    (is (= (enums "Shape") gate/shapes))))
