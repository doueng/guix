(ns malm.facts-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as m]
            [malm.facts :as facts]
            [malm.main :as main]
            [malm.scratch]))

(def fails (atom []))

(defn check! [label ok? detail]
  (when-not ok?
    (swap! fails conj (str "  " label ": " (pr-str detail)))))

(defn run-main [& args]
  (let [o (java.io.StringWriter.)
        e (java.io.StringWriter.)
        c (binding [*out* o *err* e] (apply main/-main args))]
    [c (str o) (str e)]))

;; ---------------------------------------------------------------------------
;; 1. Pure parser / codec / boundary tests
;; ---------------------------------------------------------------------------

(defn test-elf64-parser []
  ;; Truncated / non-ELF / wrong class return nil
  (check! "elf64: empty bytes -> nil" (nil? (facts/parse-elf64-sym-sizes (byte-array 0))) nil)
  (check! "elf64: short bytes -> nil" (nil? (facts/parse-elf64-sym-sizes (byte-array 16))) nil)
  (let [bad (byte-array 64)]
    (aset-byte bad 0 (byte 0x7f))
    (aset-byte bad 1 (byte 0x45))
    (aset-byte bad 2 (byte 0x4c))
    (aset-byte bad 3 (byte 0x46))
    (aset-byte bad 4 (byte 1)) ;; 32-bit, not 64-bit
    (aset-byte bad 5 (byte 1))
    (check! "elf64: 32-bit ELF -> nil" (nil? (facts/parse-elf64-sym-sizes bad)) nil))

  ;; Synthetic minimal ELF64 object with 3 sections (NULL, .strtab, .symtab)
  ;; Layout:
  ;;   0..64:   ELF64 header (e_shoff=64, e_shentsize=64, e_shnum=3)
  ;;   64..256: 3 section headers (64 bytes each)
  ;;   256..:   .strtab = "\0foo\0bar\0data_sym\0" (18 bytes)
  ;;   280..:   .symtab = 4 entries x 24 bytes (NULL, foo STT_FUNC size 48, bar STT_FUNC size 128, data_sym STT_OBJECT size 16)
  (let [buf (byte-array 400)
        put8! (fn [i v] (aset-byte buf i (unchecked-byte v)))
        put16! (fn [i v] (put8! i (bit-and v 0xff)) (put8! (+ i 1) (bit-and (bit-shift-right v 8) 0xff)))
        put32! (fn [i v] (dotimes [k 4] (put8! (+ i k) (bit-and (bit-shift-right v (* 8 k)) 0xff))))
        put64! (fn [i v] (dotimes [k 8] (put8! (+ i k) (bit-and (bit-shift-right v (* 8 k)) 0xff))))
        strtab-bytes (.getBytes "\u0000foo\u0000bar\u0000data_sym\u0000" "UTF-8")
        strtab-off 256
        symtab-off 280]
    ;; ELF magic + class64 + little-endian
    (put8! 0 0x7f) (put8! 1 0x45) (put8! 2 0x4c) (put8! 3 0x46)
    (put8! 4 2) (put8! 5 1)
    (put64! 40 64)   ;; e_shoff
    (put16! 58 64)   ;; e_shentsize
    (put16! 60 3)    ;; e_shnum
    ;; sh[1]: .strtab (SHT_STRTAB=3)
    (put32! (+ 64 64 4) 3)
    (put64! (+ 64 64 24) strtab-off)
    (put64! (+ 64 64 32) (alength strtab-bytes))
    ;; sh[2]: .symtab (SHT_SYMTAB=2, sh_link=1, sh_entsize=24)
    (put32! (+ 64 128 4) 2)
    (put64! (+ 64 128 24) symtab-off)
    (put64! (+ 64 128 32) (* 4 24))
    (put32! (+ 64 128 40) 1)
    (put64! (+ 64 128 56) 24)
    ;; copy strtab
    (dotimes [i (alength strtab-bytes)]
      (put8! (+ strtab-off i) (aget strtab-bytes i)))
    ;; sym[1]: foo, STT_FUNC (2), size 48
    (put32! (+ symtab-off 24) 1)
    (put8! (+ symtab-off 24 4) 0x12) ;; STB_GLOBAL | STT_FUNC
    (put64! (+ symtab-off 24 16) 48)
    ;; sym[2]: bar, STT_FUNC (2), size 128
    (put32! (+ symtab-off 48) 5)
    (put8! (+ symtab-off 48 4) 0x02) ;; STB_LOCAL | STT_FUNC
    (put64! (+ symtab-off 48 16) 128)
    ;; sym[3]: data_sym, STT_OBJECT (1), size 16 (must be ignored)
    (put32! (+ symtab-off 72) 9)
    (put8! (+ symtab-off 72 4) 0x11) ;; STB_GLOBAL | STT_OBJECT
    (put64! (+ symtab-off 72 16) 16)
    (let [got (facts/parse-elf64-sym-sizes buf)]
      (check! "elf64: synthetic STT_FUNC sizes" (= {"foo" 48 "bar" 128} got) got))))

(defn test-llvm-ir-and-remarks-parsers []
  (let [ll (str "define internal fastcc i32 @mod.m_add_1(i32 %0) {\n"
                "entry:\n"
                "  ; comment line\n"
                "  #dbg_value(i32 %0, !1, !DIExpression(), !2)\n"
                "  call void @llvm.dbg.value(metadata i32 %0)\n"
                "  %2 = add i32 %0, 1\n"
                "  ret i32 %2\n"
                "}\n"
                "define void @\"mod.m_empty_2\"() {\n"
                "  ret void\n"
                "}\n")
        counts (facts/parse-llvm-ir-counts ll)]
    (check! "llvm-ir: counts non-debug instructions per fn"
            (= {"mod.m_add_1" 2 "mod.m_empty_2" 1} counts)
            counts))

  (let [yaml (str "--- !Passed\n"
                  "Pass:            inline\n"
                  "Name:            Inlined\n"
                  "Function:        mod.m_caller_2\n"
                  "Args:\n"
                  "  - Callee:          mod.m_leaf_1\n"
                  "  - Cost:            '-15'\n"
                  "  - Threshold:       '337'\n"
                  "...\n"
                  "--- !Missed\n"
                  "Pass:            inline\n"
                  "Name:            TooCostly\n"
                  "Function:        mod.m_caller_2\n"
                  "Args:\n"
                  "  - Callee:          mod.m_big_3\n"
                  "  - Cost:            '440'\n"
                  "  - Threshold:       '225'\n"
                  "...\n"
                  "--- !Analysis\n"
                  "Pass:            loop-vectorize\n"
                  "Name:            CantIdentifyArrayBounds\n"
                  "DebugLoc:        { File: 'a.zig', Line: 42, Column: 8 }\n"
                  "Function:        mod.m_big_3\n"
                  "Args:\n"
                  "  - String:          'loop not vectorized: '\n"
                  "  - String:          cannot identify array bounds\n"
                  "...\n"
                  "--- !Missed\n"
                  "Pass:            loop-vectorize\n"
                  "Name:            MissedDetails\n"
                  "DebugLoc:        { File: 'a.zig', Line: 42, Column: 8 }\n"
                  "Function:        mod.m_big_3\n"
                  "Args:\n"
                  "  - String:          loop not vectorized\n"
                  "...\n"
                  "--- !Passed\n"
                  "Pass:            loop-vectorize\n"
                  "Name:            Vectorized\n"
                  "DebugLoc:        { File: 'a.zig', Line: 10, Column: 4 }\n"
                  "Function:        mod.m_caller_2\n"
                  "Args:\n"
                  "  - String:          'vectorized loop (vectorization width: '\n"
                  "  - VectorizationFactor: '4'\n"
                  "  - String:          ', interleaved count: '\n"
                  "  - InterleaveCount: '2'\n"
                  "  - String:          ')'\n"
                  "...\n")
        parsed (facts/parse-opt-remarks yaml)
        z->nm {"m_leaf_1" "leaf" "m_caller_2" "caller" "m_big_3" "big"}
        summ (facts/summarize-remarks parsed z->nm {"leaf" 8 "caller" 30 "big" 76})]
    (check! "remarks: inline passed + missed enriched with callee_ir"
            (and (= [{:callee "leaf" :count 1 :cost -15 :threshold 337}] (get-in summ ["caller" :inlined]))
                 (= 1 (count (get-in summ ["caller" :not-inlined])))
                 (= "big" (:callee (first (get-in summ ["caller" :not-inlined]))))
                 (= 76 (:callee_ir (first (get-in summ ["caller" :not-inlined]))))
                 (str/includes? (:reason (first (get-in summ ["caller" :not-inlined]))) "76 IR instructions"))
            summ)
    (check! "remarks: loop-vectorize vectorized + specific analysis deduplicates generic missed"
            (and (= [{:status "vectorized" :width 4 :interleave 2 :line 10
                      :reason "vectorized loop (vectorization width: 4, interleaved count: 2)"}]
                    (get-in summ ["caller" :loops]))
                 (= [{:status "not_vectorized" :code "CantIdentifyArrayBounds" :line 42
                      :reason "loop not vectorized: cannot identify array bounds"}]
                    (get-in summ ["big" :loops])))
            summ)))

;; ---------------------------------------------------------------------------
;; 2. Property-based test with reach assertions: transitive effect witnesses
;; ---------------------------------------------------------------------------

(defn- prng [seed]
  (let [st (atom (long seed))]
    (fn [bound]
      (let [x (swap! st #(unchecked-add (unchecked-multiply % 6364136223846793005) 1442695040888963407))
            u (bit-and (unsigned-bit-shift-right x 17) 0x7fffffff)]
        (mod u bound)))))

(defn- gen-random-program
  "Generate a valid Malm DAG program with n functions (f0 .. f_{n-1}) and random
  leaf effects + acyclic call edges."
  [rnd n]
  (let [leaf-kinds [:pure :trap :error :alloc :mut :syscall :extern]
        kinds (mapv (fn [_] (nth leaf-kinds (rnd (count leaf-kinds)))) (range n))
        ;; Acyclic call edges: fi may call fj for j < i (and respecting ^:alloc)
        alloc-mask (atom (set (keep-indexed #(when (= :alloc %2) %1) kinds)))
        edges (vec (for [i (range n)]
                     (vec (for [j (range i)
                                :when (and (zero? (rnd 2))
                                           (or (not (@alloc-mask j))
                                               (do (swap! alloc-mask conj i) true)))]
                            j))))
        alloc? @alloc-mask
        fn-src
        (fn [i]
          (let [nm (str "f" i)
                k (nth kinds i)
                cs (nth edges i)
                flag (if (alloc? i) "^:alloc " "")
                call-expr (fn [j]
                            (let [jk (nth kinds j)]
                              (case jk
                                :error (str "(match (f" j " x) [:ok v] v [:err _] 0i32)")
                                :mut (str "(let-mut [tmp x] (f" j " tmp) tmp)")
                                (str "(f" j " x)"))))
                calls-sum (if (empty? cs)
                            "x"
                            (reduce (fn [acc j] (str "(+% " acc " " (call-expr j) ")"))
                                    "0i32" cs))]
            (case k
              :pure (str "(defn " flag "^i32 " nm " [^i32 x] (+% " calls-sum " 1i32))")
              :trap (str "(defn " flag "^i32 " nm " [^i32 x] (+ " calls-sum " 1i32))")
              :error (str "(defn " flag "^(! i32 MyErr) " nm " [^i32 x] (if (= x 0i32) (err :Bad) (ok (+% " calls-sum " 1i32))))")
              :alloc (str "(defn ^:alloc ^i32 " nm " [^i32 x] (if-some [b (alloc i32 4usize)] (do (free! b) (+% " calls-sum " 1i32)) 0i32))")
              :mut (str "(defn " flag "^void " nm " [^(&mut i32) p] (let [x p] (set! p (+% " calls-sum " 1i32))))")
              :syscall (str "(defn " flag "^i32 " nm " [^i32 x] (do (sys-write x) (+% " calls-sum " 1i32)))")
              :extern (str "(defn " flag "^i32 " nm " [^i32 x] (do (ext-pure x) (+% " calls-sum " 1i32)))"))))]
    {:kinds kinds
     :edges edges
     :src (str "(deferror MyErr [:Bad])\n"
               "(defextern ^i32 sys-write \"std.os.linux.write\" [^i32 fd])\n"
               "(defextern ^i32 ext-pure \"my_c_helper\" [^i32 x])\n"
               (str/join "\n" (map fn-src (range n))))}))

(defn test-effect-witness-properties []
  (let [rnd (prng 20261226)
        reached (atom #{})]
    (dotimes [trial 50]
      (let [n (+ 3 (rnd 6))
            {:keys [src]} (gen-random-program rnd n)
            chk (m/checked-library src)
            effs (facts/analyze-effects chk)
            call-map (into {} (for [f (:fns chk)]
                                [(:name f)
                                 (set (->> (tree-seq coll? seq (:body f))
                                           (keep #(when (and (map? %) (= :call (:op %)) (not (:zig-fn %))) (:name %)))))]))]
        ;; Verify closure soundness and shortest-witness validity across all functions and effects
        (doseq [[fn-nm emap] effs]
          (when (not-any? #(:present (get emap %)) [:may-throw :allocates :mutates :syscall :extern-call])
            (swap! reached conj :pure))
          (doseq [ek facts/effect-keys
                  :let [w (get emap ek)]]
            (when (:present w)
              (swap! reached conj ek)
              (when-not (:direct w) (swap! reached conj :transitive))
              (let [chain (:witness w)]
                (check! (str "pbt#" trial " witness starts at " fn-nm " for " ek)
                        (= fn-nm (first chain))
                        [fn-nm ek w])
                (check! (str "pbt#" trial " witness edges are real calls")
                        (every? (fn [[u v]] (contains? (get call-map u) v))
                                (partition 2 1 chain))
                        [fn-nm ek chain call-map])
                (check! (str "pbt#" trial " witness leaf is direct")
                        (boolean (:direct (get-in effs [(peek chain) ek])))
                        [fn-nm ek chain])))
            ;; Transitive closure soundness: if A calls B and B has ek, A must have ek
            (doseq [callee (get call-map fn-nm)]
              (when (get-in effs [callee ek :present])
                (check! (str "pbt#" trial " closure " fn-nm " -> " callee " for " ek)
                        (boolean (:present w))
                        [fn-nm callee ek]))))
          ;; may-throw invariant: present iff may-trap OR may-error
          (check! (str "pbt#" trial " may-throw == may-trap || may-error on " fn-nm)
                  (= (boolean (get-in emap [:may-throw :present]))
                     (boolean (or (get-in emap [:may-trap :present])
                                  (get-in emap [:may-error :present]))))
                  [fn-nm emap]))))
    ;; Reach assertions: verify generator actually exercised every effect class + pure + transitive
    (let [want #{:pure :transitive :may-throw :may-trap :may-error :allocates :mutates :syscall :extern-call}]
      (check! "pbt reach: all effect classes + pure + transitive covered"
              (every? @reached want)
              {:missing (remove @reached want) :reached @reached}))))

;; ---------------------------------------------------------------------------
;; 3. Thin real-boundary E2E: malm map/build --facts=facts.json on real .malm
;; ---------------------------------------------------------------------------

(defn test-e2e-real-codegen-facts []
  (when (main/zig-fmt "")
    (let [tmp (str (fs/create-temp-dir {:prefix "malm-facts-e2e-"}))]
      (try
        ;; (a) bench/clip.malm via malm map --facts=... --mode fast
        (let [facts-path (str tmp "/clip-facts.json")
              [c out err] (run-main "map" "bench/clip.malm" (str "--facts=" facts-path) "--mode" "fast")
              m-edn (edn/read-string out)
              doc (json/parse-string (slurp facts-path) true)
              by-fn (into {} (map (juxt :name identity) (:functions doc)))]
          (check! "e2e clip.malm: exit 0 + schema + codegen true"
                  (and (= 0 c) (= "malm-facts/1" (:schema doc)) (= true (:codegen doc))
                       (= "fast" (:mode doc)) (= facts-path (:facts-out m-edn)))
                  [c err (:schema doc) (:codegen doc)])
          (check! "e2e clip.malm: all 7 fns have ir_before, ir_after, code_bytes > 0"
                  (and (= 7 (count (:functions doc)))
                       (every? #(and (pos? (:ir_before %)) (pos? (:ir_after %)) (pos? (:code_bytes %)))
                               (:functions doc)))
                  (mapv #(select-keys % [:name :ir_before :ir_after :code_bytes]) (:functions doc)))
          (check! "e2e clip.malm: main inlined boxes-of & boxes-area, did NOT inline boxes-subtract! with reason"
                  (let [mf (by-fn "main")
                        inlined-names (set (map :callee (:inlined mf)))
                        ni (first (filter #(= "boxes-subtract!" (:callee %)) (:not_inlined mf)))]
                    (and (contains? inlined-names "boxes-of")
                         (contains? inlined-names "boxes-area")
                         (some? ni)
                         (str/includes? (:reason ni) "too costly to inline")
                         (pos? (:callee_ir ni))))
                  (select-keys (by-fn "main") [:inlined :not_inlined]))
          (check! "e2e clip.malm: boxes-subtract! has loop not_vectorized reason; boxes-area vectorized"
                  (let [sub-loops (:loops (by-fn "boxes-subtract!"))
                        area-loops (:loops (by-fn "boxes-area"))]
                    (and (some #(= "not_vectorized" (:status %)) sub-loops)
                         (some #(= "vectorized" (:status %)) area-loops)))
                  {:sub (:loops (by-fn "boxes-subtract!")) :area (:loops (by-fn "boxes-area"))})
          (check! "e2e clip.malm: box-intersect direct may_trap; boxes-subtract! direct mutates; main transitive mutates"
                  (let [w (get-in (by-fn "main") [:effects :mutates :witness])]
                    (and (true? (get-in (by-fn "box-intersect") [:effects :may_trap :direct]))
                         (true? (get-in (by-fn "boxes-subtract!") [:effects :mutates :direct]))
                         (true? (get-in (by-fn "main") [:effects :mutates :present]))
                         (false? (get-in (by-fn "main") [:effects :mutates :direct]))
                         (= 2 (count w))
                         (= "main" (first w))
                         (contains? #{"boxes-of" "boxes-subtract!"} (second w))))
                  {:bi (:effects (by-fn "box-intersect"))
                   :sub (:effects (by-fn "boxes-subtract!"))
                   :main (:effects (by-fn "main"))}))

        ;; (b) malm build --facts=... on multi-module :require program
        (let [app-dir (str tmp "/app")
              lib-dir (str tmp "/lib/math")
              _ (fs/create-dirs app-dir)
              _ (fs/create-dirs lib-dir)
              _ (spit (str lib-dir "/ops.malm")
                      "(ns math.ops)\n(defn ^i32 dbl [^i32 x] (+% x x))\n")
              main-f (str app-dir "/prog.malm")
              _ (spit main-f
                      "(ns app.prog (:require [math.ops :as ops]))\n(defn ^i32 main [] (ops/dbl 21i32))\n")
              bin-out (str tmp "/prog-bin")
              facts-out (str tmp "/prog-facts.json")
              [c out err] (run-main "build" main-f "-I" (str tmp "/lib") "-o" bin-out "--mode" "fast" "--facts" facts-out "--edn")
              res (edn/read-string out)
              doc (json/parse-string (slurp facts-out) true)]
          (check! "e2e multi-module build --facts"
                  (and (= 0 c) (= true (:facts-codegen res)) (= "malm-facts/1" (:schema doc))
                       (= true (:codegen doc))
                       (= "42" (str/trim (:out (sh/sh bin-out)))))
                  [c out err doc])
          ;; Imported pure Malm function call must not be misclassified as extern_call
          (let [main-fn (first (filter #(= "main" (:name %)) (:functions doc)))]
            (check! "e2e multi-module pure import not extern_call"
                    (= false (get-in main-fn [:effects :extern_call :present]))
                    main-fn)))

        ;; (b2) hyphenated defconst + ^:opaque regression under malm map --codegen --require-codegen
        (let [mod-f (str tmp "/opaque_const.malm")
              facts-out (str tmp "/opaque_const.json")
              _ (spit mod-f (str "(defconst ^u64 max-ttl-ns 15000000000u64)\n"
                                 "(defn ^:opaque ^bool ttl-ok [^u64 v] (<= v max-ttl-ns))\n"
                                 "(defn ^bool check-ttl [^u64 v] (ttl-ok v))\n"))
              [c out err] (run-main "map" mod-f "--codegen" "--require-codegen" "--mode" "fast" "--facts" facts-out)
              doc (json/parse-string (slurp facts-out) true)
              by-name (into {} (map (juxt :name identity) (:functions doc)))]
          (check! "regression: hyphenated defconst + ^:opaque compiles and has zero extern_call"
                  (and (= 0 c) (= true (:codegen doc))
                       (= false (get-in by-name ["ttl-ok" :effects :extern_call :present]))
                       (= false (get-in by-name ["check-ttl" :effects :extern_call :present])))
                  [c out err doc]))

        ;; (c) bad CLI invocations return exit 2
        (let [bad-cases [["map" "examples/tour.malm" "--facts="]
                         ["map" "examples/tour.malm" "--facts"]
                         ["map" "examples/tour.malm" "--mode" "turbo"]
                         ["run" "examples/tour.malm" "--facts=x.json"]
                         ["check" "examples/tour.malm" "--codegen"]]]
          (doseq [args bad-cases]
            (let [[c o] (apply run-main args)]
              (check! (str "cli bad args " (pr-str args))
                      (and (= 2 c) (str/starts-with? o "usage:"))
                      [c o]))))
        (finally
          (fs/delete-tree tmp))))))

(defn -main []
  (reset! fails [])
  (test-elf64-parser)
  (test-llvm-ir-and-remarks-parsers)
  (test-effect-witness-properties)
  (test-e2e-real-codegen-facts)
  (if (seq @fails)
    (do (println "FAIL facts:") (run! println @fails) false)
    (do (println "ok   facts: ELF64, LLVM IR/remarks, 50-trial effect-witness PBT+reach, real clip/multi-module E2E") true)))
