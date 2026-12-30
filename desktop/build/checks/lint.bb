#!/usr/bin/env snabb
(load-file (str (babashka.fs/parent *file*) "/common.clj"))
(require '[checks.common :as c] '[babashka.fs :as fs] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str] 'edamame.core
         '[babashka.process :as p])

(load-file (str c/root "/desktop/build/chrome-guard/chrome_guard.clj"))
(load-file (str c/root "/desktop/build/checks/live_paths.clj"))
(load-file (str c/root "/desktop/build/checks/repo_rules.clj"))
(load-file (str c/root "/desktop/build/checks/metadata_sync.clj"))
(load-file (str c/root "/desktop/build/checks/test_hygiene.clj"))
(load-file (str c/root "/desktop/lib/snabb_only.clj"))
(load-file (str c/root "/desktop/lib/builder.clj"))

(when (= "--hazards" (first *command-line-args*))
  (let [hits (for [f (rest *command-line-args*) [n why] (chrome-guard/hazards (slurp f))] (str f ":" n ": " why))]
    (run! println hits)
    (System/exit (if (seq hits) 1 0))))

(def guix (or (System/getenv "GUIX") (str (fs/home) "/.config/guix/current/bin/guix")))
(def changed-arg-files
  (when (= "--changed" (first *command-line-args*))
    (->> (rest *command-line-args*)
         (remove #(or (str/blank? %) (str/starts-with? % "projects/")))
         (filter #(fs/regular-file? (str c/root "/" %)))
         distinct
         vec)))

(def all-files (remove #(str/starts-with? % "projects/")
                       (filter #(fs/regular-file? (str c/root "/" %)) (c/tracked-files))))

(def files (if changed-arg-files changed-arg-files all-files))

(defn any-changed? [pred]
  (or (nil? changed-arg-files) (boolean (some pred changed-arg-files))))

(defn first-line [f]
  (with-open [r (clojure.java.io/reader (str c/root "/" f))] (or (.readLine r) "")))

(def shell-scripts
  (->> files
       (filter #(or (re-find #"\.(sh|bash)$" %) (re-find #"^#!.*\b(sh|bash|dash|zsh|ksh)\b" (first-line %))))))

(defn run-each [cmd fs]
  (for [f fs
        :let [{:keys [exit out err]} (apply c/sh (cmd f))]
        :when (not (zero? exit))]
    (str f ": " (str/trim (str out err)))))

(defn parse-each [parse fs]
  (for [f fs
        :let [problem (try (parse (slurp (str c/root "/" f))) nil
                           (catch Exception e (.getMessage e)))]
        :when problem]
    (str f ": " problem)))

(defn checkout-recipes []
  (let [lock (fs/path c/root "checkouts.lock")
        pins (fs/path c/root "pins.lock")]
    (into [(when (fs/exists? lock) (c/sha256 (fs/read-all-bytes lock)))
           (when (fs/exists? pins) (c/sha256 (fs/read-all-bytes pins)))]
          (->> (fs/glob (str c/root "/modules") "**.scm")
               (mapcat #(re-seq #"\(checkout-dir\s+\"([A-Z_]+)\"" (slurp (str %))))
               (keep (fn [[_ var]] (System/getenv var)))
               distinct sort
               (mapv (fn [dir] (let [f (fs/path dir "guix.scm")]
                                 [dir (when (fs/exists? f) (c/sha256 (fs/read-all-bytes f)))])))))))

(def scheme-args ["repl" "-L" "modules" "--" "desktop/build/checks/scheme.scm"])

(def builder-scheme-script
  "Run by the builder's bash with the guix binary and then its arguments, the
  tracked files as a tar.gz on stdin."
  "guix=$1; shift
[ -x \"$guix\" ] || { echo 'no such guix on the builder' >&2; exit 75; }
avail=$(awk '/^MemAvailable:/ {print int($2 / 1024)}' /proc/meminfo)
[ \"$avail\" -ge 2000 ] || { echo \"$avail MB memory available\" >&2; exit 75; }
dir=$(mktemp -d /tmp/lint-scheme.XXXXXX) || exit 75
trap 'rm -rf \"$dir\"' EXIT
tar -xz -C \"$dir\" && cd \"$dir\" && TMPDIR=\"$dir\" timeout 300 nice -n 10 \"$guix\" \"$@\"")

(defn scheme-passes-on-builder?
  "True when guix-builder compiled SCM, the same files with the same guix, without a
  problem. Anything else is for the laptop to judge, as are recipes from checkouts
  the environment names, which only it has."
  [scm]
  (let [profile (fs/path (fs/home) ".config/guix/current")
        same-guix (when (and (nil? (System/getenv "GUIX")) (fs/exists? profile) (empty? (drop 2 (checkout-recipes))))
                    (str (fs/real-path profile) "/bin/guix"))]
    (boolean
     (when same-guix
       (let [quoted (str/join " " (map #(str "'" (str/replace % "'" "'\\''") "'")
                                       (concat ["bash" "--norc" "-c" builder-scheme-script "lint-scheme" same-guix] scheme-args scm)))
             tracked (filter #(fs/exists? (str c/root "/" %) {:nofollow-links true}) (c/tracked-files))
             {:keys [exit out err]} (apply c/sh {:in (str/join "\n" tracked)}
                                           "bash" "-o" "pipefail" "-c"
                                           "tar -cz --no-recursion -T - | timeout 420 \"$@\"" "lint-scheme"
                                           (builder/ssh builder/deploy-key "root" quoted))
             passed? (and (zero? exit) (str/includes? out (str "compiled " (count scm) " file(s), 0 with problems")))]
         (when-not passed?
           (binding [*out* *err*]
             (println (str "lint: no Scheme pass from guix-builder (exit " exit "), so the laptop compiles it: "
                           (or (last (c/lines (str out "\n" err))) "no answer")))))
         passed?)))))

(defn scheme-problems []
  (when (any-changed? #(or (str/ends-with? % ".scm")
                           (str/starts-with? % "modules/")
                           (#{"checkouts.lock" "pins.lock" "desktop/build/checks/scheme.scm"} %)))
    (let [scm (sort (filter #(str/ends-with? % ".scm") all-files))
          key (apply c/sha256 (str (fs/real-path guix)) (slurp (str c/root "/desktop/build/checks/scheme.scm"))
                     (pr-str (checkout-recipes))
                     (mapcat (fn [f] [f (c/sha256 (fs/read-all-bytes (str c/root "/" f)))])
                             (sort (distinct (concat scm (filter #(str/starts-with? % "modules/") all-files))))))
          name (str "scheme-" key)
          stamp (c/stamp-path name)]
      (when-not (fs/exists? stamp)
        (let [{:keys [exit out err]} (if (scheme-passes-on-builder? scm)
                                       {:exit 0}
                                       (apply c/sh guix (concat scheme-args scm)))]
          (if (zero? exit)
            (do (c/write-stamp! name "scheme-" 20) nil)
            [(str/trim (str err out))]))))))

(defn rule-test-problems []
  (let [rules (c/rules)
        active-rules (if changed-arg-files
                       (filter (fn [{:keys [paths]}]
                                 (some (fn [p] (some #((c/matcher %) p) paths)) changed-arg-files))
                               rules)
                       rules)
        run (fn [cmd]
              (let [stamp (c/command-stamp rules all-files cmd)]
                (when-not (fs/exists? (c/stamp-path stamp))
                  (let [{:keys [exit out err]} (c/sh {:env (c/hermetic-env)} "sh" "-c" cmd)]
                    (if (zero? exit)
                      (do (c/write-stamp! stamp "test-" 200) nil)
                      (str cmd " failed:\n" (str/join "\n" (take-last 30 (c/lines (str out err))))))))))]
    (->> (distinct (mapcat :lint active-rules)) (mapv #(future (run %))) (keep deref) doall)))

(defn pbt-coverage-problems []
  (when (any-changed? #(#{"desktop/build/pbt/suites.edn" "desktop/build/checks/checks.edn"} %))
    (let [suites (edn/read-string (slurp (str c/root "/desktop/build/pbt/suites.edn")))
          pbt (some #(when (= "pbt" (:name %)) %) (c/rules))]
      (for [f (sort (distinct (mapcat #(concat (:generators %) (:properties %)) (vals suites))))
            :when (not-any? #((c/matcher %) f) (:paths pbt))]
        (str "desktop/build/pbt/suites.edn names " f ", which checks.edn rule pbt does not cover")))))

(defn ext-reload-problems []
  (when (any-changed? #(str/starts-with? % "desktop/build/chrome/"))
    (for [ext (sort (distinct (keep #(second (re-find #"^desktop/build/chrome/([^/]+)/bb\.edn$" %)) all-files)))
          :let [dir (str "desktop/build/chrome/" ext "/")]
          :when (some #{(str dir "ext/manifest.json")} all-files)
          :when (not-any? #(let [s (slurp (str c/root "/" %))]
                             (and (str/includes? s "(reread-manifest!)") (str/includes? s "\"manifest.json\"")
                                  (str/includes? s "js/chrome.runtime.reload")))
                          (filter #(and (str/starts-with? % (str dir "src/")) (re-find #"\.clj[sc]?$" %)) all-files))]
     (str dir ": its background never calls reread-manifest! (see vimium-cljs bg/main.cljs),"
          " so after ext-reload Chrome keeps running its old manifest.json"))))

(defn hazard-problems []
  (for [f files :when (chrome-guard/hazard-file? f)
        [n why] (chrome-guard/hazards (slurp (str c/root "/" f)))]
    (str f ":" n ": " why " (or say why it is safe: chrome-guard: ok, ...)")))

(defn orphaned-qnt-problems []
  (when (any-changed? #(or (str/ends-with? % ".qnt")
                           (re-find #"(?:^|/)(?:checks|bb|suites)\.edn$" %)
                           (re-find #"(?:^|/)BUILD\.bazel$" %)
                           (= "Makefile" %)))
    (let [tracked (filter #(fs/regular-file? (str c/root "/" %)) (c/tracked-files))
          qnts (filter #(and (str/ends-with? % ".qnt")
                             (not (re-find #"^docs/|(?:^|/)test/(?:.*/)?fixtures/" %)))
                       tracked)
          refs (filter #(or (re-find #"(?:^|/)(?:checks|bb|suites)\.edn$" %)
                            (re-find #"(?:^|/)BUILD\.bazel$" %)
                            (re-find #"(?:^|/)Makefile$" %)
                            (re-find #"(?:^|/)(?:verify|check)[^/]*\.(?:bb|clj|cljs)$" %))
                       tracked)
          ref-texts (mapv (fn [r] [r (slurp (str c/root "/" r))]) refs)
          qnt-texts (into {} (for [q qnts] [q (slurp (str c/root "/" q))]))
          direct? (fn [q]
                    (let [q-name (str (fs/file-name q))
                          q-dir (str (fs/parent q))]
                      (boolean
                       (some (fn [[r txt]]
                               (or (str/includes? txt q)
                                   (and (or (= (str (fs/parent r)) q-dir)
                                            (str/starts-with? q-dir (str (fs/parent r) "/"))
                                            (str/starts-with? r "desktop/build/checks/"))
                                        (str/includes? txt q-name))))
                             ref-texts))))
          imported-by (fn [q]
                        (let [dir (str (fs/parent q))
                              txt (get qnt-texts q "")]
                          (for [[_ target] (re-seq #"from\s+\"([^\"]+)\"" txt)
                                :let [clean (str/replace target #"^\./" "")
                                      fname (if (str/ends-with? clean ".qnt") clean (str clean ".qnt"))
                                      cand (if (or (str/blank? dir) (= "." dir)) fname (str dir "/" fname))]
                                :when (contains? qnt-texts cand)]
                            cand)))
          reachable (loop [seen (set (filter direct? qnts))
                           queue (vec seen)]
                      (if (empty? queue)
                        seen
                        (let [cur (peek queue)
                              nxt (remove seen (imported-by cur))]
                          (recur (into seen nxt) (into (pop queue) nxt)))))]
      (for [q (sort (remove reachable qnts))]
        (str q ": orphaned .qnt spec; reference it from BUILD.bazel, checks.edn, bb.edn, or a verification script")))))

(defn test-hygiene-problems []
  (concat
   (for [f (sort files)
         :when (or (checks.test-hygiene/test-file? f)
                   (checks.test-hygiene/harness-file? f)
                   (checks.test-hygiene/build-file? f))
         [n why] (checks.test-hygiene/problems f (slurp (str c/root "/" f)))]
     (str f ":" n ": " why))
   (orphaned-qnt-problems)))

(defn build-output-problems []
  (when (seq files)
    (let [git-dir (cond
                    (fs/exists? (fs/path c/root ".git")) nil
                    (fs/exists? (fs/path c/root ".jj/repo/store/git")) (str (fs/path c/root ".jj/repo/store/git"))
                    :else nil)
          cmd (cond-> ["git"]
                git-dir (into [(str "--git-dir=" git-dir) (str "--work-tree=" c/root)])
                true (into ["check-ignore" "--no-index" "--stdin" "-v"]))
          {:keys [exit out err]} (apply c/sh {:in (str/join "\n" (if changed-arg-files files (c/tracked-files)))} cmd)]
      (case exit
        1 nil
        0 (for [[_ src path] (re-seq #"(?m)^([^\t]+)\t(.+)$" out)]
            (str path ": tracked, yet ignored by " src "; jj file untrack it (and delete it if it is build output)"))
        [(str "git check-ignore failed: " (str/trim (str out err)))]))))

(def steps
  [["scheme" scheme-problems]
   ["build-output" build-output-problems]
   ["hazards" hazard-problems]
   ["live-paths" #(let [probs (checks.live-paths/problems (into {} (for [f files] [f [(first-line f) (fn [] (slurp (str c/root "/" f)))]])))]
                    (if (and changed-arg-files (not (some #{"desktop/build/checks/live_paths.clj"} changed-arg-files)))
                      (remove (fn [p] (str/includes? p ", which no tracked file matches;")) probs)
                      probs))]
   ["test-hygiene" test-hygiene-problems]
   ["ext-reload" ext-reload-problems]
   ["tests" rule-test-problems]
   ["pbt" pbt-coverage-problems]
   ["design" #(when (any-changed? (fn [f] (or (str/starts-with? f "desktop/build/design/")
                                              (str/starts-with? f "desktop/configs/"))))
                (let [{:keys [exit out err]} (c/sh "snabb" "desktop/build/design/gen.bb" "--check")]
                  (when-not (zero? exit) [(str/trim (str out err))])))]
   ["stow" #(when (any-changed? (fn [f] (or (= "desktop/stow-home" f)
                                            (str/starts-with? f "desktop/configs/"))))
              (let [{:keys [exit out err]} (c/sh "snabb" "desktop/stow-home" "--check")]
                (when-not (zero? exit) [(str/trim (str out err))])))]
   ["babashka" #(parse-each (fn [s] (edamame.core/parse-string-all s {:all true :auto-resolve name :readers (fn [_] identity)}))
                            (filter (fn [f] (or (str/ends-with? f ".bb") (re-find #"^#!.*\b(bb|snabb)\b" (first-line f)))) files))]
   ["resolve" #(when (any-changed? (fn [f] (or (str/starts-with? f "desktop/build/checks/")
                                               (str/starts-with? f "desktop/bin/")
                                               (str/starts-with? f "desktop/lib/"))))
                 (let [{:keys [exit out err]} (c/sh "snabb" "desktop/build/checks/resolve.bb")]
                   (when-not (zero? exit) (remove str/blank? (str/split-lines (str out err))))))]
   ["no-shell" #(for [f shell-scripts] (str f ": shell script; write it for snabb (#!/usr/bin/env snabb)"))]
   ["snabb-only" #(if changed-arg-files
                    (when-let [fs (seq (remove (fn [f] (re-find #"\.(png|jpg|svg|woff2|ttf|otf|pdf|html)$" f)) changed-arg-files))]
                      (vec (snabb-only/render (snabb-only/findings-for-files c/root fs))))
                    (let [{:keys [exit out err]} (p/sh {:continue true :dir c/root} "desktop/bin/snabb-only")]
                      (when-not (zero? exit) (remove str/blank? (str/split-lines (str out err))))))]
   ["json" #(parse-each (fn [s] ; parse-string ignores text after the first value
                         (let [vs (doall (json/parsed-seq (java.io.StringReader. s)))]
                           (when (not= 1 (count vs)) (throw (Exception. (str (count vs) " top-level values"))))))
                       (filter (fn [f] (str/ends-with? f ".json")) files))]
   ["edn" #(parse-each (fn [s] (edn/read-string {:default tagged-literal} (str "[" s "]")))
                       (filter (fn [f] (str/ends-with? f ".edn")) files))]
   ["parinfer" #(let [lisp-files (if changed-arg-files
                                   (filter (fn [f] (or (re-find #"\.(clj[sc]?|bb|edn|scm|el|fnl|kbd)$" f)
                                                       (re-find #"^#!.*\b(bb|snabb)\b" (first-line f))))
                                           changed-arg-files)
                                   nil)]
                  (when (or (nil? changed-arg-files) (seq lisp-files))
                    (let [argv (if changed-arg-files
                                 (into ["snabb" "desktop/build/checks/parinfer.bb"] lisp-files)
                                 ["snabb" "desktop/build/checks/parinfer.bb" "--exclude" "projects/"])
                          {:keys [exit out err]} (apply c/sh argv)]
                      (when-not (zero? exit) [(str/trim (str out err))]))))]
   ["makefile" #(when (any-changed? (fn [f] (#{"Makefile" "AGENTS.md" "desktop/build/checks/checks.edn" "docs/make-commands.html"} f)))
                  (c/makefile-problems))]
   ["checks.edn" #(when (any-changed? (fn [f] (= "desktop/build/checks/checks.edn" f)))
                    ;; all-files leaves out projects/, which rules may name.
                    (c/rule-problems (c/tracked-files)))]
   ["uncovered" #(let [target (if (or (nil? changed-arg-files)
                                      (some #{"desktop/build/checks/checks.edn"} changed-arg-files))
                                all-files
                                files)]
                   (for [f (c/uncovered-code target)]
                     (str f ": no rule in desktop/build/checks/checks.edn covers this file; "
                          "add its path to an existing rule or create one")))]
   ["repo-rules" #(checks.repo-rules/problems files)]
   ["metadata-sync" #(when (any-changed? (fn [f] (or (str/ends-with? f ".scm")
                                                     (str/ends-with? f ".zig")
                                                     (str/ends-with? f "build.zig.zon")
                                                     (str/ends-with? f "BUILD.bazel")
                                                     (str/ends-with? f "sqlite.clj")
                                                     (#{"MODULE.bazel" "pins.lock"} f)
                                                     (str/starts-with? f "desktop/build/checks/"))))
                       (checks.metadata-sync/problems c/root (c/tracked-files)))]])

(def ^:private reads-tree
  #{"babashka" "no-shell" "json" "edn" "hazards" "live-paths" "test-hygiene" "resolve" "parinfer"
    "snabb-only" "ext-reload" "scheme" "build-output" "design" "repo-rules" "metadata-sync"})

(let [readers (into {} (for [[n f] steps :when (reads-tree n)] [n (future (doall (f)))]))
      start (fn [[n f]] [n (or (readers n)
                               (future (when (= n "tests") (run! deref (vals readers)))
                                       (doall (f))))])
      results (->> steps (mapv start) (mapv (fn [[n f]] [n @f])))
      failed (filter (comp seq second) results)]
  (doseq [[n problems] results]
    (println (format "%-12s %s" n (if (seq problems) "FAIL" "ok")))
    (doseq [p problems] (println (str "  " (str/replace p "\n" "\n  ")))))
  (System/exit (if (seq failed) 1 0)))
