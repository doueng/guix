(ns malm.main
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.equiv :as equiv]
            [malm.facts :as facts]
            [malm.glsl :as glsl]
            [malm.hotswap :as hs]
            [malm.ledger :as ledger]
            [malm.pbt :as pbt]
            [malm.quint :as q]
            [malm.smt :as smt]
            [malm.snabb :as sb]))

(def modes {"safe" "ReleaseSafe" "fast" "ReleaseFast" "small" "ReleaseSmall" "debug" "Debug"})

(defn usage []
  (println "usage: malm check|emit|run|verify|pbt|quint|expand FILE [--edn] | malm verify FILE [--only PREFIX] [--rlimit N] [--fail-on-unknown] [--manifest] [--manifest-out OUT] [--expect-manifest IN] | malm equiv OLD.malm OLD_FN NEW.malm NEW_FN [--mode refine|strict] [--allow-contract-drop] [--rlimit N] [--unroll N] [--slice-max N] [--timeout-ms N] [--dump-smt [PATH]] [--edn] | malm emit-quint FILE [-o OUT] | malm emit-dylib FILE [-o OUT] [--seq N] | malm swap|watch FILE [-o OUT] [--mode safe|fast|debug] [--host segel|tern] [--slot NAME] [--expect-hash HEX] [--skip-verify] [--edn] | malm map FILE [--with-verify] [--codegen] [--mode safe|fast|small|debug] [--facts[=]OUT] [--emit-facts] | malm build FILE [-o OUT] [--mode safe|fast|small] [--facts[=]OUT] [--emit-facts] [--edn] | malm emit[-module] FILE [-o OUT] [--rt|--shared-rt IMPORT] [--fmt] [--mode safe|fast|small|debug] [--facts[=]OUT] [--emit-facts] [--edn] | malm emit-rt [-o OUT]")
  2)

(defn options
  "build's flags as a map, or nil when they are not valid option pairs."
  [args]
  (when (even? (count args))
    (let [pairs (partition 2 args)]
      (when (and (every? #{"-o" "--mode" "--facts" "--facts-sock"} (map first pairs))
                 (apply distinct? "" (map first pairs))
                 (every? (comp not str/blank? second) pairs))
        (into {} (map vec pairs))))))

(defn fs-name
  "The file name, without the directories: a generated file names its source
  the same from a checkout or a build sandbox."
  [file]
  (last (str/split file #"/")))

(defn file-dir [file] (str (or (fs/parent file) ".")))

(def ^:dynamic *edn*
  "True under --edn: a command returns its result as data, printed once."
  false)

(defn out! [& lines]
  (when-not *edn* (doseq [l lines] (println l))))

(defn zig-cmd [] (or (System/getenv "MALM_ZIG") "zig"))

(defn zig-fmt
  "z laid out by zig fmt, one statement per line (generated Zig is one line
  per function otherwise); nil when zig fmt is not there or fails."
  [z]
  (let [r (try (sh/sh (zig-cmd) "fmt" "--stdin" :in z) (catch Exception _ nil))]
    (when (and r (zero? (:exit r))) (:out r))))

(defn fmt!
  "--fmt: z through zig fmt, or a compile-style error when it can't be."
  [z]
  (or (zig-fmt z)
      (throw (ex-info "--fmt needs zig fmt: set MALM_ZIG or put zig on PATH" {:malm/error :E400 :span [0 0]}))))

(defn zig-files
  "The .zig files a file at abs path p zig-imports, {abs-path text}: a
  staged build copies them (a named module such as \"segel_c\" comes from
  the build, not from here)."
  [p imports]
  (into {} (for [i imports
                 :when (and (not (:abs i)) (str/ends-with? (str (:zig-path i)) ".zig"))
                 :let [f (str (fs/normalize (fs/path (fs/parent p) (:zig-path i))))]
                 :when (fs/regular-file? f)]
             [f (slurp f)])))

(defn module-files
  "Every .malm file the program at abs path main requires, directly or
  through another module, with its emitted Zig text keyed by the exact
  target .zig path (honoring custom :zig paths such as ../limits.zig)."
  [main imports]
  (let [imp-entries (fn [importer imps]
                      (for [i imps :when (:abs i)]
                        [(:abs i)
                         (if (and (:zig-path i) (str/ends-with? (str (:zig-path i)) ".zig"))
                           (str (fs/normalize (fs/path (fs/parent importer) (:zig-path i))))
                           (str/replace (:abs i) #"\.malm$" "_malm.zig"))]))]
    (loop [todo (imp-entries main imports), seen-src #{}, out {}]
      (if-let [[src-p zig-p] (first todo)]
        (if (or (seen-src [src-p zig-p]) (= src-p main))
          (recur (rest todo) seen-src out)
          (let [s (slurp src-p)
                chk (m/checked-module s (file-dir src-p))
                mz (e/emit-module chk (fs-name src-p) nil)]
            (recur (concat (rest todo) (imp-entries src-p (:imports chk)))
                   (conj seen-src [src-p zig-p])
                   (-> out
                       (assoc zig-p mz)
                       (into (zig-files src-p (:imports chk)))))))
        out))))

(defn staged-root
  "A program that requires modules builds from a scratch tree: each module's
  emitted .zig where its importer expects it, relative to the files' common
  directory, the program beside its source and a root.zig at the top that
  re-exports main (Zig will not import a file above the root file's directory)."
  [file z imports]
  (let [main (str (fs/normalize (fs/absolutize file)))
        mods (merge (zig-files main imports) (module-files main imports))
        dirs (map #(str/split (str (fs/parent %)) #"/") (cons main (keys mods)))
        common (str/join "/" (map first (take-while #(apply = %) (apply map vector dirs))))
        rel #(subs % (inc (count common)))
        stage (str (fs/create-temp-dir {:prefix "malm-build-"}))
        put! (fn [r text] (let [f (str stage "/" r)] (fs/create-dirs (fs/parent f)) (spit f text)))
        main-rel (str/replace (rel main) #"\.malm$" ".zig")]
    (doseq [[p mz] mods] (put! (rel p) mz))
    (put! main-rel z)
    (put! "root.zig" (str "const app = @import(\"" main-rel "\");\n"
                          "pub const panic = app.panic;\npub const std_options = app.std_options;\npub const main = app.main;\n"))
    (str stage "/root.zig")))

(defn stage-analysis-root
  "Stage an analysis Zig root and its transitive .malm/.zig imports into stage dir."
  [stage file z imports]
  (let [main (str (fs/normalize (fs/absolutize file)))
        mods (merge (zig-files main imports) (module-files main imports))
        dirs (map #(str/split (str (fs/parent %)) #"/") (cons main (keys mods)))
        common (str/join "/" (map first (take-while #(apply = %) (apply map vector dirs))))
        rel #(subs % (inc (count common)))
        put! (fn [r text] (let [f (str stage "/" r)] (fs/create-dirs (fs/parent f)) (spit f text)))
        main-rel (str/replace (rel main) #"\.malm$" "_analysis.zig")]
    (doseq [[p mz] mods] (put! (rel p) mz))
    (put! main-rel z)
    (put! "root.zig" (str "comptime { _ = @import(\"" main-rel "\"); }\n"))
    (str stage "/root.zig")))

(defn maybe-emit-facts!
  "When --facts OUT or --emit-facts is requested, collect codegen facts (when
  possible), write malm-facts/1 JSON to OUT, and optionally publish to factd.
  Returns a map of extra keys to attach to the command result (or nil)."
  [file chk opts flags & [{:keys [verify proved-fns default-mode]}]]
  (let [facts-out (opts "--facts")
        emit-factd? (boolean (flags "--emit-facts"))]
    (when (or facts-out emit-factd?)
      (let [mode (or (opts "--mode") default-mode "fast")
            cg (facts/collect-codegen-facts file chk
                                            {:mode mode
                                             :zig-cmd (zig-cmd)
                                             :proved-fns proved-fns
                                             :stage-imports-fn stage-analysis-root})
            doc (facts/build-facts file chk {:mode mode :verify verify :codegen cg})
            _ (when facts-out (facts/write-facts-json! facts-out doc))
            pub (when emit-factd?
                  (facts/publish-facts! doc {:sock (opts "--facts-sock")}))]
        (cond-> {:facts-codegen (:ok cg)}
          facts-out (assoc :facts-out facts-out)
          (not (:ok cg)) (assoc :facts-codegen-error (:error cg))
          pub (assoc :factd pub))))))

(defn build [file s opts flags]
  (let [out (get opts "-o" (str/replace file #"\.malm$" ""))
        mode-name (get opts "--mode" "safe")
        mode (modes mode-name)
        zig-src (str out ".zig")
        chk (m/checked s (file-dir file))
        z (e/emit-program chk)
        root (if (some :abs (:imports chk)) (staged-root file z (:imports chk)) zig-src)]
    (spit zig-src (or (zig-fmt z) z))
    (let [{:keys [exit err]} (apply sh/sh (zig-cmd) "build-exe" (str "-O" mode)
                                    (str "-femit-bin=" (fs/absolutize out))
                                    (concat (when (= mode "ReleaseSmall") ["-fstrip"]) [root]))]
      (when (not= root zig-src) (fs/delete-tree (fs/parent root)))
      (if (zero? exit)
        (let [extra (maybe-emit-facts! file chk opts flags {:default-mode mode-name})]
          (out! out)
          [0 (merge {:out out} extra)])
        (do (when-not *edn* (binding [*out* *err*] (print err))) [1 {:zig-error err}])))))

(defn verify-results
  ([chk] (verify-results chk {}))
  ([chk opts]
   (let [rs (smt/verify-program chk opts)
         only (:only opts)]
     (into (mapv #(select-keys % [:fn :status :ms :checks :args :replay :reason :slice-max :inductive :assumptions :cached]) rs)
           (for [g (:generics chk) f (:fns g)
                 :let [nm (str (:name g) "/" (:name f))]
                 :when (or (nil? only) (= nm only) (str/starts-with? nm only))]
             {:fn nm :status :skipped
              :reason "a generic's defns are not encoded for Z3 yet: not proved"})))))

(def verdict-rank
  "How strong a verdict is, for --expect-manifest: a function may only move up."
  {:proved 2 :unknown 1 :skipped 1 :counterexample 0})

(defn manifest-regressions
  "The functions of expected (a --manifest-out file's :verdicts) whose
  verdict in rs is weaker, or that rs lacks: [{:fn :was :now}]."
  [expected rs]
  (let [now (into {} (map (juxt :fn :status) rs))]
    (vec (for [[f was] (sort-by key expected)
               :let [st (get now f :missing)]
               :when (< (verdict-rank st -1) (verdict-rank was 0))]
            {:fn f :was was :now st}))))

(defn contract-regressions
  "How the contracts of now promise less than those of expected (manifests of
  a --manifest-out file or smt/verdict-manifest): an :ensures or :invariant
  clause is gone, or a recorded function has a new :requires clause:
  [{:fn :kind :lost|:added clause}]. A changed clause counts as gone. A
  manifest from before contracts were recorded expects none."
  [expected now]
  (when-let [was (:contracts expected)]
    (vec (concat
          (for [[f kinds] was, kind [:ensures :invariant]
                clause (remove (get-in now [:contracts f kind] #{}) (get kinds kind))]
            {:fn f :kind kind :lost clause})
          (for [[f {:keys [requires]}] (:contracts now)
                :when (contains? (:verdicts expected) f)
                clause (remove (get-in was [f :requires] #{}) requires)]
            {:fn f :kind :requires :added clause})))))

(defn run-verify
  ([s dir] (run-verify s dir {} #{}))
  ([s dir opts flags]
   (let [chk (m/checked-library s dir)
         vopts (cond-> {}
                 (opts "--only") (assoc :only (opts "--only"))
                 (opts "--rlimit") (assoc :rlimit (opts "--rlimit")))
         rs (binding [smt/*cache?* (not (flags "--no-cache"))]
              (verify-results chk vopts))
         manifest (smt/verdict-manifest chk rs)]
     (doseq [{:keys [fn status ms checks args replay reason slice-max inductive assumptions cached]} rs]
       (out! (case status
               :proved (format "PROVED  %-22s (%d checks, %.1f ms%s%s%s%s)" fn checks ms
                               (if slice-max (str ", slices up to " slice-max) "")
                               (if inductive ", inductive" "")
                               (if (seq assumptions) (str ", opaque:" (str/join "," (map :fn assumptions))) "")
                               (if cached ", cached" ""))
               :counterexample (format "FAILED  %-22s counterexample %s -> %s (%.1f ms)" fn (pr-str args) (pr-str replay) ms)
               :skipped (format "SKIPPED %-22s (%s)" fn reason)
               (format "UNKNOWN %-22s (%s, %.1f ms)" fn reason ms))))
     (when (flags "--manifest")
       (let [{:keys [proved failed unknown skipped total-flagged proved-unconditional]} (:counts manifest)]
         (out! (format "MANIFEST proved=%d (unconditional=%d) failed=%d unknown=%d skipped=%d total-flagged=%d assumptions=%d"
                       proved proved-unconditional failed unknown skipped total-flagged (count (:assumptions manifest))))
         (doseq [a (:assumptions manifest)]
           (out! (str "  ASSUME " (pr-str a))))))
     (when-let [o (opts "--manifest-out")]
       (spit o (with-out-str (pp/pprint (assoc manifest
                                                           :rlimit (:rlimit (smt/z3-budget vopts))
                                                           :verdicts (into (sorted-map) (map (juxt :fn :status) rs)))))))
     (let [unproved (when (flags "--fail-on-unknown") (vec (remove #(= :proved (:status %)) rs)))
           expected (when-let [f (opts "--expect-manifest")] (edn/read-string (slurp f)))
           regressed (when expected
                       (into (manifest-regressions (:verdicts expected) rs)
                             (contract-regressions expected manifest)))]
       (doseq [r unproved] (out! (format "STRICT  %-22s not proved (%s)" (:fn r) (name (:status r)))))
       (doseq [{f :fn :keys [was now kind lost added]} regressed]
          (out! (format "REGRESS %-22s %s" f
                        (cond lost (str "lost " kind " " lost)
                              added (str "new " kind " " added)
                              :else (str "was " (name was) ", now " (name now))))))
       [(if (or (some #(= :counterexample (:status %)) rs) (seq unproved) (seq regressed)) 1 0)
        (cond-> {:results rs}
          (flags "--manifest") (assoc :manifest manifest)
          unproved (assoc :unproved (mapv :fn unproved))
          regressed (assoc :regressed regressed))]))))

(defn run-pbt
  ([s dir] (run-pbt s dir {}))
  ([s dir opts]
   (let [chk (m/checked-library s dir)
         only (opts "--only")
         fns (if only
               (filter #(or (= (:name %) only) (str/starts-with? (:name %) only)) (:fns chk))
               (:fns chk))
         rs (mapv #(pbt/test-fn chk (:name %) {:trials 100 :solve-reach? true}) fns)]
     (doseq [{:keys [fn pass? tested reached total-reach smt-witnesses unreachable fail]} rs]
       (if pass?
         (out! (format "PASS    %-22s (%d tested, reach %d/%d%s)"
                       fn tested reached total-reach
                       (if (seq smt-witnesses) (str ", smt-solved " (count smt-witnesses)) "")))
         (out! (format "FAIL    %-22s %s" fn (pr-str fail))))
       (when (seq unreachable)
         (out! (format "  WARN  %-22s unreachable :reach indices %s" fn (pr-str unreachable)))))
     [(if (every? :pass? rs) 0 1)
      {:results (mapv #(select-keys % [:fn :pass? :tested :reached :total-reach :fail :unreachable]) rs)}])))

(defn run-quint [s dir]
  (let [chk (m/checked-library s dir)]
    (if (empty? (:machines chk))
      (do (out! "no defmachine in file") [1 {:machines []}])
      (let [rs (mapv (fn [mach]
                       (let [qr (q/run-quint chk {:machine mach :samples 1000 :steps 20})
                             sr (q/verify-machine-smt chk {:machine mach})
                             pr (q/test-machine-pbt chk {:machine mach :trials 100 :max-steps 20})]
                         (out! (format "MACHINE %-20s quint:%s smt-inductive:%s pbt:%s (%s)"
                                       (:name mach)
                                       (if (:ok? qr) "OK" (str "FAIL(" (name (:stage qr)) ")"))
                                       (if (:proved? sr) "PROVED" "FAIL")
                                       (if (:pass? pr) "PASS" "FAIL")
                                       (or (:qnt qr) "no .qnt")))
                         (when-not (:ok? qr) (out! (str (:err qr) " " (:out qr))))
                         (when-let [why (:reason sr)] (out! (str "  smt-inductive: " why)))
                         (cond-> {:name (:name mach) :quint-ok? (boolean (:ok? qr)) :smt-proved? (boolean (:proved? sr))
                                  :pbt-pass? (boolean (:pass? pr)) :qnt (:qnt qr)}
                           (not (:ok? qr)) (assoc :stage (:stage qr)))))
                     (:machines chk))]
        [(if (every? #(and (:quint-ok? %) (:smt-proved? %) (:pbt-pass? %)) rs) 0 1) {:machines rs}]))))

(defn run-map [file s dir opts flags]
  (let [chk (m/checked-library s dir)
        with-verify? (boolean (flags "--with-verify"))
        rs (when with-verify?
             (binding [smt/*cache?* (not (flags "--no-cache"))]
               (verify-results chk)))
        v (when rs (into {} (map (juxt :fn :status) rs)))
        facts-out (opts "--facts")
        emit-factd? (boolean (flags "--emit-facts"))
        want-cg? (boolean (or (flags "--codegen") facts-out emit-factd?))
        mode (or (opts "--mode") "fast")
        cg (when want-cg?
             (facts/collect-codegen-facts file chk
                                          {:mode mode
                                           :zig-cmd (zig-cmd)
                                           :stage-imports-fn stage-analysis-root}))
        l (ledger/ledger file chk v (when (:ok cg) (:fns cg)))
        doc (when (or facts-out emit-factd?)
              (facts/build-facts file chk {:mode mode :verify v :codegen cg}))
        _ (when facts-out (facts/write-facts-json! facts-out doc))
        pub (when emit-factd?
              (facts/publish-facts! doc {:sock (opts "--facts-sock")}))
        require-cg? (boolean (flags "--require-codegen"))
        exit-code (if (and require-cg? (not (:ok cg))) 1 0)]
    [exit-code (cond-> l
                 rs (assoc :manifest (smt/verdict-manifest chk rs))
                 want-cg? (assoc :mode mode :codegen (boolean (:ok cg)))
                 (and want-cg? (not (:ok cg))) (assoc :codegen-error (:error cg))
                 facts-out (assoc :facts-out facts-out)
                 pub (assoc :factd pub))]))

(defn pair-options
  "args as a map of flag to value when they are distinct pairs of allowed
  flags, else nil."
  [allowed args]
  (when (even? (count args))
    (let [pairs (partition 2 args)]
      (when (and (every? allowed (map first pairs))
                 (apply distinct? "" (map first pairs))
                 (every? (comp not str/blank? second) pairs))
        (into {} (map vec pairs))))))

(defn only-options [args]
  (pair-options #{"--only"} args))

(defn verify-options
  "verify's flags as a map (--rlimit parsed to a positive number), or nil."
  [args]
  (when-let [o (pair-options #{"--only" "--rlimit" "--manifest-out" "--expect-manifest"} args)]
    (if-let [r (o "--rlimit")]
      (when-let [n (parse-long r)] (when (pos? n) (assoc o "--rlimit" n)))
      o)))

(defn map-options
  "map's pair flags (--facts, --mode, --facts-sock), or nil."
  [args]
  (when-let [o (pair-options #{"--facts" "--mode" "--facts-sock"} args)]
    (when (or (not (contains? o "--mode")) (modes (o "--mode")))
      o)))

(defn emit-options
  "emit's pair flags (--facts, --mode, --facts-sock), or nil."
  [args]
  (when-let [o (pair-options #{"--facts" "--mode" "--facts-sock"} args)]
    (when (or (not (contains? o "--mode")) (modes (o "--mode")))
      o)))

(defn module-options
  "emit-module's flags (-o OUT, --rt/--shared-rt IMPORT, --facts, --mode, --facts-sock) as a map, or nil."
  [args]
  (when-let [o (pair-options #{"-o" "--rt" "--shared-rt" "--facts" "--mode" "--facts-sock"} args)]
    (when (and (not (and (contains? o "--rt") (contains? o "--shared-rt")))
               (or (not (contains? o "--mode")) (modes (o "--mode"))))
      (if-let [srt (o "--shared-rt")]
        (-> o (dissoc "--shared-rt") (assoc "--rt" srt))
        o))))

(defn swap-options
  [args]
  (when (even? (count args))
    (let [pairs (partition 2 args)]
      (when (and (every? #{"-o" "--mode" "--host" "--slot" "--socket" "--expect-hash" "--seq"} (map first pairs))
                 (apply distinct? "" (map first pairs)))
        (into {} (map vec pairs))))))

(defn args-ok?
  "Whether cmd takes the arguments after FILE (flags already removed)."
  [cmd more]
  (case cmd
    "build" (some? (options more))
    "emit" (some? (emit-options more))
    "emit-module" (some? (module-options more))
    "emit-quint" (or (empty? more) (and (= 2 (count more)) (= "-o" (first more))))
    "emit-glsl" (or (empty? more) (and (= 2 (count more)) (= "-o" (first more))))
    "emit-bridge" (or (empty? more) (and (= 2 (count more)) (= "-o" (first more))))
    "emit-dylib" (some? (swap-options more))
    ("swap" "watch") (some? (swap-options more))
    "verify" (some? (verify-options more))
    "pbt" (some? (only-options more))
    "map" (some? (map-options more))
    (empty? more)))

(defn command [cmd file s dir more flags]
  (case cmd
    "check" (do (m/checked s dir) (out! (str file ": ok")) [0 {:ok true}])
    "emit" (let [opts (emit-options more)
                 chk (m/checked s dir)
                 z (cond-> (e/emit-program chk) (flags "--fmt") fmt!)
                 extra (maybe-emit-facts! file chk opts flags {:default-mode (or (opts "--mode") "fast")})]
             (when-not *edn* (print z) (flush))
             [0 (merge {:zig z} extra)])
    "emit-module" (let [opts (module-options more)
                        chk (m/checked-module s dir)
                        proved-fns (when (flags "--proved-elide")
                                     (let [rs (binding [smt/*cache?* (not (flags "--no-cache"))]
                                                (smt/verify-program chk))
                                           mf (smt/verdict-manifest chk rs)]
                                       (:proved-unconditional mf)))
                        z (cond-> (e/emit-module chk (fs-name file)
                                                 (cond-> {}
                                                   (opts "--rt") (assoc :rt (opts "--rt"))
                                                   (flags "--proved-elide") (assoc :proved-fns proved-fns)))
                            (flags "--fmt") fmt!)
                        extra (maybe-emit-facts! file chk opts flags
                                                 {:proved-fns proved-fns
                                                  :default-mode (or (opts "--mode") "fast")})]
                    (if-let [o (opts "-o")]
                      (do (spit o z)
                          [0 (merge (cond-> {:out o} (flags "--proved-elide") (assoc :elided (vec (sort proved-fns))))
                                    extra)])
                      (do (when-not *edn* (print z) (flush))
                          [0 (merge {:zig z} extra)])))
    "emit-quint" (let [chk (m/checked-library s dir)
                       mach (first (:machines chk))]
                   (if-not mach
                     (do (out! "no defmachine in file") [1 {:error "no defmachine"}])
                     (let [qsrc (q/emit-quint chk mach)]
                       (if (= "-o" (first more))
                         (do (spit (second more) qsrc) [0 {:out (second more)}])
                         (do (when-not *edn* (print qsrc) (flush)) [0 {:quint qsrc}])))))
    "emit-glsl" (let [chk (m/checked-library s dir)
                      out-str (str/join "\n"
                                        (for [sh (:shaders chk)]
                                          (str "// === " (:name sh) " (" (name (:stage sh)) ", " (name (:target sh)) ") ===\n"
                                               (glsl/emit-shader chk sh))))]
                  (if (= "-o" (first more))
                    (do (spit (second more) out-str) [0 {:out (second more)}])
                    (do (when-not *edn* (print out-str) (flush)) [0 {:glsl out-str}])))
    "emit-bridge" (let [chk (m/checked-module s dir)
                        stub (sb/emit-clj-stub chk)]
                    (if (= "-o" (first more))
                      (do (spit (second more) stub) [0 {:out (second more)}])
                      (do (when-not *edn* (print stub) (flush)) [0 {:clj stub}])))
    "emit-dylib" (let [opts (swap-options more)
                       chk (m/checked-module s dir)
                       bseq (if-let [sq (opts "--seq")] (parse-long sq) 1)
                       z (cond-> (e/emit-dylib chk (fs-name file) {:build-seq bseq})
                           (flags "--fmt") fmt!)]
                   (if-let [o (opts "-o")]
                     (do (spit o z) [0 {:out o}])
                     (do (when-not *edn* (print z) (flush)) [0 {:zig z}])))
    "swap" (let [opts (swap-options more)
                 mode (modes (get opts "--mode" "safe"))
                 res (hs/build-dylib! file {:out (opts "-o")
                                            :mode mode
                                            :build-seq (if-let [sq (opts "--seq")] (parse-long sq) (System/currentTimeMillis))
                                            :expect-hash (opts "--expect-hash")
                                            :skip-verify? (boolean (flags "--skip-verify"))})]
             (if-not (:ok res)
               (do (out! (str "SWAP REJECTED (" (name (:stage res)) "): "
                              (or (:error res) (pr-str (select-keys res [:preflight :verify :zig-error])))))
                   [1 res])
               (let [ipc (when (opts "--host")
                           (hs/send-swap-ipc! {:host (opts "--host")
                                               :slot (or (opts "--slot") (:module res))
                                               :socket (opts "--socket")
                                               :so (:so res)}))]
                 (out! (format "SWAP OK  %s (schema %s, %.0f ms, unmapped:%s)"
                               (:so res) (:schema-hash res) (:ms res) (get-in res [:preflight :unmapped])))
                 [0 (cond-> res ipc (assoc :ipc ipc))])))
    "watch" (let [opts (swap-options more)]
              (hs/watch-and-swap! file {:out (opts "-o")
                                        :mode (modes (get opts "--mode" "safe"))
                                        :host (opts "--host")
                                        :slot (opts "--slot")
                                        :socket (opts "--socket")
                                        :expect-hash (opts "--expect-hash")
                                        :skip-verify? (boolean (flags "--skip-verify"))})
              [0 {:ok true}])
    "run" (let [r (m/interpret s dir)]
            (if (contains? r :value)
              (do (out! (str (:value r))) [0 {:value (str (:value r))}])
              (do (when-not *edn* (binding [*out* *err*] (println (str "malm trap: " (name (:trap r))))))
                  [70 {:trap (:trap r)}])))
    "verify" (run-verify s dir (verify-options more) flags)
    "pbt" (run-pbt s dir (only-options more))
    "quint" (run-quint s dir)
    "expand" (let [fs (m/expanded s)]
               (apply out! (map m/source-str fs))
               [0 {:forms (mapv m/source-str fs)}])
    "map" (run-map file s dir (map-options more) flags)
    "build" (build file s (options more) flags)))

(def flag-words #{"--edn" "--with-verify" "--fmt" "--skip-verify" "--manifest" "--no-cache" "--proved-elide" "--fail-on-unknown" "--codegen" "--emit-facts" "--require-codegen"})

(def commands #{"check" "emit" "run" "verify" "pbt" "quint" "emit-quint" "emit-glsl" "emit-bridge" "emit-dylib" "swap" "watch" "build" "emit-module" "expand" "map"})

(defn emit-rt
  "malm emit-rt [-o OUT]: the shared runtime emit-module --rt imports."
  [args]
  (cond (empty? args) (do (print e/rt-source) (flush) 0)
        (and (= 2 (count args)) (= "-o" (first args))) (do (spit (second args) e/rt-source) 0)
        :else (usage)))

(defn normalize-eq-flags
  "Expand --KEY=VAL pairs for flags that accept values."
  [args]
  (vec (mapcat (fn [a]
                 (if-let [[_ k v] (and (string? a) (re-matches #"(--(?:facts|facts-sock|mode|rlimit|unroll|slice-max|timeout-ms|dump-smt))=(.*)" a))]
                   [k v]
                   [a]))
               args)))

(defn split-includes
  "[dirs rest]: the -I DIR pairs of args and the other args; nil when a -I
  has no DIR."
  [args]
  (loop [as args dirs [] rest []]
    (cond (empty? as) [dirs rest]
          (= "-I" (first as)) (when (second as) (recur (drop 2 as) (conj dirs (second as)) rest))
          :else (recur (next as) dirs (conj rest (first as))))))

(defn equiv-options
  "Parse options after OLD.malm OLD_FN NEW.malm NEW_FN, or nil on invalid flags."
  [args]
  (let [pos-int (fn [s] (when-let [n (and (string? s) (parse-long s))] (when (pos? n) n)))]
    (loop [xs args opts {} seen #{}]
      (if-let [x (first xs)]
        (when-not (seen x)
          (case x
            "--mode"
            (when-let [v (second xs)]
              (when (#{"refine" "strict"} v)
                (recur (nnext xs) (assoc opts :mode (keyword v)) (conj seen x))))

            ("--rlimit" "--unroll" "--slice-max" "--timeout-ms")
            (when-let [n (pos-int (second xs))]
              (recur (nnext xs) (assoc opts (keyword (subs x 2)) n) (conj seen x)))

            "--allow-contract-drop"
            (recur (rest xs) (assoc opts :allow-contract-drop true) (conj seen x))

            "--edn"
            (recur (rest xs) (assoc opts :edn true) (conj seen x))

            "--emit-facts"
            (recur (rest xs) (assoc opts :emit-facts true) (conj seen x))

            "--dump-smt"
            (let [nxt (second xs)]
              (if (and (string? nxt) (not (str/blank? nxt)) (not (str/starts-with? nxt "--")))
                (recur (nnext xs) (assoc opts :dump-smt nxt) (conj seen x))
                (recur (rest xs) (assoc opts :dump-smt true) (conj seen x))))

            nil))
        opts))))

(defn run-equiv
  "malm equiv OLD.malm OLD_FN NEW.malm NEW_FN [opts]."
  [raw-args]
  (let [[includes args] (split-includes (normalize-eq-flags raw-args))]
    (if (or (nil? args) (< (count args) 4) (some str/blank? (take 4 args)))
      (usage)
      (let [[old-f old-fn new-f new-fn & opt-args] args]
        (if-let [opts (equiv-options opt-args)]
          (let [edn? (boolean (:edn opts))
                [code res]
                (binding [*edn* edn? c/*include-dirs* includes]
                  (cond
                    (not (fs/regular-file? old-f))
                    (do (when-not edn? (binding [*out* *err*] (println (str "file not found: " old-f))))
                        [2 {:status :error :unconditional? false :old-file old-f :new-file new-f
                            :reason (str "file not found: " old-f)}])

                    (not (fs/regular-file? new-f))
                    (do (when-not edn? (binding [*out* *err*] (println (str "file not found: " new-f))))
                        [2 {:status :error :unconditional? false :old-file old-f :new-file new-f
                            :reason (str "file not found: " new-f)}])

                    :else
                    (let [old-s (slurp old-f)
                          new-s (slurp new-f)]
                      (try
                        (let [r (-> (equiv/prove-equiv
                                     old-s old-fn new-s new-fn
                                     (assoc (dissoc opts :edn :emit-facts)
                                            :old-dir (file-dir old-f)
                                            :new-dir (file-dir new-f)))
                                    (assoc :old-file old-f :new-file new-f))]
                          (when (:emit-facts opts)
                            (facts/publish-equiv! r old-fn new-fn))
                          (when-not edn?
                            (println (equiv/format-human r))
                            (when (and (true? (:dump-smt opts)) (:smt r))
                              (print (:smt r))
                              (flush)))
                          [(equiv/exit-code r) r])
                        (catch clojure.lang.ExceptionInfo x
                          (if (:malm/error (ex-data x))
                            (let [[ef es] (if (= :new (:equiv/side (ex-data x))) [new-f new-s] [old-f old-s])]
                              (when-not edn? (binding [*out* *err*] (println (m/explain ef es x))))
                              [2 {:status :error :ok false :file ef :errors (m/errors ef es x)}])
                            (throw x)))))))]
            (when edn? (prn res))
            code)
          (usage))))))

(defn -main [& [cmd file & args0]]
  (cond
    (= cmd "emit-rt")
    (emit-rt (remove nil? (cons file args0)))

    (= cmd "equiv")
    (run-equiv (remove nil? (cons file args0)))

    :else
    (let [[includes args] (split-includes (normalize-eq-flags args0))
          flags (set (filter flag-words args))
          more (vec (remove flag-words args))
          edn? (or (= cmd "map") (contains? flags "--edn"))]
      (if-not (and file (commands cmd) args (args-ok? cmd more)
                   (= (count flags) (count (filter flag-words args)))
                   (or (not (flags "--with-verify")) (= cmd "map"))
                   (or (not (flags "--codegen")) (= cmd "map"))
                   (or (not (flags "--require-codegen")) (= cmd "map"))
                   (or (not (flags "--emit-facts")) (#{"map" "build" "emit" "emit-module"} cmd))
                   (or (not (flags "--fmt")) (#{"emit" "emit-module" "emit-dylib"} cmd))
                   (or (not (flags "--skip-verify")) (#{"swap" "watch"} cmd))
                   (or (not (flags "--manifest")) (= cmd "verify"))
                   (or (not (flags "--fail-on-unknown")) (= cmd "verify"))
                   (or (not (flags "--no-cache")) (#{"verify" "emit-module" "map"} cmd))
                   (or (not (flags "--proved-elide")) (= cmd "emit-module"))
                   (or (not= cmd "build") (modes (get (options more) "--mode" "safe"))))
        (usage)
        (let [s (slurp file)
              dir (file-dir file)
              [code res] (binding [*edn* edn? c/*include-dirs* includes]
                           (try
                             (command cmd file s dir more flags)
                             (catch clojure.lang.ExceptionInfo x
                               (if (:malm/error (ex-data x))
                                 (do (when-not edn? (binding [*out* *err*] (println (m/explain file s x))))
                                     [1 {:ok false :errors (m/errors file s x)}])
                                 (throw x)))))]
          (when edn? (prn (if (:file res) res (apply array-map :file file (mapcat identity res)))))
          code)))))
