(ns pbt.mut-property-test
  "Properties of mut, the mutation tool every repo's land gate runs
  (docs/pbt-guide.html). Replay a failure with PROP_SEED."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [pbt.mut :as mut]))

(def ^:private seen (atom #{}))

(defn- reached! [label cond] (when cond (swap! seen conj label)) true)

(defn- check
  "Run PROPERTY for TRIALS (20x under PROPS=full) and assert it passed and,
  unless a seed is replayed, that it reached every label of REACH."
  [name trials property & {:keys [reach]}]
  (reset! seen #{})
  (let [replay (some-> (System/getenv "PROP_SEED") parse-long)
        r (tc/quick-check (* trials (if (= "full" (System/getenv "PROPS")) 20 1)) property :seed (or replay (System/currentTimeMillis)))
        missing (when (and (:pass? r) (not replay)) (remove @seen reach))]
    (is (:pass? r) (str name " failed with seed " (:seed r) " after " (:num-tests r) " trials.\n"
                        "Smallest input: " (pr-str (get-in r [:shrunk :smallest])) "\n"
                        "Replay: PROP_SEED=" (:seed r) " snabb test"))
    (is (empty? missing) (str name " never reached " (pr-str (vec missing))))))

;; Code pieces: plain code, a one-line string, a string spanning lines, a
;; comment, each tagged with whether a mutant may land in it.
(def ^:private piece
  (gen/one-of [(gen/fmap (fn [s] [:code s]) (gen/elements ["(< a b)" "(when x " "(inc n)" " 10 " "(and p q)" "\n" " true" "(= 1 2)"
                                                           "(= c \\\") " "\\; " "(str \\a)"]))
               (gen/fmap (fn [s] [:string (str "\"" s "\"")]) (gen/elements ["(< x" "a \\\" (inc n)" "10" "(when " ""
                                                                              ;; escaped backslashes: "\\" closes, "\\\"" does not
                                                                              "\\\\" "\\\\\\\" (< a" "x\\\\"]))
               (gen/fmap (fn [s] [:string (str "\"" s "\"")]) (gen/elements ["line\n(< 1 2)\nmore" "doc\n  (and a b) 10\n"]))
               (gen/fmap (fn [s] [:comment (str "; " s "\n")]) (gen/elements ["(< a b)" "10 (inc x)" "\""]))]))

(defn- render [pieces]
  ;; the text, whether each character offset is code, and each offset's kind
  (reduce (fn [[text mask kinds] [kind s]]
            [(str text s) (into mask (repeat (count s) (= kind :code))) (into kinds (repeat (count s) kind))])
          ["" [] []] pieces))

(deftest property-code-lines-are-the-lines-that-start-outside-a-string
  ;; Model: a line starts in code unless the newline before it is inside a
  ;; string piece. Char literals such as \" and \; are code, not quotes or comments.
  (check "code lines" 300
         (prop/for-all [pieces (gen/vector piece 0 12)]
           (let [[text _ kinds] (render pieces)
                 starts (cons 0 (keep-indexed (fn [i c] (when (= c \newline) (inc i))) text))
                 expected (set (for [[n s] (map-indexed vector starts)
                                     :when (and (< s (count text)) (or (zero? s) (not= :string (nth kinds (dec s)))))]
                                 (inc n)))]
             (= expected (set (filter #(< (nth (vec starts) (dec %) (count text)) (count text)) (mut/code-lines :clojure text))))))))

(deftest property-mutants-land-only-in-code
  ;; Oracle: the text is built from pieces whose kind is known, so every
  ;; mutant's offset must fall inside a :code piece, never a string or comment.
  (check "mutants in code only" 300
         (prop/for-all [pieces (gen/vector piece 0 12)]
           (let [[text mask] (render pieces)
                 code (mut/code-lines :clojure text)
                 lines (str/split-lines text)
                 starts (reductions + 0 (map #(inc (count %)) lines))]
             (reached! :escaped-backslash-then-string (re-find #"\\\\\"[^\n]*\"" text))
             (reached! :string-over-lines (some #(and (= :string (first %)) (str/includes? (second %) "\n")) pieces))
             (every? true?
                     (for [[i line] (map-indexed vector lines)
                           :when (code (inc i))
                           m (mut/line-mutants :clojure line)
                           :let [off (+ (nth starts i) (:col m))]]
                       (every? #(get mask % false) (range off (+ off (count (str/trim (:from m))))))))))
         :reach #{:escaped-backslash-then-string :string-over-lines}))

(deftest property-a-mutant-and-its-inverse-give-back-the-text
  ;; Round trip: apply a mutant, then the swapped mutant at the same place.
  (check "mutant round trip" 300
         (prop/for-all [pieces (gen/vector piece 1 12)
                        k gen/nat]
           (let [[text] (render pieces)
                 text (str text "\n")
                 lines (str/split-lines text)
                 ms (for [[i l] (map-indexed vector lines) m (mut/line-mutants :clojure l)] (assoc m :line (inc i)))]
             (or (empty? ms)
                 (let [m (nth ms (mod k (count ms)))
                       mutated (mut/apply-mutant text m)]
                   (and (not= text mutated)
                        (= text (mut/apply-mutant mutated (assoc m :from (:to m) :to (:from m)))))))))))

(deftest property-added-lines-point-at-the-lines-the-diff-adds
  ;; Differential: GNU diff -u writes the diff; every line number mut reads
  ;; names a line of the new file whose text is the + line, in order.
  (let [dir (fs/create-temp-dir)]
    (try
      (check "added lines" 60
             (prop/for-all [old (gen/vector (gen/elements ["a" "b" "c" "(< x 1)" "" "d" "-- h" "++ i"]) 0 15)
                            new (gen/vector (gen/elements ["a" "b" "c" "(< x 1)" "" "e" "+f" "-g" "++ i" "-- h" "\\ j"]) 0 15)
                            ;; either file may end without a newline (git's \ No newline at end of file)
                            old-nl gen/boolean
                            new-nl gen/boolean]
               (let [a (str (fs/path dir "a")) b (str (fs/path dir "b"))
                     text (fn [lines nl?] (str (str/join "\n" lines) (when (and nl? (seq lines)) "\n")))]
                 (spit a (text old old-nl))
                 (spit b (text new new-nl))
                 (let [d (:out (p/shell {:out :string :continue true} "diff" "-u" "--label" "a/x.clj" "--label" "b/x.clj" a b))
                       plus (for [l (drop 2 (str/split-lines d)) :when (str/starts-with? l "+")] (subs l 1)) ; past the --- and +++ header
                       lines (get (mut/added-lines d) "x.clj" [])]
                   (reached! :no-newline-marker (str/includes? d "\\ No newline"))
                   (reached! :content-like-a-header (re-find #"(?m)^\+\+\+ i|^--- h" d))
                   (= plus (map #(nth new (dec %)) lines)))))
             :reach #{:no-newline-marker :content-like-a-header})
      (finally (fs/delete-tree dir)))))

(deftest property-options-parse-back-to-what-was-given
  ;; Round trip: a map of options written as --key value, mixed with bare
  ;; words, parses back to the map and the words in order.
  (check "options" 200
         (prop/for-all [opts (gen/map (gen/elements [:root :rev :cmd :mutants :budget :out :files]) gen/string-alphanumeric)
                        words (gen/vector (gen/fmap #(str "w" %) gen/string-alphanumeric) 0 3)]
           (let [args (concat words (mapcat (fn [[k v]] [(str "--" (name k)) v]) opts))]
             (= (cond-> opts (seq words) (assoc :args (vec words))) (mut/parse-opts args))))))

(deftest property-a-sample-is-a-reproducible-spread-subset
  ;; At most N, all drawn from the input, the same for the same seed, and one
  ;; per line before a second from any line.
  (check "sample" 300
         (prop/for-all [ms (gen/vector-distinct (gen/fmap (fn [[l c]] {:file "f" :line l :col c :op "x"})
                                                          (gen/tuple (gen/choose 1 8) (gen/choose 0 5))))
                        n (gen/choose 0 20)
                        seed gen/nat]
           (let [s (mut/sample ms n seed)
                 lines (count (distinct (map :line ms)))]
             (and (= (count s) (min n (count ms)))
                  (every? (set ms) s)
                  (= (count s) (count (distinct s)))
                  (= s (mut/sample ms n seed))
                  (= (min n lines) (count (distinct (map :line (take (min n lines) s))))))))))

(deftest property-the-ratchet-follows-the-plan
  ;; Model (pbt-plan.html section 5): with 7 nights or more, when the median
  ;; of the last 7 beats the threshold by 5 points, the threshold becomes that
  ;; median minus 2 points; otherwise, and with fewer nights, it stays. Scores
  ;; are whole percents, so the arithmetic is done in integers.
  (check "ratchet" 300
         (prop/for-all [t (gen/choose 0 100)
                        scores (gen/vector (gen/choose 0 100) 0 12)]
           (let [last7 (take-last 7 scores)
                 median (when (= 7 (count last7)) (nth (sort last7) 3))
                 expected (if (and median (>= (- median t) 5)) (max t (- median 2)) t)]
             (= (/ expected 100.0) (mut/ratchet (/ t 100.0) (map #(/ % 100.0) scores)))))))

(deftest a-five-point-gap-raises-the-threshold
  ;; wf review found it: 0.15 - 0.10 is 0.0499... in doubles, so it stayed at 0.10
  (is (= 0.13 (mut/ratchet 0.10 [0 0.15 0 0.15 0.15 0 0.15]))))

(deftest a-zig-line-string-is-not-code
  (is (empty? (mut/line-mutants :zig "    \\\\ if (a < b) return 1;")))
  (is (= [" < "] (map :from (filter #(= " < " (:from %)) (mut/line-mutants :zig "x < y, \\\\ a < b"))))))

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
  "A jj repo with a clamp function, a property of it and a gate, committed."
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
  ;; End to end through jj, copies and processes: the paths the properties
  ;; above do not reach. Each part is its own assertion so a failure says which.
  (let [dir (tiny-repo!)
        gate #(with-out-str (is (empty? (mut/gate dir {})) %))]
    (try
      (spit (str dir "/src/clamp.clj") (str/replace (slurp (str dir "/src/clamp.clj")) ":else x" ":else (+ x 0)"))
      ;; edits a test and a doc too: neither is ever mutated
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
      ;; at x = lo both arms give lo, so the tests cannot catch this one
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
