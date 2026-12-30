#!/usr/bin/env snabb
(ns test-eval
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

(def skill-dir (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".."))))
(def default-baseline (str (fs/path skill-dir "references" "baseline-2026-12-19.edn")))
(def home (str (fs/home)))

(def tracked-repos
  ["guix" "varv" "skal" "malm" "segel" "tern" "snabb" "kaj" "virke"
   "oilfm" "pi-sci" "socratic" "m1-av1" "eko" "ane-d" "vimium-cljs" "cookie-autoaccept"])

(def skip-dirs
  #{".git" ".jj" ".jj-workspaces" "node_modules" "target" "dist" "_build"
    ".venv" "venv" "vendor" "zig-out" ".zig-cache" "zig-pkg" "deps" ".cpcache"
    ".clj-kondo" ".lsp" "__pycache__" "local" ".shadow-cljs" "out" "result" "ext"})

(def skip-top-dirs #{"build"})

(def code-exts
  #{".rs" ".clj" ".cljs" ".cljc" ".bb" ".scm" ".py" ".ts" ".tsx" ".js" ".mjs"
    ".c" ".h" ".zig" ".sh" ".qnt" ".malm"})

(defn repo-path [name workspace]
  (let [base (if (= name "guix") (str home "/guix") (str home "/projects/" name))
        ws (when workspace (str base "/.jj-workspaces/" workspace))]
    (cond
      (and ws (fs/directory? ws)) ws
      (fs/directory? base) base
      :else nil)))

(defn test-file? [rel]
  (let [lower (str/lower-case rel)
        parts (str/split lower #"/")
        fname (last parts)]
    (or (some #{"test" "tests" "spec" "specs" "__tests__"} parts)
        (re-find #"(^|/)(test\.bb|test\.clj|test\.cljs|tests\.zig|.*[-_]test\.[^/]+|.*\.test\.[^/]+|.*[-_]e2e\.[^/]+|.*_props\.[^/]+|sim_dst_test\.zig|sim_harness\.zig)$" lower)
        (str/ends-with? fname "_tests.zig")
        (str/ends-with? fname "_tests.rs"))))

(defn walk-files [root]
  (let [found (transient [])
        root-path (fs/path root)]
    (letfn [(step [dir top?]
              (when (fs/directory? dir)
                (doseq [entry (fs/list-dir dir)]
                  (let [name (fs/file-name entry)]
                    (cond
                      (skip-dirs name) nil
                      (and top? (skip-top-dirs name)) nil
                      (fs/sym-link? entry) nil
                      (fs/directory? entry) (step entry false)
                      (fs/regular-file? entry)
                      (conj! found (str (fs/relativize root entry))))))))]
      (step root-path true))
    (sort (persistent! found))))

(defn read-lines [path]
  (try
    (str/split-lines (slurp path))
    (catch Exception _ [])))

(defn ok-tagged? [lines idx]
  (let [cur (nth lines idx "")
        prev (if (pos? idx) (nth lines (dec idx) "") "")]
    (or (str/includes? cur "test-hygiene: ok,")
        (str/includes? prev "test-hygiene: ok,"))))

(defn count-pattern [lines pat]
  (loop [i 0 total 0 untagged 0]
    (if (>= i (count lines))
      {:total total :untagged untagged}
      (let [line (nth lines i)
            trimmed (str/triml line)]
        (if (and (not (str/starts-with? trimmed ";"))
                 (not (str/starts-with? trimmed "//"))
                 (not (str/starts-with? trimmed "#"))
                 (re-find pat line))
          (recur (inc i) (inc total) (if (ok-tagged? lines i) untagged (inc untagged)))
          (recur (inc i) total untagged))))))

(defn qnt-referenced? [root rel all-files]
  (let [base (fs/file-name rel)
        stem (str/replace base #"\.qnt$" "")
        check-files (filter #(or (re-find #"(checks\.edn|check\.sh|bb\.edn|Makefile|suites\.edn|verify|BUILD\.bazel$)" %)
                                 (str/ends-with? % "_mbt.clj")
                                 (str/ends-with? % "_mbt_test.clj")
                                 (str/ends-with? % ".qnt"))
                            all-files)]
    (boolean
     (some (fn [cf]
             (when (not= cf rel)
               (let [txt (try (slurp (str root "/" cf)) (catch Exception _ ""))]
                 (if (str/ends-with? cf ".qnt")
                   (or (str/includes? txt (str "/" stem "\""))
                       (str/includes? txt (str "./" stem "\""))
                       (str/includes? txt base))
                   (or (str/includes? txt rel)
                       (str/includes? txt base)
                       (and (str/ends-with? cf "checks.edn") (str/includes? txt stem)))))))
           check-files))))

(defn scan-repo-static [root]
  (let [files (walk-files root)
        code-files (filter (fn [f] (some #(str/ends-with? f %) code-exts)) files)
        acc (atom {:test-files 0 :test-loc 0
                   :with-redefs 0 :with-redefs-untagged 0
                   :thread-sleep 0 :thread-sleep-untagged 0
                   :unlinked-qnt []
                   :zig-asserts 0 :zig-fuzz 0
                   :malm-files 0 :reach-claims 0})]
    (doseq [rel code-files]
      (let [full (str root "/" rel)
            lines (read-lines full)
            n (count lines)
            tf? (test-file? rel)]
        (when (str/ends-with? rel ".malm")
          (swap! acc update :malm-files inc))
        (when (and (str/ends-with? rel ".qnt")
                   (not (str/starts-with? rel "docs/"))
                   (not (str/includes? rel "/fixtures/"))
                   (not (str/starts-with? rel "reference/")))
          (when-not (qnt-referenced? root rel files)
            (swap! acc update :unlinked-qnt conj rel)))
        (when (and (str/ends-with? rel ".zig") (not tf?))
          (let [asserts (count (filter #(re-find #"\bstd\.debug\.assert\s*\(" %) lines))]
            (swap! acc update :zig-asserts + asserts)))
        (when (str/ends-with? rel ".zig")
          (let [fuzz (count (filter #(re-find #"\bstd\.testing\.fuzz\s*\(" %) lines))]
            (swap! acc update :zig-fuzz + fuzz)))
        (when tf?
          (let [wr (count-pattern lines #"\(with-redefs\b")
                sl (count-pattern lines #"\bThread/sleep\b")
                rc (count (filter #(re-find #"(reached!|:reach\b|ReachTracker|\bsometimes\b)" %) lines))]
            (swap! acc (fn [m]
                         (-> m
                             (update :test-files inc)
                             (update :test-loc + n)
                             (update :with-redefs + (:total wr))
                             (update :with-redefs-untagged + (:untagged wr))
                             (update :thread-sleep + (:total sl))
                             (update :thread-sleep-untagged + (:untagged sl))
                             (update :reach-claims + rc))))))))
    (update @acc :unlinked-qnt vec)))

(defn sh-out [dir & args]
  (let [{:keys [exit out]} (apply p/sh {:dir dir :continue true} args)]
    (when (zero? exit) out)))

(defn classify-fix [desc]
  (let [d (str/lower-case desc)]
    (cond
      (re-find #"\b(pbt|proptest|test\.check|bombadil|netem|hegel|dst|vopr|fuzz|quint|tlc|z3|malm|diff|conformance|mutant|sim_harness|sim-hunter)\b" d) :adversarial
      (re-find #"\b(unit test|example test)\b" d) :unit
      (re-find #"\b(live|obs|doctor|switch|daily|panic|oom|crash|stuck|hung|leak|race|broken|escape|user|prod)\b" d) :live-ops
      :else :unclear)))

(defn fix-commit? [desc]
  (boolean (re-find #"(?i)\b(fix|fixes|fixed|bug|regress|panic|crash|leak|race|broken|oom|stuck|hung|deadlock|overflow|underflow|bypass|inject)\b" desc)))

(defn adversarial-file? [full]
  (let [txt (try (slurp full) (catch Exception _ ""))]
    (boolean
     (re-find #"(test\.check|prop/for-all|proptest!|quick-check|bombadil|always\(|eventually\(|virke\.sim|SimClock|sim_harness|std\.testing\.fuzz|quint|mbt|netem|e2e|test-display|fake-claude|proptest-regressions|ddmin)" txt))))

(defn scan-repo-jj [root since]
  (when (fs/exists? (fs/path root ".jj"))
    (let [rev (str "ancestors(@) & ~empty() & committer_date(after:\"" since "\")")
          tmpl "change_id.shortest(8) ++ \"\\t\" ++ description.first_line() ++ \"\\t\" ++ diff.summary() ++ \"\\n---END---\\n\""
          raw (sh-out root "jj" "log" "--no-graph" "-r" rev "-T" tmpl)]
      (if (str/blank? raw)
        {:commits 0 :test-touch-commits 0 :test-churn-pct 0
         :top-churned-tests [] :new-test-files [] :fix-commits {:adversarial [] :live-ops [] :unit [] :unclear []}}
        (let [records (remove str/blank? (str/split raw #"---END---\n?"))
              commits (atom 0)
              test-touches (atom 0)
              file-churn (atom {})
              new-tests (atom [])
              fixes (atom {:adversarial [] :live-ops [] :unit [] :unclear []})]
          (doseq [rec records]
            (let [lines (str/split-lines (str/trim rec))
                  hdr (first lines)
                  [cid desc first-diff] (str/split (or hdr "") #"\t" 3)
                  diff-lines (remove str/blank? (cons first-diff (rest lines)))
                  parsed-files (keep (fn [dl]
                                       (when-let [[_ st path] (re-matches #"^([AMDR])\s+(.+)$" (str/trim dl))]
                                         [st path]))
                                     diff-lines)
                  touched-tests (filter #(test-file? (second %)) parsed-files)]
              (when (and cid (not (str/blank? cid)))
                (swap! commits inc)
                (when (seq touched-tests)
                  (swap! test-touches inc)
                  (doseq [[st path] touched-tests]
                    (swap! file-churn update path (fnil inc 0))
                    (when (and (= st "A") (fs/regular-file? (fs/path root path)))
                      (let [full (str root "/" path)
                            loc (count (read-lines full))
                            kind (if (adversarial-file? full) :adversarial :suspect-unit)]
                        (swap! new-tests conj {:path path :loc loc :kind kind})))))
                (when (fix-commit? (or desc ""))
                  (let [ch (classify-fix (or desc ""))]
                    (swap! fixes update ch conj {:change cid :desc desc}))))))
          (let [c @commits
                tt @test-touches
                pct (if (pos? c) (Math/round (* 100.0 (/ tt c))) 0)
                top (->> @file-churn (sort-by (comp - val)) (take 3) (mapv vec))]
            {:commits c
             :test-touch-commits tt
             :test-churn-pct pct
             :top-churned-tests top
             :new-test-files (vec (distinct @new-tests))
             :fix-commits @fixes}))))))

(defn scan-obs [since]
  (let [obs-bin (str home "/.local/bin/obs")]
    (if-not (fs/exists? obs-bin)
      {:available false}
      (let [crashes-raw (sh-out home obs-bin "crashes" "--since" "30d" "--edn")
            kills-raw (sh-out home obs-bin "kills" "--since" "30d" "--edn")
            crashes (try (edn/read-string crashes-raw) (catch Exception _ []))
            kills (try (edn/read-string kills-raw) (catch Exception _ {}))
            crashes-after (filterv #(>= (compare (:day %) since) 0) (or crashes []))
            kills-after (filterv #(>= (compare (:day %) since) 0) (:by-day kills))]
        {:available true
         :crashes-total (reduce + 0 (map :crashes crashes-after))
         :crashes-by-service (reduce (fn [m {:keys [service crashes]}]
                                       (update m service (fnil + 0) crashes))
                                     {} crashes-after)
         :oom-kills-total (reduce + 0 (map :kills kills-after))}))))

(defn collect [{:keys [repos workspace since]}]
  (let [repo-data (into (sorted-map)
                        (for [r repos
                              :let [p (repo-path r workspace)]
                              :when p]
                          [r (cond-> (scan-repo-static p)
                               since (assoc :since-baseline (scan-repo-jj p since)))]))]
    {:date (.toString (java.time.LocalDate/now))
     :since since
     :repos repo-data
     :obs (when since (scan-obs since))}))

(defn totals [repos-map]
  (reduce-kv
   (fn [acc _ m]
     (-> acc
         (update :test-files + (:test-files m 0))
         (update :test-loc + (:test-loc m 0))
         (update :with-redefs + (:with-redefs m 0))
         (update :with-redefs-untagged + (:with-redefs-untagged m 0))
         (update :thread-sleep + (:thread-sleep m 0))
         (update :thread-sleep-untagged + (:thread-sleep-untagged m 0))
         (update :unlinked-qnt + (count (:unlinked-qnt m)))
         (update :zig-asserts + (:zig-asserts m 0))
         (update :zig-fuzz + (:zig-fuzz m 0))
         (update :malm-files + (:malm-files m 0))
         (update :reach-claims + (:reach-claims m 0))))
   {:test-files 0 :test-loc 0 :with-redefs 0 :with-redefs-untagged 0
    :thread-sleep 0 :thread-sleep-untagged 0 :unlinked-qnt 0
    :zig-asserts 0 :zig-fuzz 0 :malm-files 0 :reach-claims 0}
   repos-map))

(defn fmt-delta [cur base]
  (let [d (- cur base)]
    (cond (pos? d) (str "+" d)
          (neg? d) (str d)
          :else "0")))

(defn print-report [cur base]
  (let [ct (totals (:repos cur))
        bt (totals (:repos base))]
    (println (format "=== Test Policy Eval (%s vs baseline %s, window since %s) ==="
                     (:date cur) (:date base) (:since cur)))
    (println)
    (println "Estate Totals:")
    (doseq [[k label good-dir]
            [[:test-loc "Test LOC" :neutral]
             [:with-redefs "with-redefs (total)" :down]
             [:with-redefs-untagged "with-redefs (untagged)" :down]
             [:thread-sleep "Thread/sleep (total)" :down]
             [:thread-sleep-untagged "Thread/sleep (untagged)" :down]
             [:unlinked-qnt "Unlinked .qnt specs" :zero]
             [:zig-asserts "Zig ReleaseSafe asserts" :up]
             [:zig-fuzz "Zig std.testing.fuzz" :up]
             [:malm-files "Malm verified modules" :up]
             [:reach-claims "Reach claims (reached!/sometimes)" :up]]]
      (let [c (get ct k 0)
            b (get bt k 0)
            status (case good-dir
                     :zero (if (zero? c) "OK" "CREEP")
                     :down (if (<= c b) "OK" "CREEP")
                     :up (if (>= c b) "OK" "DROP")
                     "-")]
        (println (format "  %-34s %6d  (base %6d, delta %6s)  [%s]" label c b (fmt-delta c b) status))))

    (println)
    (println (format "%-18s %7s %7s %6s %6s %5s %7s %7s"
                     "REPO" "TST_LOC" "DELTA" "REDEFS" "SLEEP" "QNT!" "COMMITS" "CHURN%"))
    (doseq [[r m] (:repos cur)]
      (let [bm (get-in base [:repos r] {})
            sb (:since-baseline m)
            dloc (- (:test-loc m 0) (:test-loc bm 0))]
        (println (format "%-18s %7d %7s %6d %6d %5d %7d %6d%%"
                         r (:test-loc m 0) (fmt-delta (:test-loc m 0) (:test-loc bm 0))
                         (:with-redefs m 0) (:thread-sleep m 0)
                         (count (:unlinked-qnt m))
                         (:commits sb 0) (:test-churn-pct sb 0)))))

    (let [unlinked (for [[r m] (:repos cur) q (:unlinked-qnt m)] (str r "/" q))
          suspects (for [[r m] (:repos cur)
                         nt (get-in m [:since-baseline :new-test-files])
                         :when (= :suspect-unit (:kind nt))]
                     (assoc nt :repo r))
          all-fixes (reduce (fn [acc [r m]]
                              (reduce-kv (fn [a ch xs]
                                           (update a ch into (map #(assoc % :repo r) xs)))
                                         acc (get-in m [:since-baseline :fix-commits])))
                            {:adversarial [] :live-ops [] :unit [] :unclear []}
                            (:repos cur))]
      (when (seq unlinked)
        (println "\nUnlinked .qnt specs:")
        (doseq [u unlinked] (println "  -" u)))
      (when (seq suspects)
        (println "\nSuspect new unit-test files since baseline (inspect for policy creep):")
        (doseq [{:keys [repo path loc]} suspects]
          (println (format "  - %s/%s (%dL)" repo path loc))))
      (println (format "\nFix commits since %s: adversarial=%d  live-ops=%d  unit=%d  unclear=%d"
                       (:since cur)
                       (count (:adversarial all-fixes))
                       (count (:live-ops all-fixes))
                       (count (:unit all-fixes))
                       (count (:unclear all-fixes))))
      (doseq [ch [:adversarial :live-ops :unit :unclear]
              :let [xs (get all-fixes ch)]
              :when (seq xs)]
        (println (str "  [" (name ch) "]"))
        (doseq [{:keys [repo change desc]} (take 25 xs)]
          (println (format "    %-14s %s  %s" repo change desc)))
        (when (> (count xs) 25)
          (println (format "    ... +%d more" (- (count xs) 25))))))
    (when-let [o (:obs cur)]
      (when (:available o)
        (println (format "\nHost obs since %s: crashes=%d %s  oom-kills=%d"
                         (:since cur) (:crashes-total o) (pr-str (:crashes-by-service o)) (:oom-kills-total o)))))))

(defn parse-args [args]
  (loop [xs args opts {:cmd "report" :repos tracked-repos :baseline default-baseline}]
    (if (empty? xs)
      opts
      (let [[a b & more] xs]
        (case a
          ("--help" "-h") (assoc opts :cmd "help")
          "--since" (recur more (assoc opts :since b))
          "--repos" (recur more (assoc opts :repos (str/split b #",")))
          "--baseline" (recur more (assoc opts :baseline b))
          "--workspace" (recur more (assoc opts :workspace b))
          "--out" (recur more (assoc opts :out b))
          "--edn" (recur (rest xs) (assoc opts :edn true))
          ("report" "snapshot") (recur (rest xs) (assoc opts :cmd a))
          (do (binding [*out* *err*] (println "unknown arg:" a))
              (System/exit 2)))))))

(defn -main [& args]
  (let [opts (parse-args args)]
    (case (:cmd opts)
      "help"
      (println "usage: eval.bb [report|snapshot] [--since YYYY-MM-DD] [--repos r1,r2] [--baseline PATH] [--workspace NAME] [--out PATH] [--edn]")

      "snapshot"
      (let [snap (collect (assoc opts :since nil))]
        (if-let [out (:out opts)]
          (do (fs/create-dirs (fs/parent out))
              (spit out (with-out-str (pp/pprint snap)))
              (println "wrote baseline snapshot:" out))
          (pp/pprint snap)))

      "report"
      (let [base (when (fs/exists? (:baseline opts))
                   (edn/read-string (slurp (:baseline opts))))
            since (or (:since opts) (:date base) "2026-12-19")
            cur (collect (assoc opts :since since))]
        (if (:edn opts)
          (pp/pprint {:baseline-date (:date base) :current cur})
          (print-report cur (or base {:date since :repos {}})))))))

(apply -main *command-line-args*)
