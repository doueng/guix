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

(defn makefile-problems []
  (let [mk (slurp (str c/root "/Makefile"))
        phony (-> (re-find #"(?s)\.PHONY:(.*?)(?<!\\)\n" mk) second
                  (str/replace "\\" " ") str/trim (str/split #"\s+") set)
        help (set (map second (re-seq #"@echo '([a-z0-9-]+) " mk)))
        targets (c/make-targets)
        agents (slurp (str c/root "/AGENTS.md"))
        cmds (concat (map second (re-seq #"`(make [a-z0-9-]+)" agents))
                     (mapcat #(concat (:checks %) (:slow %)) (c/rules)))]
    (concat
     (for [t (sort (disj phony "help")) :when (not (help t))]
       (str "Makefile: .PHONY target " t " has no line in make help"))
     (for [t (sort (remove phony (filter help targets)))]
       (str "Makefile: " t " is in make help but not .PHONY"))
     (for [t (sort (remove targets (into phony help)))]
       (str "Makefile: " t " is in .PHONY or make help but has no rule"))
     (for [cmd (distinct cmds)
           :let [t (c/make-target-of cmd)]
           :when (and t (not (targets t)))]
       (str "`" cmd "` names a missing Makefile target")))))

(defn rule-problems []
  (for [{:keys [name paths]} (c/rules)
        glob paths
        :when (not-any? (c/matcher glob) files)]
    (str "checks.edn rule " name ": " glob " matches no tracked file")))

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

(defn tested
  "A problem naming WHAT when test command ARGV, run with options OPTS, fails, or
  nil. It reruns only when a file in OWN changed since it last passed; the stamp is
  PREFIX-sha256(SEED, OWN)."
  [what prefix seed own opts argv]
  (let [name (str prefix "-" (c/files-key seed own))
        stamp (c/stamp-path name)]
    (when-not (fs/exists? stamp)
      (let [{:keys [exit out err]} (apply c/sh opts argv)]
        (if (zero? exit)
          (do (c/write-stamp! name (str prefix "-") 20) nil)
          (str what " failed:\n" (str/join "\n" (take-last 30 (c/lines (str out err))))))))))

(defn chrome-problems []
  (let [exts (sort (distinct (keep #(second (re-find #"^desktop/build/chrome/([^/]+)/bb\.edn$" %)) files)))]
    (doall
     (for [ext exts
           :let [dir (str "desktop/build/chrome/" ext "/")
                 problem (tested (str dir " bb test") "chrome" ext (filter #(str/starts-with? % dir) files)
                                 {:dir (str c/root "/" dir)} ["snabb" "test"])]
           :when problem]
       problem))))

(defn view-problems []
  (keep identity [(tested "snabb desktop/build/view/test.bb" "view" "view" (filter #(or (= % "desktop/bin/view") (str/starts-with? % "desktop/build/view/")) files)
                          {:dir c/root} ["snabb" "desktop/build/view/test.bb"])]))

(defn rexmux-file? [f]
  (or (= "desktop/configs/brygga/config.edn" f)
      (and (str/starts-with? f "desktop/build/rexmux/") (re-find #"\.(clj|edn|json|ndjson)$" f))))

(defn rexmux-problems []
  (keep identity [(tested "desktop/build/rexmux: snabb test" "rexmux" "rexmux" (filter rexmux-file? files)
                          {:dir (str c/root "/desktop/build/rexmux")} ["snabb" "test"])]))

(defn brygga-file? [f]
  (or (#{"desktop/bin/brygga" "desktop/bin/mux-terminal" "desktop/bin/mux-tab" "desktop/lib/mux.clj"} f)
      (and (str/starts-with? f "desktop/build/rexmux/src/") (str/ends-with? f ".clj"))
      (and (str/starts-with? f "desktop/build/brygga/") (re-find #"\.(clj|edn)$" f))))

(defn brygga-problems []
  (keep identity [(tested "desktop/build/brygga: snabb test" "brygga" "brygga" (filter brygga-file? files)
                          {:dir (str c/root "/desktop/build/brygga")} ["snabb" "test"])]))

(defn stale-problems
  "make status's rules and collector on made-up profiles and processes (T218)."
  []
  (keep identity [(tested "snabb desktop/build/stale/test.bb" "stale" "stale"
                          (filter #(or (= % "desktop/bin/stale") (= % "desktop/lib/stale.clj")
                                       (str/starts-with? % "desktop/lib/stale/") (str/starts-with? % "desktop/build/stale/"))
                                  files)
                          {:dir c/root} ["snabb" "desktop/build/stale/test.bb"])]))

(defn pbt-problems
  "The property suites (T231): generators apart from properties, and no
  agent round in a ledger that changed a property (desktop/build/pbt, bb guard)."
  []
  (let [suites (edn/read-string (slurp (str c/root "/desktop/build/pbt/suites.edn")))
        named (set (mapcat #(concat (:generators %) (:properties %)) (vals suites)))]
    (keep identity [(tested "desktop/build/pbt: snabb guard" "pbt" "guard"
                            (filter #(or (str/starts-with? % "desktop/build/pbt/") (named %)) files)
                            {:dir (str c/root "/desktop/build/pbt")} ["snabb" "guard"])])))

(defn keybindings-file? [f]
  (or (#{"desktop/bin/keyleader" "desktop/bin/palette" "desktop/bin/keyguide" "desktop/lib/picker.clj" "desktop/lib/segel_ipc.clj"} f)
      (re-find #"^desktop/(configs/keybindings|build/keybindings|build/rexmux/src)/" f)))

(defn keybindings-problems
  "The Cmd+Space launcher and Alt+Space tests (T208): the leader grammar, the
  launcher's rows and runners. desktop/build/keybindings/check.bb runs these and more."
  []
  (let [own (filter keybindings-file? files)]
    (keep identity
          (concat
           (for [t ["leader-test" "palette-test" "review-test"]]
             (tested (str "desktop/build/keybindings/" t ".clj") "keybindings" t own
                     ;; Run as from a plain shell, even inside Rex; the tests set each context themselves.
                     {:dir c/root :env (c/hermetic-env {"KEYLOG_FILE" "/dev/null"
                                                          ;; This checkout's registries, not the ones ~/.config links to.
                                                          "KEYGUIDE_CONFIG" "desktop/configs/keybindings/bindings.edn"
                                                          "KEYLEADER_CONFIG" "desktop/configs/keybindings/leader.edn"})} ["snabb" (str "desktop/build/keybindings/" t ".clj")]))
           [(tested "snabb desktop/build/keybindings/generate.bb --check" "keybindings" "generate" own
                    {:dir c/root} ["snabb" "desktop/build/keybindings/generate.bb" "--check"])]))))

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
   ["chrome" chrome-problems]
   ["ext-reload" ext-reload-problems]
   ["view" view-problems]
   ["rexmux" rexmux-problems]
   ["brygga" brygga-problems]
   ["stale" stale-problems]
   ["pbt" pbt-problems]
   ["keybindings" keybindings-problems]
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
   ["makefile" makefile-problems]
   ["checks.edn" rule-problems]])

;; Every step runs at once, but chrome's tests rebuild each extension's
;; tracked ext/, so it starts after the steps that read tracked files: they
;; would otherwise read a file deleted mid-rebuild (FileNotFoundException).
(def ^:private reads-tree #{"babashka" "no-shell" "json" "edn" "hazards"})

(let [readers (into {} (for [[n f] steps :when (reads-tree n)] [n (future (doall (f)))]))
      start (fn [[n f]] [n (or (readers n)
                               (future (when (= n "chrome") (run! deref (vals readers)))
                                       (doall (f))))])
      results (->> steps (mapv start) (mapv (fn [[n f]] [n @f])))
      failed (filter (comp seq second) results)]
  (doseq [[n problems] results]
    (println (format "%-10s %s" n (if (seq problems) "FAIL" "ok")))
    (doseq [p problems] (println (str "  " (str/replace p "\n" "\n  ")))))
  (System/exit (if (seq failed) 1 0)))
