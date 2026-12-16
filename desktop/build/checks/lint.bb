#!/usr/bin/env snabb
(load-file (str (babashka.fs/parent *file*) "/common.clj"))
(require '[checks.common :as c] '[babashka.fs :as fs] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str] 'edamame.core
         '[babashka.process :as p])

(load-file (str c/root "/desktop/build/chrome-guard/chrome_guard.clj"))

;; lint.bb --hazards FILE...: only the chrome-guard hazard scan, of FILEs
;; whether tracked or not; exits 1 when it flags a line.
(when (= "--hazards" (first *command-line-args*))
  (let [hits (for [f (rest *command-line-args*) [n why] (chrome-guard/hazards (slurp f))] (str f ":" n ": " why))]
    (run! println hits)
    (System/exit (if (seq hits) 1 0))))

(def guix (or (System/getenv "GUIX") (str (fs/home) "/.config/guix/current/bin/guix")))
(def files (filter #(fs/regular-file? (str c/root "/" %)) (c/tracked-files)))

(defn first-line [f]
  (with-open [r (clojure.java.io/reader (str c/root "/" f))] (or (.readLine r) "")))

(def shell-scripts
  (->> files
       (filter #(or (re-find #"\.(sh|bash)$" %) (re-find #"^#!.*\b(sh|bash|dash|zsh|ksh)\b" (first-line %))))))

(defn run-each
  "Problems from running (cmd file) over files: [file output] where it exits non-zero."
  [cmd fs]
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


(defn checkout-recipes
  "What loading the modules reads beyond this repo: checkouts.lock, whose pins
  name the recipes (T463), and each dev override (checkout-dir VAR set) with
  the sha of its guix.scm. They belong in the scheme stamp: a moved pin or an
  edited live recipe must fail lint, not hide behind an older pass."
  []
  (let [lock (fs/path c/root "checkouts.lock")]
    (into [(when (fs/exists? lock) (c/sha256 (fs/read-all-bytes lock)))]
          (->> (fs/glob (str c/root "/modules") "**.scm")
               (mapcat #(re-seq #"\(checkout-dir\s+\"([A-Z_]+)\"" (slurp (str %))))
               (keep (fn [[_ var]] (System/getenv var)))
               distinct sort
               (mapv (fn [dir] (let [f (fs/path dir "guix.scm")]
                                 [dir (when (fs/exists? f) (c/sha256 (fs/read-all-bytes f)))])))))))

(defn scheme-problems []
  (let [scm (sort (filter #(str/ends-with? % ".scm") files))
        key (apply c/sha256 (str (fs/real-path guix)) (slurp (str c/root "/desktop/build/checks/scheme.scm"))
                   (pr-str (checkout-recipes))
                   (mapcat (fn [f] [f (c/sha256 (fs/read-all-bytes (str c/root "/" f)))])
                           (sort (distinct (concat scm (filter #(str/starts-with? % "modules/") files))))))
        name (str "scheme-" key)
        stamp (c/stamp-path name)]
    (when-not (fs/exists? stamp)
      (let [{:keys [exit out err]} (apply c/sh guix "repl" "-L" "modules" "--" "desktop/build/checks/scheme.scm" scm)]
        (if (zero? exit)
          (do (c/write-stamp! name "scheme-" 20) nil)
          [(str/trim (str err out))])))))

(defn rule-test-problems
  "The tests checks.edn rules list under :lint, each in a plain shell's
  environment, all at once. A test reruns only when its command, its rules or a
  tracked file they cover changed since it last passed; make test shares the stamp."
  []
  (let [rules (c/rules)
        run (fn [cmd]
              (let [stamp (c/command-stamp rules files cmd)]
                (when-not (fs/exists? (c/stamp-path stamp))
                  (let [{:keys [exit out err]} (c/sh {:env (c/hermetic-env)} "sh" "-c" cmd)]
                    (if (zero? exit)
                      (do (c/write-stamp! stamp "test-" 200) nil)
                      (str cmd " failed:\n" (str/join "\n" (take-last 30 (c/lines (str out err))))))))))]
    (->> (distinct (mapcat :lint rules)) (mapv #(future (run %))) (keep deref) doall)))

(defn pbt-coverage-problems
  "Each file a property suite names (desktop/build/pbt/suites.edn) is covered by
  the pbt rule, whose :lint runs the guard on them (T231)."
  []
  (let [suites (edn/read-string (slurp (str c/root "/desktop/build/pbt/suites.edn")))
        pbt (some #(when (= "pbt" (:name %)) %) (c/rules))]
    (for [f (sort (distinct (mapcat #(concat (:generators %) (:properties %)) (vals suites))))
          :when (not-any? #((c/matcher %) f) (:paths pbt))]
      (str "desktop/build/pbt/suites.edn names " f ", which checks.edn rule pbt does not cover"))))

(defn ext-reload-problems
  "Each extension ext-reload serves must reload itself when its manifest.json changed: ext-reload's disable and
  enable keep the manifest Chrome first loaded, so without it a new command never gets its key (T197's Cmd+T)."
  []
  (for [ext (sort (distinct (keep #(second (re-find #"^desktop/build/chrome/([^/]+)/bb\.edn$" %)) files)))
        :let [dir (str "desktop/build/chrome/" ext "/")]
        :when (some #{(str dir "ext/manifest.json")} files)
        :when (not-any? #(let [s (slurp (str c/root "/" %))]
                           (and (str/includes? s "(reread-manifest!)") (str/includes? s "\"manifest.json\"")
                                (str/includes? s "js/chrome.runtime.reload")))
                        (filter #(and (str/starts-with? % (str dir "src/")) (re-find #"\.clj[sc]?$" %)) files))]
   (str dir ": its background never calls reread-manifest! (see vimium-cljs bg/main.cljs),"
        " so after ext-reload Chrome keeps running its old manifest.json")))

(defn hazard-problems
  "Code that could close the person's own Chrome or a window of their segel
  (T263): segel ctl window closes, signals sent to Chrome by its
  name, stopping Flatpak apps. desktop/build/chrome-guard/chrome_guard.clj has
  the rules."
  []
  (for [f files :when (chrome-guard/hazard-file? f)
        [n why] (chrome-guard/hazards (slurp (str c/root "/" f)))]
    (str f ":" n ": " why " (or say why it is safe: chrome-guard: ok, ...)")))

(defn build-output-problems
  "Tracked files that the ignore rules (.gitignore, and the global
  ~/.config/git/ignore when HOME has it) call build output: jj snapshots them
  when it runs without the global ignore file (T393)."
  []
  (let [{:keys [exit out err]} (c/sh {:in (str/join "\n" (c/tracked-files))}
                                     "git" "check-ignore" "--no-index" "--stdin" "-v")]
    (case exit
      1 nil
      0 (for [[_ src path] (re-seq #"(?m)^([^\t]+)\t(.+)$" out)]
          (str path ": tracked, yet ignored by " src "; jj file untrack it (and delete it if it is build output)"))
      [(str "git check-ignore failed: " (str/trim (str out err)))])))

(def steps
  [["scheme" scheme-problems]
   ["build-output" build-output-problems]
   ["hazards" hazard-problems]
   ["ext-reload" ext-reload-problems]
   ["tests" rule-test-problems]
   ["pbt" pbt-coverage-problems]
   ;; T447: the files gen.bb writes from the design tokens are not stale.
   ["design" #(let [{:keys [exit out err]} (c/sh "snabb" "desktop/build/design/gen.bb" "--check")]
                 (when-not (zero? exit) [(str/trim (str out err))]))]
   ["stow" #(let [{:keys [exit out err]} (c/sh "snabb" "desktop/stow-home" "--check")]
               (when-not (zero? exit) [(str/trim (str out err))]))]
   ["babashka" #(parse-each (fn [s] (edamame.core/parse-string-all s {:all true :auto-resolve name :readers (fn [_] identity)}))
                            (filter (fn [f] (or (str/ends-with? f ".bb") (re-find #"^#!.*\b(bb|snabb)\b" (first-line f)))) files))]
   ;; T413: every snabb script analysed, so an unresolved symbol fails here, not at run time.
   ["resolve" #(let [{:keys [exit out err]} (c/sh "snabb" "desktop/build/checks/resolve.bb")]
                  (when-not (zero? exit) (remove str/blank? (str/split-lines (str out err)))))]
   ["no-shell" #(for [f shell-scripts] (str f ": shell script; write it for snabb (#!/usr/bin/env snabb)"))]
   ;; T404: no Python and no bb, but what .snabb-only allows (desktop/bin/snabb-only).
   ["snabb-only" #(let [{:keys [exit out err]} (p/sh {:continue true :dir c/root} "desktop/bin/snabb-only")]
                     (when-not (zero? exit) (remove str/blank? (str/split-lines (str out err)))))]
   ["json" #(parse-each (fn [s] ; parse-string ignores text after the first value
                         (let [vs (doall (json/parsed-seq (java.io.StringReader. s)))]
                           (when (not= 1 (count vs)) (throw (Exception. (str (count vs) " top-level values"))))))
                       (filter (fn [f] (str/ends-with? f ".json")) files))]
   ["edn" #(parse-each (fn [s] (edn/read-string {:default tagged-literal} (str "[" s "]")))
                       (filter (fn [f] (str/ends-with? f ".edn")) files))]
   ["parinfer" #(let [{:keys [exit out err]} (c/sh "snabb" "desktop/build/checks/parinfer.bb")]
                   (when-not (zero? exit) [(str/trim (str out err))]))]
   ["makefile" c/makefile-problems]
   ["checks.edn" #(c/rule-problems files)]])

;; Every step runs at once, but the tests (chrome's rebuild each extension's
;; tracked ext/) start after the steps that read tracked files: they
;; would otherwise read a file deleted mid-rebuild (FileNotFoundException).
(def ^:private reads-tree
  #{"babashka" "no-shell" "json" "edn" "hazards" "resolve" "parinfer"
    "snabb-only" "ext-reload" "scheme" "build-output" "design"})

(let [readers (into {} (for [[n f] steps :when (reads-tree n)] [n (future (doall (f)))]))
      start (fn [[n f]] [n (or (readers n)
                               (future (when (= n "tests") (run! deref (vals readers)))
                                       (doall (f))))])
      results (->> steps (mapv start) (mapv (fn [[n f]] [n @f])))
      failed (filter (comp seq second) results)]
  (doseq [[n problems] results]
    (println (format "%-10s %s" n (if (seq problems) "FAIL" "ok")))
    (doseq [p problems] (println (str "  " (str/replace p "\n" "\n  ")))))
  (System/exit (if (seq failed) 1 0)))
