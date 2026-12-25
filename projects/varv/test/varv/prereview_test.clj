(ns varv.prereview-test
  "The pre-review lint's promises. Of the lines a diff adds to a Clojure or
  babashka test, it flags each Thread/sleep call, ok marker or not, and each
  with-redefs call with no ok marker on its line or the one before; it flags
  no call in a comment, a string or a docstring, none it only moved or left as
  context, and none outside a test file. And `wf review` starts no reviewer
  and records no verdict while the run's evidence holds a diff it flags.
  The oracle is a model built from where the generator planted each line.
  Soak: VARV_PROPS=full snabb test (PROPS_SCALE times the trials)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.hermetic :as hermetic]
            [varv.prereview :as prereview]
            [varv.props :as props]
            [varv.workflow :as wf]))

(use-fixtures :once hermetic/own-fixture)

(def ^:private sleep (str "(" "Thread/sleep"))
(def ^:private redefs (str "(" "with-redefs"))
(def ^:private marker (str "; test-" "hygiene: ok, the socket is an external transport"))

(def paths
  "Where a planted line lands: [path test?]. The flag is the model's, not
  the lint's regex: a test under test/, a _test or _e2e name, a test.bb, and
  files the policy does not cover."
  [["test/varv/a_test.clj" true] ["test/e2e.bb" true] ["desktop/build/stale/test.bb" true]
   ["lib/reload_e2e.bb" true] ["tests/b.cljc" true]
   ["src/varv/a.clj" false] ["test/b.zig" false] ["test/notes.md" false] ["bin/run.bb" false]])

(def items
  "Planted lines as [kind lines rule], each line [op text]; RULE is what the
  model expects of the item's last added line in a test file, else nil."
  {:sleep [[[:add (str "  " sleep " 25)")]] :thread-sleep]
   :sleep-nested [[[:add (str "(do " sleep " (rand-int 9)) :x)")]] :thread-sleep]
   :sleep-marked [[[:add (str sleep " 50) " marker)]] :thread-sleep]
   :redefs [[[:add (str redefs " [ext/send (constantly :ok)]")]] :with-redefs]
   :redefs-marked [[[:add (str redefs " [ext/send (constantly :ok)] " marker)]] nil]
   :redefs-marked-above [[[:add (str "  " marker)] [:add (str "  " redefs "-fn {} f)")]] nil]
   :in-comment [[[:add (str ";; a " sleep " 5) here would race the reader")]] nil]
   :in-string [[[:add (str "(is (re-find #\"" sleep "\" src))")]] nil]
   :in-docstring [[[:add "(defn poll"] [:add "  \"Waits; never"] [:add (str "  calls " sleep " 1), a \\\" quote and " redefs ".\"")] [:add "  [])"]] nil]
   :moved [[[:del (str sleep " 75)")] [:add (str "  " sleep " 75)")]] nil]
   :context [[[:ctx (str sleep " 25)")] [:ctx (str redefs " [a 1])")]] nil]
   :code [[[:add "(swap! seen conj id)"]] nil]})

(def gen-case
  "Files of one hunk of planted items, with the kinds and their weights drawn
  per case."
  (gen/let [active (gen/not-empty (gen/set (gen/elements (keys items))))
            weights (gen/vector (gen/choose 1 10) (count active))
            files (gen/vector (gen/let [[path test?] (gen/elements paths)
                                        start (gen/choose 1 400)
                                        kinds (gen/vector (gen/frequency (mapv (fn [w k] [w (gen/return k)]) weights (vec active))) 0 12)]
                                {:path path :test? test? :start start :kinds kinds})
                              1 4)]
    (vec (map-indexed (fn [i f] (update f :path #(str "r" i "/" %))) files))))

(defn- file-lines [{:keys [kinds]}]
  (vec (mapcat (fn [k] (let [[ls rule] (items k)]
                         (map-indexed (fn [i [op text]] {:op op :text text :kind k
                                                         :rule (when (= i (dec (count ls))) rule)})
                                      ls)))
               kinds)))

(defn diff-text [files]
  (str/join
   (for [{:keys [path start] :as f} files
         :let [ls (file-lines f)]]
     (str "diff --git a/" path " b/" path "\n--- a/" path "\n+++ b/" path "\n"
          "@@ -" start "," (count ls) " +" start "," (count ls) " @@\n"
          (str/join (for [{:keys [op text]} ls] (str ({:add "+" :del "-" :ctx " "} op) text "\n")))))))

(defn expected
  "#{[path line rule]} the model expects of FILES. A planted marker excuses
  the with-redefs on the line after it too, whichever item planted it."
  [files]
  (set (for [{:keys [path start test?] :as f} files
             :when test?
             :let [new-side (vec (remove #(= :del (:op %)) (file-lines f)))]
             [i {:keys [rule]}] (map-indexed vector new-side)
             :when (and rule (not (and (= :with-redefs rule)
                                       (some-> (get new-side (dec i)) :text (str/includes? "test-hygiene: ok")))))]
         [path (+ start i) rule])))

(defn- found [files]
  (set (map (juxt :file :line :rule) (prereview/test-findings (diff-text files)))))

(deftest flags-exactly-the-banned-test-calls
  (props/check
   "pre-review test lint" 300
   (prop/for-all [files gen-case]
     (let [got (found files)]
       (doseq [[_ _ rule] got] (props/reached! rule))
       (doseq [f files k (:kinds f)]
         (props/reached! (keyword (str (name k) (if (:test? f) "-test" "-other")))))
       (= (expected files) got)))
   :explain (fn [files] {:missed (remove (found files) (expected files)) :extra (remove (expected files) (found files))})
   :reach #{:thread-sleep :with-redefs :sleep-marked-test :redefs-marked-test :redefs-marked-above-test
            :in-comment-test :in-string-test :in-docstring-test :moved-test :context-test :sleep-other}))

(def gen-review-case
  "Half the cases plant a Thread/sleep in a test and the rest plant nothing
  the lint flags, so the few reviews a trial affords see both outcomes."
  (gen/let [files gen-case plant? gen/boolean]
    (if plant?
      (-> files (assoc-in [0 :path] "r0/test/a_test.clj") (assoc-in [0 :test?] true) (update-in [0 :kinds] conj :sleep))
      (mapv #(update % :kinds (fn [ks] (remove #{:sleep :sleep-nested :sleep-marked :redefs} ks))) files))))

(def ^:private repro "! grep -q bug file.txt")

(defn- diagnose-run!
  "A bug-fix run at its diagnose phase, whose gate a reviewer judges."
  []
  (let [repo (str (fs/create-temp-dir {:prefix "prereview-repo"}))]
    (spit (str repo "/file.txt") "bug\n")
    (let [id (wf/start! :bug-fix {:cwd repo :task "fix file" :repro repro})]
      (wf/attest! id "bug reproduces")
      (spit (str (fs/path (:evidence (wf/status id)) "mechanism.md")) "grep finds bug")
      id)))

(deftest review-starts-only-on-a-clean-diff
  (let [script (str (fs/path (fs/create-temp-dir {:prefix "prereview-script"}) "script.edn"))]
    (spit script (pr-str ["VERDICT: pass\nThe mechanism explains the grep result."]))
    (props/check
     "wf review refuses a flagged evidence diff" 16
     (prop/for-all [files gen-review-case]
       (let [id (diagnose-run!)
             ev (:evidence (wf/status id))
             _ (spit (str (fs/path ev "other.diff")) (diff-text files))
             flagged? (seq (expected files))
             r (try (wf/review! id :model (str "script/" script)) (catch clojure.lang.ExceptionInfo e e))
             verdicts (filter #(= :verdict (:type %)) (#'wf/read-journal id))
             reviews (fs/glob (fs/parent ev) "reviews/*")]
         (props/reached! (if flagged? :refused :reviewed))
         (if flagged?
           (and (instance? Exception r) (str/includes? (ex-message r) "other.diff") (empty? verdicts) (empty? reviews))
           (and (= :pass (:verdict r)) (= 1 (count verdicts))))))
     :reach #{:refused :reviewed})))
