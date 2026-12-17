(ns pbt.mut-property-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [pbt.cover :as cover]
            [pbt.guard :as guard]
            [pbt.mut :as mut]))

(def ^:private seen (atom #{}))

(defn- reached! [label cond] (when cond (swap! seen conj label)) true)

(defn- check
  [name trials property & {:keys [reach]}]
  (reset! seen #{})
  (let [replay (some-> (System/getenv "PROP_SEED") parse-long)
        r (tc/quick-check (* trials (if (= "full" (System/getenv "PROPS")) 20 1)) property :seed (or replay (System/currentTimeMillis)))
        missing (when (and (:pass? r) (not replay)) (remove @seen reach))]
    (is (:pass? r) (str name " failed with seed " (:seed r) " after " (:num-tests r) " trials.\n"
                        "Smallest input: " (pr-str (get-in r [:shrunk :smallest])) "\n"
                        "Replay: PROP_SEED=" (:seed r) " snabb test"))
    (is (empty? missing) (str name " never reached " (pr-str (vec missing))))))

(def ^:private clj-piece
  (gen/one-of [(gen/fmap (fn [s] [:code s]) (gen/elements ["(< a b)" "(when x " "(inc n)" " 0 " " 9999 " " 10000 " "(and p q)" "\n" " true" "(= 1 2)"
                                                           "(= c \\\") " "\\; " "(str \\a)"]))
               (gen/fmap (fn [s] [:string (str "\"" s "\"")]) (gen/elements ["(< x" "a \\\" (inc n)" "10" "(when " ""
                                                                              "\\\\" "\\\\\\\" (< a" "x\\\\"]))
               (gen/fmap (fn [s] [:string (str "\"" s "\"")]) (gen/elements ["line\n(< 1 2)\nmore" "doc\n  (and a b) 10\n"]))
               (gen/fmap (fn [s] [:comment (str "; " s "\n")]) (gen/elements ["(< a b)" "10 (inc x)" "\""]))]))

(def ^:private zig-piece
  (gen/one-of [(gen/fmap (fn [s] [:code s]) (gen/elements ["a < b; " "x == y; " "n += 1; " "0; " "9999; " "10000; " "true; "
                                                           "c == '\"' and a < b; " "c == '\\'' and x > 0; " "\n"]))
               (gen/fmap (fn [s] [:string (str "\"" s "\"")]) (gen/elements ["a < b" "\\\\" "a \\\" b < c" "10" ""]))
               (gen/fmap (fn [s] [:comment (str "\\\\ " s "\n")]) (gen/elements ["a < b \"unclosed" "10 x == y" "true"]))
               (gen/fmap (fn [s] [:comment (str "// " s "\n")]) (gen/elements ["a < b" "10 x == y" "\""]))]))

(def ^:private gen-lang-pieces
  (gen/one-of [(gen/tuple (gen/return :clojure) (gen/vector clj-piece 0 12))
               (gen/tuple (gen/return :zig) (gen/vector zig-piece 0 12))]))

(defn- render [pieces]
  (reduce (fn [[text mask kinds] [kind s]]
            [(str text s) (into mask (repeat (count s) (= kind :code))) (into kinds (repeat (count s) kind))])
          ["" [] []] pieces))

(deftest property-code-lines-are-the-lines-that-start-outside-a-string
  (check "code lines" 300
         (prop/for-all [[lang pieces] gen-lang-pieces]
           (let [[text _ kinds] (render pieces)
                 starts (cons 0 (keep-indexed (fn [i c] (when (= c \newline) (inc i))) text))
                 expected (set (for [[n s] (map-indexed vector starts)
                                     :when (and (< s (count text)) (or (zero? s) (not= :string (nth kinds (dec s)))))]
                                 (inc n)))]
             (reached! :clojure (= lang :clojure))
             (reached! :zig (= lang :zig))
             (reached! :zig-line-string-quote (and (= lang :zig) (re-find #"\\\\[^\n]*\"" text)))
             (reached! :multiline-str (some #(and (= :string (first %)) (str/includes? (second %) "\n")) pieces))
             (= expected (set (filter #(< (nth (vec starts) (dec %) (count text)) (count text)) (mut/code-lines lang text))))))
         :reach #{:clojure :zig :zig-line-string-quote :multiline-str}))

(deftest property-mutants-land-only-in-code
  (check "mutants in code only" 300
         (prop/for-all [[lang pieces] gen-lang-pieces]
           (let [[text mask] (render pieces)
                 code (mut/code-lines lang text)
                 lines (str/split-lines text)
                 starts (reductions + 0 (map #(inc (count %)) lines))]
             (reached! :clojure (= lang :clojure))
             (reached! :zig (= lang :zig))
             (reached! :escaped-backslash-then-string (re-find #"\\\\\"[^\n]*\"" text))
             (reached! :zig-char-quote (and (= lang :zig) (str/includes? text "'\"'")))
             (reached! :string-over-lines (some #(and (= :string (first %)) (str/includes? (second %) "\n")) pieces))
             (reached! :boundary-int (re-find #"(?<![\w.$-])(0|9999)(?![\w.])" text))
             (every? true?
                     (for [[i line] (map-indexed vector lines)
                           :when (code (inc i))
                           m (mut/line-mutants lang line)
                           :let [off (+ (nth starts i) (:col m))]]
                       (every? #(get mask % false) (range off (+ off (count (str/trim (:from m))))))))))
         :reach #{:clojure :zig :escaped-backslash-then-string :zig-char-quote :string-over-lines :boundary-int}))

(deftest property-a-mutant-and-its-inverse-give-back-the-text
  (check "mutant round trip" 300
         (prop/for-all [[lang pieces] (gen/one-of [(gen/tuple (gen/return :clojure) (gen/vector clj-piece 1 12))
                                                   (gen/tuple (gen/return :zig) (gen/vector zig-piece 1 12))])
                        k gen/nat
                        drop-line? gen/boolean]
           (let [[text] (render pieces)
                 text (str text "\n")
                 lines (str/split-lines text)
                 ms (for [[i l] (map-indexed vector lines) m (mut/line-mutants lang l)] (assoc m :line (inc i)))]
             (reached! :clojure (= lang :clojure))
             (reached! :zig (= lang :zig))
             (reached! :stale-rejected (nil? (mut/apply-mutant text {:line 1 :col 0 :from "__NO_MATCH__" :to "x"})))
             (reached! :neg-col-rejected (nil? (mut/apply-mutant text {:line 1 :col -1 :from "a" :to "b"})))
             (or (empty? ms)
                 (let [m (nth ms (mod k (count ms)))
                       m (if drop-line? (dissoc m :line :col) m)
                       mutated (mut/apply-mutant text m)]
                   (reached! :no-line drop-line?)
                   (reached! :with-line (not drop-line?))
                   (and (some? mutated)
                        (not= text mutated)
                        (if drop-line?
                          (or (= text (mut/apply-mutant mutated (assoc m :from (:to m) :to (:from m))))
                              ;; if :to already appeared earlier in text, first-match inverse replaces that earlier occurrence
                              (str/includes? (subs text 0 (str/index-of text (:from m))) (:to m)))
                          (= text (mut/apply-mutant mutated (assoc m :from (:to m) :to (:from m))))))))))
         :reach #{:clojure :zig :no-line :with-line :stale-rejected :neg-col-rejected}))

(deftest property-added-lines-point-at-the-lines-the-diff-adds
  (let [dir (fs/create-temp-dir)]
    (try
      (check "added lines" 60
             (prop/for-all [old (gen/vector (gen/elements ["a" "b" "c" "(< x 1)" "" "d" "-- h" "++ i"]) 0 15)
                            new (gen/vector (gen/elements ["a" "b" "c" "(< x 1)" "" "e" "+f" "-g" "++ i" "-- h" "\\ j"]) 0 15)
                            old2 (gen/vector (gen/elements ["p" "q" "r"]) 0 6)
                            new2 (gen/vector (gen/elements ["p" "s" "t"]) 0 6)
                            old-nl gen/boolean
                            new-nl gen/boolean
                            include-del? gen/boolean]
               (let [a (str (fs/path dir "a")) b (str (fs/path dir "b"))
                     a2 (str (fs/path dir "a2")) b2 (str (fs/path dir "b2"))
                     text (fn [lines nl?] (str (str/join "\n" lines) (when (and nl? (seq lines)) "\n")))]
                 (spit a (text old old-nl))
                 (spit b (text new new-nl))
                 (spit a2 (text old2 true))
                 (spit b2 (text new2 true))
                 (let [d1 (:out (p/shell {:out :string :continue true} "diff" "-u" "--label" "a/x.clj" "--label" "b/x.clj" a b))
                       d2 (:out (p/shell {:out :string :continue true} "diff" "-u" "--label" "a/y.clj" "--label" "b/y.clj" a2 b2))
                       del (if include-del? "diff --git a/gone.clj b/gone.clj\n--- a/gone.clj\n+++ /dev/null\n@@ -1 +0,0 @@\n-old\n" "")
                       d (str d1 d2 del)
                       plus1 (for [l (drop 2 (str/split-lines d1)) :when (str/starts-with? l "+")] (subs l 1))
                       plus2 (for [l (drop 2 (str/split-lines d2)) :when (str/starts-with? l "+")] (subs l 1))
                       added (mut/added-lines d)
                       lines1 (get added "x.clj" [])
                       lines2 (get added "y.clj" [])]
                   (reached! :no-newline-marker (str/includes? d "\\ No newline"))
                   (reached! :content-like-a-header (re-find #"(?m)^\+\+\+ i|^--- h" d))
                   (reached! :multi-file (and (seq lines1) (seq lines2)))
                   (reached! :deleted-file include-del?)
                   (and (= plus1 (map #(nth new (dec %)) lines1))
                        (= plus2 (map #(nth new2 (dec %)) lines2))
                        (not (contains? added "/dev/null"))
                        (not (contains? added "gone.clj"))))))
             :reach #{:no-newline-marker :content-like-a-header :multi-file :deleted-file})
      (finally (fs/delete-tree dir)))))

(deftest property-options-parse-back-to-what-was-given
  (check "options" 200
         (prop/for-all [opts (gen/map (gen/elements [:root :rev :cmd :mutants :budget :out :files]) gen/string-alphanumeric)
                        words (gen/vector (gen/fmap #(str "w" %) gen/string-alphanumeric) 0 4)
                        interleave? gen/boolean]
           (let [opt-pairs (mapv (fn [[k v]] [(str "--" (name k)) v]) opts)
                 word-items (mapv vector words)
                 args (if interleave?
                        (let [n (max (count opt-pairs) (count word-items))]
                          (mapcat (fn [i] (concat (get word-items i) (get opt-pairs i))) (range n)))
                        (concat words (apply concat opt-pairs)))]
             (reached! :interleaved (and interleave? (seq opts) (seq words)))
             (reached! :words-only (and (empty? opts) (seq words)))
             (reached! :opts-only (and (seq opts) (empty? words)))
             (= (cond-> opts (seq words) (assoc :args (vec words))) (mut/parse-opts args))))
         :reach #{:interleaved :words-only :opts-only}))

(deftest property-a-sample-is-a-reproducible-spread-subset
  (check "sample" 300
         (prop/for-all [ms (gen/vector-distinct
                            (gen/fmap (fn [[f l c op]] {:file f :line l :col c :op op})
                                      (gen/tuple (gen/elements ["a.clj" "b.clj" "c.zig"])
                                                 (gen/choose 1 6) (gen/choose 0 5)
                                                 (gen/elements ["< -> <=" "inc -> dec" "1->2"]))))
                        n (gen/choose 0 20)
                        seed gen/nat]
           (let [s (mut/sample ms n seed)
                 buckets (count (distinct (map (juxt :file :line) ms)))]
             (reached! :multi-file (> (count (distinct (map :file ms))) 1))
             (reached! :truncated (< n (count ms)))
             (reached! :empty (empty? s))
             (and (= (count s) (min n (count ms)))
                  (every? (set ms) s)
                  (= (count s) (count (distinct s)))
                  (= s (mut/sample ms n seed))
                  (= (min n buckets) (count (distinct (map (juxt :file :line) (take (min n buckets) s))))))))
         :reach #{:multi-file :truncated :empty}))

(deftest property-the-ratchet-follows-the-plan
  (check "ratchet" 300
         (prop/for-all [t (gen/choose 0 100)
                        scores (gen/vector (gen/one-of [(gen/choose 0 100) (gen/return nil)]) 0 14)]
           (let [non-nil (remove nil? scores)
                 last7 (take-last 7 non-nil)
                 median (when (= 7 (count last7)) (nth (sort last7) 3))
                 expected (if (and median (>= (- median t) 5)) (max t (- median 2)) t)]
             (reached! :has-nil (some nil? scores))
             (reached! :raised (> expected t))
             (reached! :held (= expected t))
             (reached! :too-few (< (count last7) 7))
             (= (/ expected 100.0) (mut/ratchet (/ t 100.0) (map #(when % (/ % 100.0)) scores)))))
         :reach #{:has-nil :raised :held :too-few}))

(deftest property-local-diff-strips-only-headers
  (check "local-diff" 200
         (prop/for-all [prefix (gen/elements ["sub" "a/b" "desktop/build/pbt"])
                        fname (gen/elements ["src/x.clj" "src/y.zig"])
                        body-a (gen/elements ["a/sub/keep" "b/sub/keep" "plain" "a/a/b/keep" "b/desktop/build/pbt/keep"])]
           (let [d (str "diff --git a/" prefix "/" fname " b/" prefix "/" fname "\n"
                        "--- a/" prefix "/" fname "\n"
                        "+++ b/" prefix "/" fname "\n"
                        "@@ -1 +1 @@\n"
                        "-" body-a "\n"
                        "+" body-a "\n")
                 out (mut/local-diff d prefix)]
             (reached! :body-has-prefix (str/includes? body-a prefix))
             (and (str/includes? out (str "diff --git a/" fname " b/" fname))
                  (str/includes? out (str "--- a/" fname))
                  (str/includes? out (str "+++ b/" fname))
                  (str/includes? out (str "-" body-a))
                  (str/includes? out (str "+" body-a)))))
         :reach #{:body-has-prefix}))

(deftest property-cover-instr-preserves-evaluation-of-boolean-and-branch-forms
  (check "cover instr" 200
         (prop/for-all [xs (gen/vector (gen/elements [true false nil 0 1 :ok]) 0 4)
                        op (gen/elements ['and 'or])]
           (let [ctx {:ns 'pbt.mut-property-test :n (atom 0)}
                 form (apply list op xs)]
             (reached! :zero-arg (empty? xs))
             (reached! :and (= op 'and))
             (reached! :or (= op 'or))
             (= (eval form) (eval (cover/instr ctx form)))))
         :reach #{:zero-arg :and :or}))

(deftest property-guard-catches-forbidden-requires-in-any-form
  (let [dir (fs/create-temp-dir {:prefix "guard-pbt-"})]
    (try
      (check "guard" 60
             (prop/for-all [leading-comment? gen/boolean
                            prefix-list? gen/boolean
                            bad-gen? gen/boolean
                            bad-prop? gen/boolean]
               (let [gf (str dir "/gen.clj")
                     pf (str dir "/prop.clj")
                     hdr (if leading-comment? "(comment \"ignored\")\n" "")]
                 (spit gf (str hdr "(ns g (:require "
                               (if bad-gen?
                                 (if prefix-list? "[clojure [test :as t]]" "[clojure.test :as t]")
                                 "[clojure.test.check.generators :as gen]")
                               "))\n"))
                 (spit pf (str hdr "(ns p (:require "
                               (if bad-prop?
                                 (if prefix-list? "[clojure.test.check [generators :as gen] [properties :as prop]]"
                                     "[clojure.test.check.generators :as gen]")
                                 "[clojure.test.check.properties :as prop]")
                               "))\n"))
                 (let [probs (vec (guard/separation-problems {:s {:generators [gf] :properties [pf]}}))]
                   (reached! :both-clean (and (not bad-gen?) (not bad-prop?)))
                   (reached! :prefix-caught (and prefix-list? (or bad-gen? bad-prop?)))
                   (reached! :comment-caught (and leading-comment? (or bad-gen? bad-prop?)))
                   (and (= bad-gen? (boolean (some #(str/includes? % "gen.clj requires clojure.test") probs)))
                        (= bad-prop? (boolean (some #(str/includes? % "prop.clj requires clojure.test.check.generators") probs)))))))
             :reach #{:both-clean :prefix-caught :comment-caught})
      (finally (fs/delete-tree dir)))))

(deftest a-five-point-gap-raises-the-threshold
  (is (= 0.13 (mut/ratchet 0.10 [0 0.15 0 0.15 0.15 0 0.15]))))

(deftest a-zig-line-string-is-not-code
  (is (empty? (mut/line-mutants :zig "    \\\\ if (a < b) return 1;")))
  (is (= [" < "] (map :from (filter #(= " < " (:from %)) (mut/line-mutants :zig "x < y, \\\\ a < b")))))
  (is (= #{1 2 3} (mut/code-lines :zig "const s =\n    \\\\hello \"unclosed\n;"))
      "Zig line string containing quote does not corrupt code-lines")
  (is (some #(= " < " (:from %)) (mut/line-mutants :zig "const s = \"\\\\\"; if (a < b) {}"))
      "Zig string containing escaped backslash does not hide trailing code")
  (is (some #(= " < " (:from %)) (mut/line-mutants :zig "if (c == '\"' and a < b) {}"))
      "Zig char literal quote does not corrupt in-string?")
  (is (nil? (mut/apply-mutant "abc\n" {:line 1 :col -1 :from "a" :to "b"}))
      "negative :col returns nil instead of throwing")
  (let [d "diff --git a/sub/f.clj b/sub/f.clj\n--- a/sub/f.clj\n+++ b/sub/f.clj\n@@ -1 +1 @@\n-const x = \"a/sub/keep\";\n+const y = \"b/sub/keep\";\n"
        out (mut/local-diff d "sub")]
    (is (str/includes? out "+++ b/f.clj"))
    (is (str/includes? out "\"a/sub/keep\"") "hunk body is not rewritten by local-diff")
    (is (str/includes? out "\"b/sub/keep\"") "hunk body is not rewritten by local-diff")))

(deftest a-gate-file-that-sets-only-part-of-land-keeps-the-other-defaults
  (let [dir (str (fs/create-temp-dir))]
    (try (fs/create-dirs (fs/path dir "pbt"))
         (spit (str dir "/pbt/gate.edn") "{:cmd \"true\" :land {:mutants 3}}")
         (is (= {:mutants 3 :budget 90 :min-kill 0.6 :seed 1} (:land (mut/config dir))))
         (finally (fs/delete-tree dir)))))

(deftest an-integer-moves-by-one-each-way-but-never-below-zero
  (is (= #{"1->2" "1->0" "0->1"} (set (map :op (mut/line-mutants :clojure "(f 1 0)"))))))

(deftest score-counts-a-timeout-as-killed-and-skips-what-did-not-run
  (is (= {:run 3 :killed 2 :survived 1 :stale 1 :not-run 1 :kill-rate 0.667}
         (mut/score (map #(hash-map :status %) [:killed :timeout :survived :stale :not-run]))))
  (is (nil? (:kill-rate (mut/score [{:status :stale}]))))
  (is (= {:run 1 :killed 1 :survived 0 :stale 0 :not-run 0 :kill-rate 1.0} (mut/score [{:status :killed}]))))

(defn- tiny-repo!
  []
  (let [dir (str (fs/create-temp-dir {:prefix "mut-e2e-"}))
        run (fn [& args] (apply p/shell {:dir dir :out :string :err :string} args))]
    (fs/create-dirs (fs/path dir "src")) (fs/create-dirs (fs/path dir "test")) (fs/create-dirs (fs/path dir "pbt"))
    (spit (str dir "/src/clamp.clj") "(ns clamp)\n\n(defn clamp [lo hi x]\n  (cond (< x lo) lo\n        (> x hi) hi\n        :else x))\n")
    (spit (str dir "/test/clamp_test.clj")
          (str "(ns clamp-test (:require [clamp] [clojure.test :refer [deftest is]]))\n"
               "(deftest property-clamp-stays-in-range-and-keeps-inner-values\n"
               "  (doseq [lo (range -3 3) hi (range lo 4) x (range -5 6)]\n"
               "    (let [y (clamp/clamp lo hi x)] (is (<= lo y hi)) (when (<= lo x hi) (is (= x y))))))\n"))
    (spit (str dir "/pbt/gate.edn")
          (pr-str {:cmd (str "snabb -cp src:test " (fs/absolutize "run-tests.bb") " {tests}")
                   :tests "test/*_test.clj" :land {:mutants 10 :budget 120 :min-kill 1.0 :seed 1}}))
    (spit (str dir "/pbt/zoo.edn") (pr-str [{:id "below-lo" :file "src/clamp.clj" :from "(< x lo) lo" :to "(< x lo) (dec lo)" :why "a value below the range leaves it"}]))
    (run "jj" "git" "init" "--quiet")
    (run "jj" "commit" "-m" "base")
    dir))

(deftest the-gate-on-a-tiny-repo-judges-diff-mutants-zoo-and-new-modules
  (let [dir (tiny-repo!)
        gate #(with-out-str (is (empty? (mut/gate dir {})) %))]
    (try
      (spit (str dir "/src/clamp.clj") (str/replace (slurp (str dir "/src/clamp.clj")) ":else x" ":else (+ x 0)"))
      (spit (str dir "/test/clamp_test.clj") (str (slurp (str dir "/test/clamp_test.clj")) "(def limit (< 1 2))\n"))
      (spit (str dir "/notes.txt") "(< 1 2)\n")
      (let [out (gate "a covered change passes at a kill rate equal to the threshold")]
        (is (str/includes? out "diff mutants: 1 of 1 mutants killed (100%)") out))
      (let [r (mut/diff-run dir (mut/config dir) {})]
        (is (seq r) "the changed line has mutants")
        (is (every? #(= "src/clamp.clj" (:file %)) r))
        (is (every? #(= 6 (:line %)) r) "only the added line is mutated"))
      (spit (str dir "/src/extra.clj") "(ns extra)\n(defn f [x] (inc x))\n")
      (spit (str dir "/test/other_test.clj") "(ns other-test)\n")
      (let [problems (mut/gate dir {})]
        (is (some #(str/includes? % "src/extra.clj is new") problems) "a new module without a test fails")
        (is (not-any? #(str/includes? % "other_test") problems) "a new test file is no module")
        (is (some #(str/includes? % "diff kill rate 50% is below 100%") problems) "a survivor below the threshold fails"))
      (let [r (p/shell {:out :string :err :out :continue true} "snabb" "-cp" "src" "-m" "pbt.mut" "gate" "--root" dir)]
        (is (= 1 (:exit r)) "the command exits 1 on a failing gate")
        (is (str/includes? (:out r) "survived src/extra.clj:2") "a survivor prints with its file and line"))
      (fs/delete (str dir "/src/extra.clj"))
      (fs/delete (str dir "/test/other_test.clj"))
      (spit (str dir "/pbt/zoo.edn") (pr-str [{:id "gone" :file "src/clamp.clj" :from "(no such code)" :to "x"}]))
      (is (some #(re-find #"zoo gone stale: update its :from" %) (mut/gate dir {})) "a stale zoo entry fails")
      (spit (str dir "/pbt/zoo.edn") (pr-str [{:id "weak" :file "src/clamp.clj" :from "(< x lo) lo" :to "(<= x lo) lo"}]))
      (is (some #(re-find #"zoo weak survived" %) (mut/gate dir {})) "a zoo entry the tests miss fails")
      (let [out (str (fs/path dir "zoo-out.edn"))
            r (p/shell {:out :string :err :out :continue true} "snabb" "-cp" "src" "-m" "pbt.mut" "zoo" "--root" dir "--out" out)]
        (is (= 1 (:exit r)) "mut zoo exits 1 when a bug survives")
        (is (= [["weak" :survived]] (map (juxt :id :status) (clojure.edn/read-string (slurp out)))) "--out writes the results as EDN"))
      (let [empty-dir (str (fs/create-temp-dir))
            r (p/shell {:out :string :err :out :continue true} "snabb" "-cp" "src" "-m" "pbt.mut" "diff" "--root" empty-dir)]
        (is (= 2 (:exit r)) "without a command to run, mut exits 2")
        (is (str/includes? (:out r) "no :cmd"))
        (fs/delete-tree empty-dir))
      (finally (fs/delete-tree dir)))))
