;; Rattle-inspired verification & language features:
;;   1. (old x) in :ensures for &mut parameters (interp, Zig ReleaseSafe, Z3)
;;   2. (prove! expr) and (prove! :label expr) mid-function cuts
;;   3. Named contract clauses {:requires {:k ...} :ensures {:k ...}}
;;   4. ^:opaque modular contract verification + verdict-manifest
;;   5. Inductive loop :invariant + :variant on loop and for-range (unbounded trip counts)
;;   6. ^:total effect checking (E235)
;;   7. {:linear true} structs (E236)
;;   8. Z3 declaration cache, --only, --manifest, and --proved-elide
(ns malm.rattle-features-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.main :as main]
            [malm.smt :as smt]
            [malm.zig :as z]))

(def fails (atom []))

(defn check! [label ok? detail]
  (when-not ok? (swap! fails conj (str "  " label ": " (pr-str detail)))))

(defn err-code [src]
  (try (m/checked-library src) nil
       (catch clojure.lang.ExceptionInfo x (:malm/error (ex-data x)))))

(defn test-old-and-named-clauses []
  (let [src "
(defstruct Counter [^u32 n] {:invariant [(<= n 100)]})
(defn ^void bump [^(&mut Counter) c]
  {:requires {:room (< (. c :n) 100)}
   :ensures {:advanced (= (. c :n) (+ (. (old c) :n) 1))}}
  (set! (. c :n) (+ (. c :n) 1)))
(defn ^void bad-bump [^(&mut Counter) c]
  {:requires [(< (. c :n) 100)]
   :ensures [(= (. c :n) (+ (. (old c) :n) 2))]}
  (set! (. c :n) (+ (. c :n) 1)))
(defn ^u32 main []
  (let-mut [c (Counter 41)]
    (bump c)
    (. c :n)))
"
        chk (m/checked src)
        r-ok (smt/verify-fn chk "bump")
        r-bad (smt/verify-fn chk "bad-bump")
        ir (m/interpret src)
        {:keys [bin error]} (z/build! (m/zig src) "rattle-old" "ReleaseSafe")
        nat (if error {:error error} (z/outcome bin))]
    (check! "(old c) proved in Z3" (= :proved (:status r-ok)) r-ok)
    (check! "(old c) catches wrong postcondition"
            (and (= :counterexample (:status r-bad)) (= {:trap :postcondition} (:replay r-bad)))
            r-bad)
    (check! "(old c) interp + native ReleaseSafe agree" (and (= {:value 42} ir) (= {:value "42"} nat)) [ir nat])
    (check! "(old x) rejected outside :ensures"
            (= :E220 (err-code "(defn ^u32 f [^(&mut u32) x] (old x))"))
            nil)
    (check! "(old x) rejected on non-&mut param"
            (= :E220 (err-code "(defn ^u32 f [^u32 x] {:ensures [(= % (old x))]} x)"))
            nil)))

(defn test-prove-cut []
  (let [src "
(defn ^u16 half-sum [^u16 a ^u16 b]
  {:requires [(<= a 500) (<= b 500)]
   :ensures [(<= % 500)]}
  (let [l (quot a 2)
        r (quot b 2)]
    (prove! :sum-fits (<= (+ l r) 500))
    (+ l r)))
(defn ^u16 bad-prove [^u16 a]
  (prove! :impossible (< a 10))
  a)
(defn ^u16 main [] (half-sum 200 300))
"
        chk (m/checked src)
        r-ok (smt/verify-fn chk "half-sum")
        r-bad (smt/verify-fn chk "bad-prove")
        ir (m/interpret src)
        {:keys [bin error]} (z/build! (m/zig src) "rattle-prove" "ReleaseSafe")
        nat (if error {:error error} (z/outcome bin))]
    (check! "prove! proved in Z3" (= :proved (:status r-ok)) r-ok)
    (check! "prove! catches false assertion"
            (and (= :counterexample (:status r-bad)) (= {:trap :contract} (:replay r-bad)))
            r-bad)
    (check! "prove! interp + native agree" (and (= {:value 250} ir) (= {:value "250"} nat)) [ir nat])))

(defn test-opaque-contracts []
  (let [src "
(defn ^:opaque ^i32 clamp-byte [^i32 x]
  {:ensures {:range (and (>= % 0) (<= % 255))}}
  (if (< x 0) 0 (if (> x 255) 255 x)))
(defn ^u8 caller-ok [^i32 x]
  (as u8 (clamp-byte x)))
(defn ^:opaque ^i32 weak-spec [^i32 x]
  {:ensures [(>= % 0)]}
  (if (< x 0) 0 (if (> x 255) 255 x)))
(defn ^u8 caller-weak [^i32 x]
  (as u8 (weak-spec x)))
"
        chk (m/checked-library src)
        rs (smt/verify-program chk)
        by-fn (into {} (map (juxt :fn identity) rs))
        mf (smt/verdict-manifest chk rs)]
    (check! "opaque callee itself proved" (= :proved (:status (by-fn "clamp-byte"))) (by-fn "clamp-byte"))
    (check! "caller proved via opaque contract"
            (and (= :proved (:status (by-fn "caller-ok")))
                 (= [{:kind :opaque-call :fn "clamp-byte" :mode :opaque}] (:assumptions (by-fn "caller-ok"))))
            (by-fn "caller-ok"))
    (check! "caller with too-weak opaque contract is :unknown (not falsely proved)"
            (= :unknown (:status (by-fn "caller-weak")))
            (by-fn "caller-weak"))
    (check! "manifest marks caller-ok unconditionally proved"
            (contains? (:proved-unconditional mf) "caller-ok")
            mf)))

(defn test-inductive-loops []
  (let [src "
(defn ^:total ^u64 sum-to [^u64 n]
  {:requires [(<= n 1000000)]
   :ensures [(>= % 0)]}
  (loop [^u64 i 0 ^u64 acc 0]
    {:invariant [(<= i n) (<= acc (shl i 20))]
     :variant (- n i)}
    (if (< i n)
      (recur (+ i 1) (+ acc i))
      acc)))
(defn ^u64 bad-variant [^u64 n]
  {:requires [(<= n 10)]}
  (loop [^u64 i 0]
    {:invariant [(<= i n)]
     :variant n}
    (if (< i n) (recur (+ i 1)) i)))
(defn ^u32 for-inductive [^u32 n]
  {:requires [(<= n 10000)]
   :ensures [(<= % 10000)]}
  (let-mut [^u32 acc 0]
    (for-range [^u32 i 0 n] {:invariant [(<= i n) (<= acc i)]}
      (set! acc (+ acc 1)))
    acc))
(defn ^u64 main [] (+ (sum-to 10) (as u64 (for-inductive 5))))
"
        chk (m/checked src)
        r-sum (smt/verify-fn chk "sum-to")
        r-bad (smt/verify-fn chk "bad-variant")
        r-for (smt/verify-fn chk "for-inductive")
        ir (m/interpret src)
        {:keys [bin error]} (z/build! (m/zig src) "rattle-ind" "ReleaseSafe")
        nat (if error {:error error} (z/outcome bin))]
    (check! "inductive loop proves n<=1000000 in 1 step"
            (and (= :proved (:status r-sum)) (:inductive r-sum))
            r-sum)
    (check! "inductive loop catches non-decreasing variant"
            (= :counterexample (:status r-bad))
            r-bad)
    (check! "inductive for-range proves n<=10000 in 1 step"
            (and (= :proved (:status r-for)) (:inductive r-for))
            r-for)
    (check! "inductive loops interp + native agree" (and (= {:value 50} ir) (= {:value "50"} nat)) [ir nat])))

(defn test-total-and-linear []
  (check! "^:total accepts bounded total fn"
          (nil? (err-code "(defn ^:total ^u32 f [^u32 n] (loop [^u32 i 0] {:max 4} (if (< i 2) (recur (+ i 1)) i)))"))
          nil)
  (check! "^:total rejects ^:alloc"
          (= :E235 (err-code "(defn ^:total ^:alloc ^u32 f [] 1u32)"))
          nil)
  (check! "^:total rejects unbounded loop"
          (= :E235 (err-code "(defn ^:total ^u32 f [^u32 n] (loop [^u32 i 0] (if (< i n) (recur (+ i 1)) i)))"))
          nil)
  (check! "^:total rejects calling non-total fn"
          (= :E235 (err-code "(defn ^u32 g [] 1u32) (defn ^:total ^u32 f [] (g))"))
          nil)
  (check! "^:total rejects recursion"
          (= :E235 (err-code "(defn ^:total ^u32 f [^u32 n] (if (= n 0) 0 (f (- n 1))))"))
          nil)
  (check! "{:linear true} accepts consumed-once"
          (nil? (err-code "(defstruct Tok [^u32 id] {:linear true}) (defn ^u32 consume [^Tok t] (let [v (. t :id)] (consume! t) v)) (defn ^u32 f [^u32 x] (let [t (Tok x)] (consume t)))"))
          nil)
  (check! "{:linear true} rejects dropped linear binding"
          (= :E236 (err-code "(defstruct Tok [^u32 id] {:linear true}) (defn ^u32 f [^u32 x] (let [t (Tok x)] x))"))
          nil)
  (check! "{:linear true} rejects double-used linear binding"
          (= :E236 (err-code "(defstruct Tok [^u32 id] {:linear true}) (defn ^u32 use1 [^Tok t] (let [v (. t :id)] (consume! t) v)) (defn ^u32 f [^u32 x] (let [t (Tok x)] (+ (use1 t) (use1 t))))"))
          nil)
  (check! "{:linear true} rejects asymmetric if consumption"
          (= :E236 (err-code "(defstruct Tok [^u32 id] {:linear true}) (defn ^u32 use1 [^Tok t] (let [v (. t :id)] (consume! t) v)) (defn ^u32 f [^bool b ^u32 x] (let [t (Tok x)] (if b (use1 t) 0u32)))"))
          nil))

(defn test-cache-only-elide []
  (let [tmp-dir (str (fs/create-temp-dir {:prefix "malm-rattle-"}))
        f (str tmp-dir "/mod.malm")
        zout (str tmp-dir "/mod_malm.zig")
        cdir (str tmp-dir "/cache")]
    (spit f "
(defn ^:total ^u32 safe-add [^u32 x]
  {:requires [(< x 100)]
   :ensures [(<= % 101)]}
  (+ x 1))
(defn ^u32 unsafe-add [^u32 x] (+ x 1))
")
    ;; Cache miss then hit
    (binding [smt/*cache-dir* cdir smt/*cache?* true]
      (let [chk (m/checked-library (slurp f) tmp-dir)
            r1 (smt/verify-fn chk "safe-add")
            r2 (smt/verify-fn chk "safe-add")]
        (check! "cache miss then hit" (and (= :proved (:status r1)) (not (:cached r1)) (:cached r2)) [r1 r2])))
    ;; CLI --only and --manifest
    (let [o (java.io.StringWriter.)
          c (binding [*out* o smt/*cache-dir* cdir]
              (main/-main "verify" f "--only" "safe-add" "--manifest" "--edn"))
          d (edn/read-string (str o))]
      (check! "CLI --only + --manifest"
              (and (= 0 c) (= 1 (count (:results d))) (= "safe-add" (:fn (first (:results d))))
                   (= #{"safe-add"} (get-in d [:manifest :proved-unconditional])))
              d))
    ;; CLI emit-module --proved-elide
    (let [o (java.io.StringWriter.)
          c (binding [*out* o smt/*cache-dir* cdir]
              (main/-main "emit-module" f "-o" zout "--proved-elide" "--edn"))
          d (edn/read-string (str o))
          zig-txt (slurp zout)]
      (check! "emit-module --proved-elide elides safe-add only and keeps :requires"
              (and (= 0 c)
                   (= ["safe-add"] (:elided d))
                   (str/includes? zig-txt "// malm: Z3-proved check elision")
                   (str/includes? zig-txt "precondition failed")
                   (not (str/includes? zig-txt "postcondition failed"))
                   (= 1 (count (re-seq #"@setRuntimeSafety\(false\)" zig-txt))))
              [c d zig-txt]))
    (fs/delete-tree tmp-dir)))

(defn -main []
  (reset! fails [])
  (test-old-and-named-clauses)
  (test-prove-cut)
  (test-opaque-contracts)
  (test-inductive-loops)
  (test-total-and-linear)
  (test-cache-only-elide)
  (if (seq @fails)
    (do (println "FAIL rattle features:") (run! println @fails) false)
    (do (println "ok   rattle features: (old x), prove!, named clauses, ^:opaque, inductive loops, ^:total, :linear, Z3 cache, --only, --manifest, --proved-elide") true)))
