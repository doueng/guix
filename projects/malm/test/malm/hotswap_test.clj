;; Stage 1 gate: schema-hash reflection, defhotswap POD & zero-alloc checks,
;; C-ABI lowering (? T out-param & slice ptr+len), Z3 + ^:verify-pbt gate,
;; real zig build-lib -dynamic .so compilation, out-of-process pre-flight
;; (magic, schema_hash mismatch rejection + manifest diff, dlclose /proc/self/maps).
(ns malm.hotswap-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.core :as m]
            [malm.hotswap :as hs]
            [malm.scratch]))

(def sample-src
  "(defenum Mode u8 [:a :b])
(defstruct State [^i32 x ^Mode mode] {:extern true :defaults {:x 0i32 :mode :a}})
(defn ^i32 step [^(&mut State) s ^i32 d]
  {:requires [(>= d -100i32) (<= d 100i32) (>= (. s :x) -1000i32) (<= (. s :x) 1000i32)]}
  (set! (. s :x) (+ (. s :x) d))
  (. s :x))
(defn ^(? i32) maybe-pos [^(& State) s]
  (if (> (. s :x) 0i32) (some (. s :x)) nil))
(defn ^usize slice-len [^(slice u8) bs] (len bs))
(defn ^:verify-pbt ^f32 damped [^f32 t]
  (if (<= t 0.0f32) 0.0f32 (if (>= t 1.0f32) 1.0f32 (- 1.0f32 (exp (- 0.0f32 (* 3.0f32 t)))))))
(defhotswap SampleVTable
  {:version 1
   :state [State]
   :exports {:step step :maybe-pos maybe-pos :slice-len slice-len :damped damped}})
")

(defn- fails-with? [src err-code]
  (try
    (m/checked-module src)
    false
    (catch clojure.lang.ExceptionInfo x
      (= err-code (:malm/error (ex-data x))))))

(defn test-schema-and-checks []
  (let [chk1 (m/checked-module sample-src)
        hs1 (first (:hotswaps chk1))
        ;; Reordering or renaming a field changes schema_hash
        changed-src (str/replace sample-src "[^i32 x ^Mode mode]" "[^Mode mode ^i32 x]")
        chk2 (m/checked-module changed-src)
        hs2 (first (:hotswaps chk2))
        ;; Non-extern struct rejected
        bad-pod "(defstruct S [^i32 x]) (defn ^i32 f [^(& S) s] (. s :x)) (defhotswap V {:state [S] :exports {:f f}})"
        ;; ^:alloc export rejected
        bad-alloc "(defstruct S [^i32 x] {:extern true}) (defn ^:alloc ^i32 f [^(& S) s] (. s :x)) (defhotswap V {:state [S] :exports {:f f}})"
        ;; type-info includes :schema-hash and :extern
        ct-src "(defstruct P [^i32 a] {:extern true})
(defcomptime check-ti [] (let [ti (type-info :P)] (if (and (:extern ti) (= 16 (count (:schema-hash ti)))) `(defconst ^i32 ok-hash 1i32) `(defconst ^i32 ok-hash 0i32))))
(comptime (check-ti))"
        ct-chk (m/checked-module ct-src)
        ok-val (:v (first (:consts ct-chk)))
        diffs (hs/diff-manifest (:manifest hs1) (:manifest hs2))
        ok? (and (= 16 (count (:schema-hash hs1)))
                 (not= (:schema-hash hs1) (:schema-hash hs2))
                 (fails-with? bad-pod :E220)
                 (fails-with? bad-alloc :E230)
                 (= 1 ok-val)
                 (vector? diffs))]
    (if ok?
      (do (println "ok   hotswap schema-hash, POD & zero-alloc checks, type-info reflection") true)
      (do (println "FAIL hotswap schema/checks:" {:h1 (:schema-hash hs1) :h2 (:schema-hash hs2) :ok-val ok-val}) false))))

(defn test-build-and-preflight []
  (let [tmp (str (fs/create-temp-dir {:prefix "malm-hs-test-"}))
        f (str tmp "/sample.malm")
        _ (spit f sample-src)
        r1 (hs/build-dylib! f {:out (str tmp "/v1.so") :build-seq 1})
        ;; Second warm build measures cached incremental latency
        r2 (hs/build-dylib! f {:out (str tmp "/v2.so") :build-seq 2 :expect-hash (:schema-hash r1)})
        ;; Schema mismatch must be cleanly refused by preflight
        r-bad-hash (hs/build-dylib! f {:out (str tmp "/v3.so") :build-seq 3 :expect-hash "deadbeefcafebabe" :skip-verify? true})
        ;; Planted overflow bug must be rejected by Z3 verification gate
        f-bug (str tmp "/bug.malm")
        _ (spit f-bug "(defstruct S [^i8 x] {:extern true})
(defn ^i8 boom [^(&mut S) s] (set! (. s :x) (+ (. s :x) 1i8)) (. s :x))
(defhotswap BugV {:state [S] :exports {:boom boom}})")
        r-bug (hs/build-dylib! f-bug {:out (str tmp "/bug.so")})
        ;; Unannotated transcendental rejected unless ^:verify-pbt
        f-exp (str tmp "/exp_no_pbt.malm")
        _ (spit f-exp "(defstruct S [^f32 x] {:extern true})
(defn ^f32 g [^(& S) s] (exp (. s :x)))
(defhotswap ExpV {:state [S] :exports {:g g}})")
        r-exp (hs/build-dylib! f-exp {:out (str tmp "/exp.so")})
        _ (fs/delete-tree tmp)
        ok? (and (:ok r1)
                 (:ok r2)
                 (= (:schema-hash r1) (get-in r2 [:preflight :schema-hash]))
                 (true? (get-in r2 [:preflight :unmapped]))
                 (not (:ok r-bad-hash))
                 (= :preflight (:stage r-bad-hash))
                 (= :schema-mismatch (get-in r-bad-hash [:preflight :stage]))
                 (not (:ok r-bug))
                 (= :verify (:stage r-bug))
                 (not (:ok r-exp))
                 (= :verify (:stage r-exp)))]
    (if ok?
      (do (println (format "ok   hotswap dylib + preflight: .so built (warm %.0f ms), unmapped:true, ^:verify-pbt ok, schema-mismatch & Z3 bug rejected" (:ms r2))) true)
      (do (println "FAIL hotswap build/preflight:" {:r1 r1 :r2 r2 :r-bad-hash r-bad-hash :r-bug r-bug :r-exp r-exp}) false))))

(defn test-watchdog
  "The preflight limit is on CPU time: a module whose load spins is stopped,
  and one whose load takes longer than the limit without computing, as when a
  busy machine keeps it waiting, is not. Loading it is all this asks, so the
  module has no Malm entry and stops at :dlsym."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "malm-hs-watchdog-"}))
        load-taking (fn [nm body]
                      (spit (str dir "/" nm ".c")
                            (str "#include <unistd.h>\n__attribute__((constructor)) static void on_load(void) { " body " }\n"))
                      (let [so (str dir "/" nm ".so")
                            {:keys [exit err]} (sh/sh (hs/zig-cmd) "cc" "-shared" "-fPIC" "-o" so (str dir "/" nm ".c"))]
                        (if (zero? exit) (hs/preflight-so! so) {:cc err})))
        waits (load-taking "waits" "usleep(1300000);")
        spins (load-taking "spins" "volatile int on = 1; while (on) {}")]
    (fs/delete-tree dir)
    (if (and (= :dlsym (:stage waits)) (= :preflight-crash (:stage spins)) (= 124 (:exit spins)))
      (do (println "ok   hotswap preflight watchdog: a spinning load stopped, a waiting one let through") true)
      (do (println "FAIL hotswap preflight watchdog:" {:waits waits :spins spins}) false))))

(defn -main []
  (and (test-schema-and-checks) (test-build-and-preflight) (test-watchdog)))
