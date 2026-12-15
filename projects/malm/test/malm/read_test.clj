;; Promises of the reader:
;; 1. Round trip: printing a form and reading it back gives the same form.
;; 2. Honest spans: the text under any node's span reads back to that node,
;;    so an error message points at the code it is about.
;; 3. Any text either reads or gets a Malm error (E1xx), never a crash.
;; Oracles: round trip (1, 2) and an invariant on the error data (3).
(ns malm.read-test
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.props :as props]
            [malm.read :as r]))

;; No symbol menu entry reads as a number, a boolean or a keyword.
(def sym-menu ["a" "foo-bar" "x?" "+" "-" "*" "->>" "<=" "q!" "é" "λx" "+%" "not=" "_" "x1"])
(def tag-menu ["u8" "i64" "bool" "T"])

(def gen-int
  (gen/let [v (gen/frequency [[3 (gen/elements [0 1 -1 127 -128 255 256 9223372036854775807 18446744073709551615N -9223372036854775808])]
                              [1 gen/large-integer]])
            ty (gen/frequency [[1 (gen/return nil)] [1 (gen/elements [:u8 :u16 :u32 :u64 :i8 :i16 :i32 :i64])]])]
    (cond-> {:k :int :v v} ty (assoc :ty ty))))

(def gen-leaf
  (gen/one-of [(gen/fmap (fn [s] {:k :sym :v s}) (gen/elements sym-menu))
               (gen/fmap (fn [s] {:k :kw :v s}) (gen/elements sym-menu))
               (gen/fmap (fn [b] {:k :bool :v b}) gen/boolean)
               gen-int]))

(defn gen-node [d]
  (gen/let [n (if (zero? d)
                gen-leaf
                (gen/frequency [[2 gen-leaf]
                                [1 (gen/let [k (gen/elements [:list :vec])
                                             items (gen/vector (gen-node (dec d)) 0 4)]
                                     {:k k :items items})]
                                [1 (gen/fmap (fn [x] {:k :list :items [{:k :sym :v "quote"} x]}) (gen-node (dec d)))]]))
            tag (gen/frequency [[4 (gen/return nil)] [1 (gen/elements tag-menu)]])]
    (cond-> n tag (assoc :tag tag))))

(def gen-forms (gen/let [d (gen/choose 0 4) ns (gen/vector (gen-node d) 1 4)] ns))

(defn all-nodes [n] (cons n (mapcat all-nodes (:items n))))

(def prop-round-trip
  (prop/for-all [forms gen-forms]
    (let [text (str/join " " (map r/print-node forms))
          back (r/read-all text)]
      (props/reached! :tagged (some :tag (mapcat all-nodes forms)))
      (props/reached! :deep (some #(> (count (all-nodes %)) 12) forms))
      (and (= (mapv r/strip back) forms)
           (every? (fn [n]
                     (let [[s e] (:span n)]
                       (= (r/strip n) (r/strip (first (r/read-all (subs text s e)))))))
                   (mapcat all-nodes back))))))

(def gen-junk
  (gen/fmap str/join (gen/vector (gen/elements ["(" ")" "[" "]" "^" "'" "." " " "a" "1" "u8" "-" ":" ";" "\n" "{" "\"" "0x" "é" "a.b" "1.5"]) 0 40)))

(def prop-no-crash
  (prop/for-all [text gen-junk]
    (try (r/read-all text) (props/reached! :read) true
         (catch clojure.lang.ExceptionInfo x
           (let [code (:malm/error (ex-data x))]
             (props/reached! :error code)
             (props/reached! :E101 (= code :E101))
             (some? code)))
         (catch Exception _ false))))

(defn -main []
  (and (props/check "reader round trip and spans" 300 prop-round-trip :reach #{:tagged :deep})
       (props/check "reader never crashes" 500 prop-no-crash :reach #{:read :error :E101})))
