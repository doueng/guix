(ns varv.outline-property-test
  "Property-based and boundary tests for varv.outline and varv.tools/outline:
  exact line-number extraction, decoy immunity (comments/strings/char literals),
  pagination completeness, and crash-free bounded output on adversarial text."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.outline :as outline]
            [varv.props :as props]
            [varv.tools :as tools]))

(def ^:private gen-ident
  (gen/let [head (gen/elements ["alpha" "beta" "gamma" "delta" "clock" "router" "scene" "buf" "item" "node"])
            suf (gen/choose 0 99)]
    (str head suf)))

(def ^:private gen-zig-case
  (gen/let [imp-count (gen/choose 0 3)
            imports (gen/vector (gen/elements ["std" "sys" "alloc" "sim_fs.zig" "types.zig"]) imp-count)
            struct-name (gen/elements ["Clock" "Router" "Scene" "Ring" "Frame"])
            fields (gen/vector (gen/tuple (gen/elements ["now" "len" "cap" "head" "flags" "ptr"])
                                          (gen/elements ["u64" "usize" "i32" "bool" "[]const u8"])) 1 5)
            method-count (gen/choose 1 3)
            multiline-method? gen/boolean
            comment-decoy? gen/boolean
            string-decoy? gen/boolean
            top-fn-count (gen/choose 1 3)
            test-count (gen/choose 0 3)]
    {:imports (vec (distinct imports))
     :struct-name struct-name
     :fields (vec (distinct (map first fields)))
     :field-pairs fields
     :method-count method-count
     :multiline-method? multiline-method?
     :comment-decoy? comment-decoy?
     :string-decoy? string-decoy?
     :top-fn-count top-fn-count
     :test-count test-count}))

(defn- build-zig-source
  [{:keys [imports struct-name field-pairs method-count multiline-method?
           comment-decoy? string-decoy? top-fn-count test-count]}]
  (let [lines (atom [])
        expected (atom [])
        emit! (fn [s] (swap! lines conj s) (count @lines))]
    (doseq [imp imports]
      (let [nm (str/replace imp #"\.zig$" "")]
        (emit! (str "const " nm " = @import(\"" imp "\");"))))
    (when comment-decoy?
      (emit! "// pub fn decoyCommentFn() void {")
      (emit! "// pub const DecoyStruct = struct { x: u32 };"))
    (let [s-line (emit! (str "pub const " struct-name " = struct {"))]
      (swap! expected conj {:line s-line :substr (str "pub const " struct-name " = struct")})
      (doseq [[fnm fty] field-pairs]
        (emit! (str "    " fnm ": " fty " = undefined,")))
      (doseq [m (range method-count)]
        (let [mn (str "method" m)]
          (if (and multiline-method? (zero? m))
            (let [ml (emit! (str "    pub fn " mn "("))]
              (emit! "        self: *const Self,")
              (emit! "        x: u32,")
              (emit! "    ) !u64 {")
              (when string-decoy?
                (emit! "        const msg = \"pub fn decoyStringFn() void { } // \"; _ = msg;"))
              (emit! "        return x;")
              (emit! "    }")
              (swap! expected conj {:line ml :substr (str "pub fn " mn "(")}))
            (let [ml (emit! (str "    pub fn " mn "(self: *Self) void {"))]
              (emit! "        _ = self;")
              (emit! "    }")
              (swap! expected conj {:line ml :substr (str "pub fn " mn "(self: *Self) void")})))))
      (emit! "};"))
    (doseq [k (range top-fn-count)]
      (let [fnm (str "topFn" k)
            fl (emit! (str "pub fn " fnm "(a: usize) usize {"))]
        (emit! "    return a + 1;")
        (emit! "}")
        (swap! expected conj {:line fl :substr (str "pub fn " fnm "(a: usize) usize")})))
    (doseq [t (range test-count)]
      (emit! (str "test \"case " t "\" {"))
      (emit! "    try std.testing.expect(true);")
      (emit! "}"))
    {:source (str (str/join "\n" @lines) "\n")
     :expected @expected}))

(deftest property-zig-outline-exact-lines-and-decoy-immunity
  (props/check "zig outline oracle" 120
               (prop/for-all [c gen-zig-case]
                 (let [{:keys [source expected]} (build-zig-source c)
                       {:keys [imports entries tests]} (outline/extract "sample.zig" source {:all false})
                       by-line (into {} (map (juxt :line :text) entries))
                       rendered-default (outline/render "sample.zig" source {:all false})
                       rendered-all (outline/render "sample.zig" source {:all true})
                       ;; Test pagination under tight char cap
                       paginated (loop [from 1 seen [] steps 0]
                                   (if (> steps 25)
                                     seen
                                     (let [chunk (outline/render "sample.zig" source {:from from :chars 360})
                                           nxt (some->> (re-find #"\{:from (\d+)\}" chunk) second parse-long)]
                                       (if nxt
                                         (recur nxt (conj seen chunk) (inc steps))
                                         (conj seen chunk)))))]
                   (props/reached! :has-imports (seq (:imports c)))
                   (props/reached! :has-multiline-sig (:multiline-method? c))
                   (props/reached! :has-comment-decoy (:comment-decoy? c))
                   (props/reached! :has-string-decoy (:string-decoy? c))
                   (props/reached! :has-tests (pos? (:test-count c)))
                   (props/reached! :paginated (> (count paginated) 1))
                   (and (= (count (:imports c)) (count imports))
                        (every? (fn [{:keys [line substr]}]
                                  (some-> (get by-line line) (str/includes? substr)))
                                expected)
                        (not (some #(str/includes? (:text %) "decoyCommentFn") entries))
                        (not (some #(str/includes? (:text %) "DecoyStruct") entries))
                        (not (some #(str/includes? (:text %) "decoyStringFn") entries))
                        (= (:test-count c) (count tests))
                        (if (pos? (:test-count c))
                          (and (str/includes? rendered-default "pass {:all true}")
                               (str/includes? rendered-all "test \"case 0\""))
                          true)
                        ;; Paginated chunks cover every expected declaration
                        (let [joined (str/join "\n" paginated)]
                          (every? #(str/includes? joined (:substr %)) expected)))))
               :fast 40
               :reach #{:has-imports :has-multiline-sig :has-comment-decoy :has-string-decoy :has-tests :paginated}))

(def ^:private gen-lisp-case
  (gen/let [kind (gen/elements [:malm :clojure])
            fn-count (gen/choose 1 4)
            with-contract? gen/boolean
            with-machine? gen/boolean
            multi-arity? gen/boolean
            semi-in-str? gen/boolean
            char-lit? gen/boolean
            comment-decoy? gen/boolean]
    {:kind kind :fn-count fn-count :with-contract? with-contract?
     :with-machine? with-machine? :multi-arity? multi-arity?
     :semi-in-str? semi-in-str? :char-lit? char-lit? :comment-decoy? comment-decoy?}))

(defn- build-malm-source
  [{:keys [fn-count with-contract? with-machine? comment-decoy?]}]
  (let [lines (atom [])
        expected (atom [])
        emit! (fn [s] (swap! lines conj s) (count @lines))]
    (emit! "(use \"limits.malm\" :as lim)")
    (when comment-decoy?
      (emit! ";; (defn ^void decoy-malm-fn [] false)"))
    (let [sl (emit! "(defstruct State [^u32 n ^bool ok]")]
      (emit! (if with-contract? "  {:invariant [(<= n 64u32)]})" "  {})"))
      (swap! expected conj {:line sl :substr "defstruct State"}))
    (doseq [k (range fn-count)]
      (let [nm (str "step-" k)
            fl (emit! (str "(defn ^:total ^u32 " nm " [^(&mut State) s ^u32 v]"))]
        (when (and with-contract? (zero? k))
          (emit! "  {:requires [(< v 10u32)] :ensures {:bounded (<= % 64u32)}}"))
        (emit! "  (+ (. s :n) v))")
        (swap! expected conj {:line fl :substr (str "defn ^:total ^u32 " nm)})))
    (when with-machine?
      (let [ml (emit! "(defmachine MyMachine")]
        (emit! "  {:state State :init s-init :invariant s-inv :actions {:tick step-0}})")
        (swap! expected conj {:line ml :substr "defmachine MyMachine"})))
    {:source (str (str/join "\n" @lines) "\n") :expected @expected}))

(defn- build-clj-source
  [{:keys [fn-count multi-arity? semi-in-str? char-lit? comment-decoy?]}]
  (let [lines (atom [])
        expected (atom [])
        emit! (fn [s] (swap! lines conj s) (count @lines))]
    (let [nl (emit! "(ns demo.core")]
      (emit! "  (:require [clojure.string :as str]))")
      (swap! expected conj {:line nl :substr "ns demo.core"}))
    (when comment-decoy?
      (emit! ";; (defn decoy-clj-fn [x] x)"))
    (doseq [k (range fn-count)]
      (let [nm (str "fn-" k)]
        (if (and multi-arity? (zero? k))
          (let [fl (emit! (str "(defn " nm))]
            (emit! "  \"Docstring with (fake) parens.\"")
            (emit! (if semi-in-str? "  ([x] (str x \";\"))" "  ([x] x)"))
            (emit! (if char-lit? "  ([x y] [\\( \\) \\\" \\; x y]))" "  ([x y] [x y]))"))
            (swap! expected conj {:line fl :substr (str "defn " nm " [x] [x y]")}))
          (let [fl (emit! (str "(defn- " nm " [a b]"))]
            (when semi-in-str?
              (emit! "  (let [sep \";\"] (str a sep b))"))
            (emit! "  (+ a b))")
            (swap! expected conj {:line fl :substr (str "defn- " nm " [a b]")})))))
    (emit! "(deftest smoke-test (is (= 1 1)))")
    {:source (str (str/join "\n" @lines) "\n") :expected @expected}))

(deftest property-malm-and-clojure-outlines-preserve-lines-contracts-and-escape-safety
  (props/check "malm and clojure outline oracle" 120
               (prop/for-all [c gen-lisp-case]
                 (if (= :malm (:kind c))
                   (let [{:keys [source expected]} (build-malm-source c)
                         {:keys [imports entries]} (outline/extract "core.malm" source {})
                         by-line (into {} (map (juxt :line :text) entries))
                         rendered (outline/render "core.malm" source {})]
                     (props/reached! :malm-contracts (:with-contract? c))
                     (props/reached! :malm-machine (:with-machine? c))
                     (props/reached! :comment-decoy (:comment-decoy? c))
                     (and (= ["lim=limits.malm"] imports)
                          (every? (fn [{:keys [line substr]}]
                                    (some-> (get by-line line) (str/includes? substr)))
                                  expected)
                          (if (:with-contract? c)
                            (and (str/includes? rendered ":invariant")
                                 (str/includes? rendered ":requires")
                                 (str/includes? rendered ":ensures"))
                            true)
                          (not (str/includes? rendered "decoy-malm-fn"))))
                   (let [{:keys [source expected]} (build-clj-source c)
                         {:keys [imports entries tests]} (outline/extract "core.clj" source {:all false})
                         by-line (into {} (map (juxt :line :text) entries))
                         rendered (outline/render "core.clj" source {:all false})]
                     (props/reached! :clj-multi-arity (:multi-arity? c))
                     (props/reached! :clj-char-literals (:char-lit? c))
                     (props/reached! :semicolon-in-string (:semi-in-str? c))
                     (props/reached! :comment-decoy (:comment-decoy? c))
                     (and (= ["str=clojure.string"] imports)
                          (every? (fn [{:keys [line substr]}]
                                    (some-> (get by-line line) (str/includes? substr)))
                                  expected)
                          (= 1 (count tests))
                          (not (str/includes? rendered "decoy-clj-fn"))))))
               :fast 40
               :reach #{:malm-contracts :malm-machine :clj-multi-arity :clj-char-literals :semicolon-in-string :comment-decoy}))

(def ^:private gen-adversarial
  (gen/let [ext (gen/elements [".zig" ".malm" ".clj" ".scm" ".py" ".md" ".txt"])
            chunks (gen/frequency
                    [[1 (gen/return [])]
                     [5 (gen/vector
                         (gen/elements ["(" ")" "[" "]" "{" "}" "\"" "'" "\\" ";" "//" "\\\\" "\n"
                                        "pub fn f(" "const S = struct {" "(defn ^:total a [" ";; comment\n"
                                        "(ns x" "# heading\n" "def f():\n" "xyz" " "])
                         0 80)]])
            cap (gen/elements [200 500 3800])]
    {:path (str "fuzz" ext) :text (str/join chunks) :cap cap}))

(deftest property-outline-never-throws-and-stays-bounded-on-adversarial-input
  (props/check "outline adversarial safety" 150
               (prop/for-all [{:keys [path text cap]} gen-adversarial]
                 (let [out (outline/render path text {:chars cap})]
                   (props/reached! :empty-input (str/blank? text))
                   (props/reached! :zig-fuzz (str/ends-with? path ".zig"))
                   (props/reached! :lisp-fuzz (or (str/ends-with? path ".clj") (str/ends-with? path ".malm")))
                   (and (string? out)
                        (<= (count out) (+ cap 320)))))
               :fast 50
               :reach #{:empty-input :zig-fuzz :lisp-fuzz}))

(deftest outline-tool-real-boundary-integration
  (let [dir (fs/create-temp-dir {:prefix "varv-outline-test-"})]
    (try
      (let [zig-f (str (fs/path dir "demo.zig"))
            bin-f (str (fs/path dir "blob.png"))]
        (spit zig-f "\ufeffconst std = @import(\"std\");\npub fn add(a: i32, b: i32) i32 {\n    return a + b;\n}\n")
        (spit bin-f "not-text")
        (testing "strips UTF-8 BOM and prints outline"
          (let [out (with-out-str (tools/outline zig-f))]
            (is (str/includes? out "imports: std"))
            (is (str/includes? out "2: pub fn add(a: i32, b: i32) i32"))))
        (testing "rejects binary files and suggests nearby missing paths"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot read binary file"
                                (with-out-str (tools/outline bin-f))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Did you mean .*demo\.zig"
                                (with-out-str (tools/outline (str (fs/path dir "dem.zig"))))))))
      (finally (fs/delete-tree dir)))))
