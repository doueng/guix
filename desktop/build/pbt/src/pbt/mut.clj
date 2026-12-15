(ns pbt.mut
  "Mutation testing for every repo: plant one small bug at a time in a copy of
  the repo, run the repo's chosen command and count the bugs it catches.

  A mutant is {:file :from :to}: the first occurrence of :from in :file
  (after :line when given) becomes :to. The bug zoo (pbt/zoo.edn in a
  project) holds real and planted bugs in the same shape, each with :id and
  :why; a zoo entry whose :from no longer occurs is :stale, not caught.

  `mut diff` plants mutants in the lines a change added (jj diff), `mut zoo`
  applies every zoo entry, `mut gate` is the land gate: diff mutants under a
  time budget plus the zoo entries in touched files, against the thresholds in
  pbt/gate.edn. See docs/pbt-guide.html."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

;; ---------------------------------------------------------------- operators

(def clojure-ops
  "Text rewrites that found T487's bugs: comparisons off by one, negated
  conditions, swapped connectives, boundaries moved by one, constants flipped."
  [["(< " "(<= "] ["(<= " "(< "] ["(> " "(>= "] ["(>= " "(> "]
   ["(= " "(not= "] ["(not= " "(= "]
   ["(when " "(when-not "] ["(when-not " "(when "] ["(if " "(if-not "] ["(if-not " "(if "]
   ["(and " "(or "] ["(or " "(and "]
   ["(inc " "(dec "] ["(dec " "(inc "]
   ["(pos? " "(neg? "] ["(zero? " "(pos? "] ["(empty? " "(seq "] ["(seq " "(empty? "]
   ["(some " "(not-any? "] ["(every? " "(not-every? "]
   ["(first " "(last "] ["(max " "(min "] ["(min " "(max "]
   [" true" " false"] [" false" " true"]])

(def zig-ops
  [[" < " " <= "] [" <= " " < "] [" > " " >= "] [" >= " " > "]
   [" == " " != "] [" != " " == "] [" and " " or "] [" or " " and "]
   [" + 1" " - 1"] [" - 1" " + 1"] [" += 1" " -= 1"]
   ["orelse " "orelse if (true) unreachable else "]
   [" true" " false"] [" false" " true"]])

(defn language [file]
  (cond (re-find #"\.(clj|cljs|cljc|bb)$" file) :clojure
        (str/ends-with? file ".zig") :zig))

(defn- in-string?
  "Whether index I of LINE sits inside a string literal that starts on LINE.
  A backslash escapes the next character inside a string, and outside one it
  starts a char literal (\\\" is no quote), so \"\\\\\" closes its string."
  [line i]
  (loop [j 0 in? false]
    (if (>= j i)
      in?
      (let [c (.charAt line j)]
        (cond (= c \\) (recur (+ j 2) in?)
              (= c \") (recur (inc j) (not in?))
              :else (recur (inc j) in?))))))

(defn- comment-line? [line]
  (re-find #"^\s*(;|//)" line))

(defn code-lines
  "The line numbers of TEXT (a LANG file) that start outside a string, so a
  docstring's or multi-line string's inner lines are never mutated."
  [lang text]
  (let [comment (case lang :zig "//" ";")]
    (loop [i 0 line 1 in-str? false at-start? true acc (sorted-set)]
      (if (>= i (count text))
        acc
        (let [c (.charAt text i)
              acc (if (and at-start? (not in-str?)) (conj acc line) acc)]
          (cond (and in-str? (= c \\)) (recur (+ i 2) line true false acc)
                (= c \") (recur (inc i) line (not in-str?) false acc)
                (and (not in-str?) (str/starts-with? (subs text i (min (count text) (+ i (count comment)))) comment))
                (let [j (or (str/index-of text "\n" i) (count text))] (recur j line false false acc))
                (and (not in-str?) (= c \\)) (recur (+ i 2) line false false acc)
                (and (= lang :zig) (not in-str?) (= c \')) ; a Zig char literal, which may hold a quote
                (recur (inc (or (str/index-of text "'" (+ i (if (= \\ (get text (inc i))) 3 2))) i)) line false false acc)
                (= c \newline) (recur (inc i) (inc line) in-str? true acc)
                :else (recur (inc i) line in-str? false acc)))))))

(defn- re-seq-pos [re s]
  (let [m (re-matcher re s)]
    (loop [acc []] (if (.find m) (recur (conj acc [(.start m 1) (.group m 1)])) acc))))

(defn- int-mutants
  "Moved boundaries: each small integer literal of LINE, plus and minus one."
  [line]
  (for [m (re-seq-pos #"(?<![\w.$-])(\d{1,4})(?![\w.])" line)
        :let [[i s] m n (parse-long s)]
        :when (not (in-string? line i))
        to [(inc n) (dec n)] :when (>= to 0)]
    {:col i :from s :to (str to) :op (str s "->" to)}))

(defn- comment-start
  "Where LINE's trailing comment starts (outside a string), or its length."
  [lang line]
  (let [marker (case lang :zig "//" ";")
        ;; a Zig line string (\\ to the end of the line) is text, like a comment
        line-string (when (= lang :zig) (str/index-of line "\\\\"))]
    (min (or line-string (count line))
         (loop [from 0]
           (if-let [i (str/index-of line marker from)]
             (if (in-string? line i) (recur (inc i)) i)
             (count line))))))

(defn line-mutants
  "Every mutant of LINE (text) in a file of LANG, as {:col :from :to :op}.
  Nothing inside a string or a comment."
  [lang line]
  (when-not (comment-line? line)
    (let [ops (case lang :clojure clojure-ops :zig zig-ops nil)
          end (comment-start lang line)]
      (filter #(<= (+ (:col %) (count (:from %))) end)
              (concat
               (for [[from to] ops
                     i (loop [i 0 acc []] (if-let [j (str/index-of line from i)] (recur (inc j) (conj acc j)) acc))
                     :when (not (in-string? line i))]
                 {:col i :from from :to to :op (str (str/trim from) " -> " (str/trim to))})
               (int-mutants line))))))

(defn- clip-tail [s n] (let [s (str s)] (subs s (max 0 (- (count s) n)))))

(defn- line-at [text line] (nth (str/split-lines text) (dec line) nil))

(defn apply-mutant
  "TEXT with mutant M applied, or nil when its :from does not occur (where
  :line and :col say, else anywhere)."
  [text {:keys [from to line col]}]
  (if line
    (let [start (loop [off 0 n 1] (cond (= n line) off
                                        :else (when-let [j (str/index-of text "\n" off)] (recur (inc j) (inc n)))))
          end (when start (or (str/index-of text "\n" start) (count text)))
          l (when start (subs text start end))
          i (when l (if col (when (= from (subs l (min col (count l)) (min (count l) (+ col (count from))))) col) (str/index-of l from)))]
      (when i
        (str (subs text 0 (+ start i)) to (subs text (+ start i (count from))))))
    (when-let [i (str/index-of text from)]
      (str (subs text 0 i) to (subs text (+ i (count from)))))))

;; ---------------------------------------------------------------- the diff

(defn added-lines
  "{file [line ...]} of the lines a unified diff (git format) adds. Each hunk's
  lines are counted from its @@ header, so content that looks like a header
  (++ x) is still content, and \\ No newline markers count as no line."
  [diff]
  (loop [[l & more :as ls] (str/split-lines diff) file nil n 0 old-left 0 new-left 0 acc {}]
    (cond (empty? ls) acc
          (str/starts-with? l "\\") (recur more file n old-left new-left acc)
          (pos? (+ old-left new-left))
          (case (first l)
            \+ (recur more file (inc n) old-left (dec new-left) (cond-> acc file (update file (fnil conj []) (inc n))))
            \- (recur more file n (dec old-left) new-left acc)
            (recur more file (inc n) (dec old-left) (dec new-left) acc))
          (str/starts-with? l "+++ ") (recur more (when-not (str/includes? l "/dev/null") (str/replace l #"^\+\+\+ b/" "")) 0 0 0 acc)
          (str/starts-with? l "@@")
          (let [[_ _ oc nb nc] (re-find #"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))?" l)]
            (recur more file (dec (parse-long nb)) (if oc (parse-long oc) 1) (if nc (parse-long nc) 1) acc))
          :else (recur more file n old-left new-left acc))))

(def default-skip
  "Files whose mutants say nothing: tests, generators, fixtures, docs."
  #"(^|/)(test|tests|verify|bench|eval|docs)/|_test\.|_props\.|property|/gens/|\.md$|\.html$")

(defn sample
  "At most N of MUTANTS, spread over their lines: one from each line before a
  second from any, in an order SEED fixes, so a gate run is reproducible."
  [mutants n seed]
  (let [mix #(hash [seed %])
        lines (->> (group-by (juxt :file :line) mutants)
                   (sort-by (comp mix key))
                   (map (fn [[_ ms]] (vec (sort-by #(mix [(:col %) (:op %)]) ms)))))
        depth (reduce max 0 (map count lines))]
    (vec (take n (for [k (range depth) ms lines :when (< k (count ms))] (nth ms k))))))

(defn diff-mutants
  "Mutants on the lines DIFF adds, in files of a known language not matching SKIP."
  [root diff skip]
  (vec (for [[file lines] (added-lines diff)
             :let [lang (language file)]
             :when (and lang (not (re-find skip file)) (fs/exists? (fs/path root file)))
             :let [text (slurp (str (fs/path root file)))
                   code (code-lines lang text)]
             line lines
             :when (code line)
             :let [l (line-at text line)]
             :when l
             m (line-mutants lang l)]
         (assoc m :file file :line line))))

;; ---------------------------------------------------------------- running

(defn- repo-top
  "The jj repo ROOT sits in, and ROOT's path inside it (\"\" at the top)."
  [root]
  (let [r (p/shell {:dir root :out :string :err :string :continue true} "jj" "root")
        top (if (zero? (:exit r)) (str/trim (:out r)) root)]
    [top (str (fs/relativize (fs/real-path top) (fs/real-path root)))]))

(defn- copy-repo!
  "A copy of ROOT's working copy without VCS state or build output."
  [root]
  (let [dir (str (fs/create-temp-dir {:prefix "mut-"}))]
    (p/shell {:out :string :err :string} "bash" "-c"
             (str "tar -C \"$1\" --exclude=./.jj --exclude=./.git --exclude=.zig-cache --exclude=zig-out"
                  " --exclude=node_modules --exclude=target -cf - . | tar -C \"$2\" -xf -")
             "copy" (str root) dir)
    dir))

(defn- run-cmd
  "Run CMD (a shell string) in DIR, killed after SECS. {:exit :secs :timeout?}."
  [dir cmd secs env]
  (let [t0 (System/nanoTime)
        proc (p/process {:dir dir :out :string :err :out :extra-env (merge {"MUT" "1"} env)} "setsid" "bash" "-c" cmd)
        done (deref proc (long (* 1000 secs)) ::timeout)
        secs (/ (- (System/nanoTime) t0) 1e9)]
    (if (= done ::timeout)
      (do (try (p/shell {:continue true :out :string :err :string} "kill" "-TERM" (str "-" (.pid (:proc proc)))) (catch Exception _))
          (p/destroy-tree proc)
          {:exit nil :timeout? true :secs secs})
      {:exit (:exit done) :secs secs :out (:out done)})))

(defn run-mutants
  "Run CMD in a copy of ROOT once unmutated, then once per mutant within
  BUDGET seconds in all. Each mutant comes back with :status :killed,
  :survived, :timeout (counted as killed), :stale (its :from is gone) or
  :not-run (over budget). Throws when the unmutated run fails."
  [root cmd mutants {:keys [budget timeout env] :or {budget 90}}]
  (let [[top prefix] (repo-top root)
        copy (copy-repo! top)
        dir (str (fs/path copy prefix))
        t0 (System/nanoTime)
        base (run-cmd dir cmd (or timeout 600) env)]
    (try
      (when-not (= 0 (:exit base))
        (throw (ex-info (str "the unmutated run fails (exit " (:exit base) "), so no mutant can be judged:\n"
                             (clip-tail (:out base) 2000))
                        {:base base})))
      (let [per (or timeout (max 10 (* 3 (:secs base))))]
        (vec (for [m mutants]
               (let [f (str (fs/path dir (:file m)))
                     elapsed (/ (- (System/nanoTime) t0) 1e9)
                     text (when (fs/exists? f) (slurp f))
                     mutated (some-> text (apply-mutant m))]
                 (cond (nil? mutated) (assoc m :status :stale)
                       (> elapsed budget) (assoc m :status :not-run)
                       :else (try (spit f mutated)
                                  (let [r (run-cmd dir cmd per env)]
                                    (assoc m :secs (Math/round (double (:secs r)))
                                           :status (cond (:timeout? r) :timeout (= 0 (:exit r)) :survived :else :killed)))
                                  (finally (spit f text))))))))
      (finally (fs/delete-tree copy)))))

(defn score
  "{:run :killed :survived :stale :not-run :kill-rate} of judged mutants;
  a timeout counts as killed, and :kill-rate is nil when none ran."
  [results]
  (let [f (frequencies (map :status results))
        killed (+ (f :killed 0) (f :timeout 0))
        run (+ killed (f :survived 0))]
    {:run run :killed killed :survived (f :survived 0) :stale (f :stale 0) :not-run (f :not-run 0)
     :kill-rate (when (pos? run) (/ (Math/round (* 1000.0 (/ killed run))) 1000.0))}))

;; ---------------------------------------------------------------- ratchet

(defn ratchet
  "The next threshold from the current one and a history of nightly scores
  (oldest first): when the median of the last 7 beats THRESHOLD by 0.05 or
  more it rises to that median - 0.02, else it stays. It never falls."
  [threshold scores]
  (let [pct #(Math/round (* 100.0 %)) ; whole percents: 0.15 - 0.10 is 0.0499... in doubles
        last7 (map pct (take-last 7 (remove nil? scores)))
        t (pct threshold)]
    (if (< (count last7) 7)
      threshold
      (let [m (nth (sort last7) 3)]
        (if (>= (- m t) 5) (/ (max t (- m 2)) 100.0) threshold)))))

;; ---------------------------------------------------------------- config

(defn config
  "ROOT's pbt/gate.edn, the land and nightly settings of its gate:
  :cmd (shell, run in a copy of ROOT; {tests} becomes the test files that
  name the mutated file's namespace or base name, from :tests),
  :land {:mutants :budget :min-kill :seed}, :skip (regex of files never
  mutated) and :equivalent (survivors a review judged harmless)."
  [root]
  (let [f (fs/path root "pbt" "gate.edn")]
    (let [own (when (fs/exists? f) (edn/read-string (slurp (str f))))
          land {:mutants 10 :budget 90 :min-kill 0.6 :seed 1}]
      (merge {:tests "test/**.clj"} own {:land (merge land (:land own))}))))

(defn zoo
  "ROOT's bug zoo, pbt/zoo.edn: [{:id :file :from :to :why :bug} ...]."
  [root]
  (let [f (fs/path root "pbt" "zoo.edn")]
    (if (fs/exists? f) (edn/read-string (slurp (str f))) [])))

(defn- file-ns [root file]
  (when (re-find #"\.(clj|cljc|cljs|bb)$" file)
    (some->> (slurp (str (fs/path root file))) (re-find #"\(ns\s+([^\s)]+)") second)))

(defn tests-for
  "The test files under ROOT matching GLOB that name FILE's namespace (or,
  for a file without one, its base name)."
  [root glob file]
  (let [needle (or (file-ns root file) (str (fs/strip-ext (fs/file-name file))))]
    (vec (sort (for [t (fs/glob root glob)
                     :let [rel (str (fs/relativize root t))]
                     :when (and (not= rel file) (str/includes? (slurp (str t)) needle))]
                 rel)))))

(defn- command-for [root {:keys [cmd tests]} m]
  (cond-> cmd
    (str/includes? cmd "{tests}") (str/replace "{tests}" (str/join " " (tests-for root tests (:file m))))
    true (str/replace "{file}" (:file m))))

(defn equivalent? [cfg root m]
  (some #(and (= (:file %) (:file m)) (= (:op %) (:op m))
              (= (:text %) (some-> (line-at (slurp (str (fs/path root (:file m)))) (:line m)) str/trim)))
        (:equivalent cfg)))

;; ---------------------------------------------------------------- commands

(defn local-diff
  "The sections of git DIFF under PREFIX (a directory relative to the repo
  root, \"\" for all), with paths relative to it."
  [diff prefix]
  (if (str/blank? prefix)
    diff
    (let [prefix (str (str/replace prefix #"/$" "") "/")]
      (->> (str/split (str "\n" diff) #"\n(?=diff --git )")
           (filter #(str/starts-with? % (str "diff --git a/" prefix)))
           (map #(-> % (str/replace (str "a/" prefix) "a/") (str/replace (str "b/" prefix) "b/")))
           (str/join "\n")))))

(defn- diff-text
  "The git diff of REV (else @, or @- when @ is empty) for ROOT, which may be
  a directory inside the repo: paths come relative to ROOT."
  [root rev]
  (let [jj? (zero? (:exit (p/shell {:dir root :out :string :err :string :continue true} "jj" "root")))
        ;; a git-only checkout (the builder's): REV is a git revision, default HEAD
        d (if jj?
            #(:out (p/shell {:dir root :out :string :err :string} "jj" "diff" "--git" "-r" %))
            #(:out (p/shell {:dir root :out :string :err :string} "git" "show" "--format=" (case % "@" "HEAD" "@-" "HEAD~1" %))))
        top (str/trim (:out (if jj?
                              (p/shell {:dir root :out :string :err :string} "jj" "root")
                              (p/shell {:dir root :out :string :err :string} "git" "rev-parse" "--show-toplevel"))))
        prefix (str (fs/relativize (fs/real-path top) (fs/real-path root)))]
    (local-diff (if rev (d rev) (let [w (d "@")] (if (str/blank? w) (d "@-") w))) prefix)))

(defn- run-each
  "Run MUTANTS, each with its own command (a {tests} command differs per file),
  grouping by command so each group's unmutated run happens once, on :jobs
  workers (default 2), each in its own copy of ROOT."
  [root cfg mutants opts]
  (let [t0 (System/nanoTime)
        jobs (max 1 (or (:jobs cfg) 2))]
    (vec (mapcat (fn [[cmd ms]]
                   (let [left (- (:budget opts 90) (/ (- (System/nanoTime) t0) 1e9))
                         parts (vals (group-by #(mod (first %) jobs) (map-indexed vector ms)))]
                     (if (pos? left)
                       (->> parts
                            (mapv (fn [part] (future (mapv vector (map first part)
                                                           (run-mutants root cmd (map second part) (assoc opts :budget left))))))
                            (mapcat deref) (sort-by first) (map second))
                       (map #(assoc % :status :not-run) ms))))
                 (group-by #(command-for root cfg %) mutants)))))

(defn- print-results [label results]
  (let [s (score results)]
    (println (format "%s: %d of %d mutants killed%s%s%s" label (:killed s) (:run s)
                     (if (:kill-rate s) (format " (%.0f%%)" (* 100 (:kill-rate s))) "")
                     (if (pos? (:stale s)) (str ", " (:stale s) " stale") "")
                     (if (pos? (:not-run s)) (str ", " (:not-run s) " not run (budget)") "")))
    (doseq [m results :when (#{:survived :stale} (:status m))]
      (println (format "  %-8s %s:%s  %s%s" (name (:status m)) (:file m) (or (:line m) "") (or (:op m) (str (pr-str (:from m)) " -> " (pr-str (:to m))))
                       (if (:id m) (str "  [" (:id m) "]") ""))))
    s))

(defn parse-opts
  "{:key value} of --key value pairs in ARGS, with any other words under :args."
  [args]
  (loop [[k v & more :as args] args acc {}]
    (cond (empty? args) acc
          (str/starts-with? k "--") (recur more (assoc acc (keyword (subs k 2)) v))
          :else (recur (rest args) (update acc :args (fnil conj []) k)))))

(defn diff-run
  "Land gate L4 for ROOT: up to :mutants mutants in the lines REV adds."
  [root cfg {:keys [rev]}]
  (let [land (:land cfg)
        skip (if (:skip cfg) (re-pattern (str default-skip "|" (:skip cfg))) default-skip)
        all (remove #(equivalent? cfg root %) (diff-mutants root (diff-text root rev) skip))]
    (run-each root cfg (sample all (:mutants land) (:seed land)) {:budget (:budget land) :timeout (:timeout land)})))

(defn zoo-run
  "Every zoo entry of ROOT, or those in FILES."
  [root cfg files]
  (let [entries (cond->> (zoo root) files (filter #((set files) (:file %))))]
    (run-each root cfg entries {:budget (or (:zoo-budget cfg) 1800) :timeout (:timeout (:land cfg))})))

(defn- new-modules
  "Source files REV adds (not tests) that no test file names."
  [root cfg rev]
  (let [d (diff-text root rev)]
    (for [[_ file] (re-seq #"(?m)^diff --git a/\S+ b/(\S+)\nnew file" d)
          :when (and (language file) (not (re-find default-skip file))
                     (not (some->> (:skip cfg) re-pattern (#(re-find % file))))
                     (empty? (tests-for root (:tests cfg) file)))]
      file)))

(defn gate
  "The land gate for ROOT: new modules have a test, diff mutants are killed
  at :min-kill or better, and every zoo entry in a touched file is caught.
  CFG defaults to ROOT's pbt/gate.edn. Returns the problems (empty when it
  passes)."
  [root {:keys [rev cfg]}]
  (let [cfg (or cfg (config root))
        fresh (new-modules root cfg rev)
        _ (doseq [f fresh] (println "new module without a test:" f))
        diff (diff-run root cfg {:rev rev})
        s (print-results "diff mutants" diff)
        touched (keys (added-lines (diff-text root rev)))
        z (zoo-run root cfg touched)
        zs (when (seq z) (print-results "bug zoo (touched files)" z))
        min-kill (get-in cfg [:land :min-kill])]
    (concat (for [f fresh] (str f " is new and no test names it"))
            (when (and (zero? (:run s)) (pos? (:not-run s)))
              [(str "no mutant was judged within :budget; raise it in pbt/gate.edn")])
            (when (and (:kill-rate s) (< (:kill-rate s) min-kill))
              [(format "diff kill rate %.0f%% is below %.0f%%: kill the survivors with a property, or list a harmless one under :equivalent in pbt/gate.edn"
                       (* 100 (:kill-rate s)) (* 100 min-kill))])
            (for [m z :when (#{:survived :stale} (:status m))]
              (str "zoo " (:id m) " " (name (:status m)) (when (= :stale (:status m)) ": update its :from to the code as it is now"))))))

(defn -main [& [cmd & args]]
  (let [{:keys [root out] :as opts} (parse-opts args)
        root (str (fs/absolutize (or root ".")))
        cfg (cond-> (config root)
              (:cmd opts) (assoc :cmd (:cmd opts))
              (:mutants opts) (assoc-in [:land :mutants] (parse-long (:mutants opts)))
              (:budget opts) (assoc-in [:land :budget] (parse-long (:budget opts))))
        save! #(when out (spit out (with-out-str (pp/pprint %))))]
    (when-not (:cmd cfg)
      (binding [*out* *err*] (println "mut: no :cmd; give --cmd or write" (str root "/pbt/gate.edn")))
      (System/exit 2))
    (case cmd
      "diff" (let [r (diff-run root cfg opts)] (save! r) (print-results "diff mutants" r))
      "zoo" (let [r (zoo-run root cfg (some-> (:files opts) (str/split #",")))] (save! r)
              (let [s (print-results "bug zoo" r)] (System/exit (if (pos? (+ (:survived s) (:stale s))) 1 0))))
      "gate" (let [problems (gate root (assoc opts :cfg cfg))]
               (if (seq problems)
                 (do (doseq [p problems] (println "FAIL" p)) (System/exit 1))
                 (println "pbt gate: ok")))
      (do (println "usage: mut diff|zoo|gate [--root DIR] [--rev REV] [--cmd CMD] [--mutants N] [--budget S] [--files F,G] [--out FILE]")
          (System/exit 2)))))
