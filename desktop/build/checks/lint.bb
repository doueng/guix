#!/usr/bin/env snabb
(load-file (str (babashka.fs/parent *file*) "/common.clj"))
(require '[checks.common :as c] '[babashka.fs :as fs] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str] 'edamame.core
         '[babashka.process :as p])

(load-file (str c/root "/desktop/build/chrome-guard/chrome_guard.clj"))
(load-file (str c/root "/desktop/build/checks/live_paths.clj"))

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

(defn rule-test-problems []
  (let [rules (c/rules)
        run (fn [cmd]
              (let [stamp (c/command-stamp rules files cmd)]
                (when-not (fs/exists? (c/stamp-path stamp))
                  (let [{:keys [exit out err]} (c/sh {:env (c/hermetic-env)} "sh" "-c" cmd)]
                    (if (zero? exit)
                      (do (c/write-stamp! stamp "test-" 200) nil)
                      (str cmd " failed:\n" (str/join "\n" (take-last 30 (c/lines (str out err))))))))))]
    (->> (distinct (mapcat :lint rules)) (mapv #(future (run %))) (keep deref) doall)))

(defn pbt-coverage-problems []
  (let [suites (edn/read-string (slurp (str c/root "/desktop/build/pbt/suites.edn")))
        pbt (some #(when (= "pbt" (:name %)) %) (c/rules))]
    (for [f (sort (distinct (mapcat #(concat (:generators %) (:properties %)) (vals suites))))
          :when (not-any? #((c/matcher %) f) (:paths pbt))]
      (str "desktop/build/pbt/suites.edn names " f ", which checks.edn rule pbt does not cover"))))

(defn ext-reload-problems []
  (for [ext (sort (distinct (keep #(second (re-find #"^desktop/build/chrome/([^/]+)/bb\.edn$" %)) files)))
        :let [dir (str "desktop/build/chrome/" ext "/")]
        :when (some #{(str dir "ext/manifest.json")} files)
        :when (not-any? #(let [s (slurp (str c/root "/" %))]
                           (and (str/includes? s "(reread-manifest!)") (str/includes? s "\"manifest.json\"")
                                (str/includes? s "js/chrome.runtime.reload")))
                        (filter #(and (str/starts-with? % (str dir "src/")) (re-find #"\.clj[sc]?$" %)) files))]
   (str dir ": its background never calls reread-manifest! (see vimium-cljs bg/main.cljs),"
        " so after ext-reload Chrome keeps running its old manifest.json")))

(defn hazard-problems []
  (for [f files :when (chrome-guard/hazard-file? f)
        [n why] (chrome-guard/hazards (slurp (str c/root "/" f)))]
    (str f ":" n ": " why " (or say why it is safe: chrome-guard: ok, ...)")))

(def test-hygiene-ok #";\s*test-hygiene:\s*ok,\s*\S+")

(defn test-hygiene-file? [f]
  (and (re-find #"\.(bb|clj|cljs)$" f)
       (or (re-find #"[-_]test\.(bb|clj|cljs)$" f)
           (re-find #"/test\.(bb|clj|cljs)$" f)
           (re-find #"(^|/)test/" f))))

(def test-hygiene-rules
  [{:rx #"\((?:clojure\.core/)?with-redefs(?:-fn)?\b"
    :why "with-redefs in test; prefer real boundaries/DST/PBT (or justify: ; test-hygiene: ok, <reason>)"}
   {:rx #"\((?:java\.lang\.)?Thread/sleep\b"
    :why "Thread/sleep in test; prefer virtual clocks/readiness polls (or justify: ; test-hygiene: ok, <reason>)"}])

(defn test-hygiene-hits [text]
  (for [[i [above line]] (map-indexed vector (partition 2 1 (cons "" (str/split-lines text))))
        :when (and (not (re-find #"^\s*;" line))
                   (not (or (re-find test-hygiene-ok line) (re-find test-hygiene-ok above))))
        {:keys [rx why]} test-hygiene-rules
        :when (re-find rx line)]
    [(inc i) why]))

(defn test-hygiene-stale
  "Lines whose ok marker excuses nothing: no rule matches its own line or the
  next. An opt-out that outlived its call would hide the next one put there."
  [text]
  (let [lines (vec (str/split-lines text))
        hit? (fn [l] (and l (not (re-find #"^\s*;" l)) (some #(re-find (:rx %) l) test-hygiene-rules)))]
    (for [[i line] (map-indexed vector lines)
          :when (and (re-find test-hygiene-ok line) (not (hit? line)) (not (hit? (get lines (inc i)))))]
      [(inc i) "test-hygiene ok marker excuses nothing on its line or the next; remove it"])))

(defn orphaned-qnt-problems []
  (let [qnts (filter #(and (str/ends-with? % ".qnt")
                           (not (re-find #"^docs/|(?:^|/)test/(?:.*/)?fixtures/" %)))
                     files)
        refs (filter #(or (re-find #"(?:^|/)(?:checks|bb|suites)\.edn$" %)
                          (re-find #"(?:^|/)Makefile$" %)
                          (re-find #"(?:^|/)(?:verify|check)[^/]*\.(?:bb|clj|cljs)$" %))
                     files)
        ref-texts (mapv (fn [r] [r (slurp (str c/root "/" r))]) refs)]
    (for [q (sort qnts)
          :let [q-name (str (fs/file-name q))
                q-dir (str (fs/parent q))]
          :when (not-any? (fn [[r txt]]
                            (or (str/includes? txt q)
                                (and (or (= (str (fs/parent r)) q-dir)
                                         (str/starts-with? q-dir (str (fs/parent r) "/"))
                                         (str/starts-with? r "desktop/build/checks/"))
                                     (str/includes? txt q-name))))
                          ref-texts)]
      (str q ": orphaned .qnt spec; reference it from checks.edn, bb.edn, or a verification script"))))

(defn test-hygiene-problems []
  (concat
   (for [f (sort (filter test-hygiene-file? files))
         :let [text (slurp (str c/root "/" f))]
         [n why] (concat (test-hygiene-hits text) (test-hygiene-stale text))]
     (str f ":" n ": " why))
   (orphaned-qnt-problems)))

(defn build-output-problems []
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
   ["live-paths" #(checks.live-paths/problems (into {} (for [f files] [f [(first-line f) (fn [] (slurp (str c/root "/" f)))]])))]
   ["test-hygiene" test-hygiene-problems]
   ["ext-reload" ext-reload-problems]
   ["tests" rule-test-problems]
   ["pbt" pbt-coverage-problems]
   ["design" #(let [{:keys [exit out err]} (c/sh "snabb" "desktop/build/design/gen.bb" "--check")]
                 (when-not (zero? exit) [(str/trim (str out err))]))]
   ["stow" #(let [{:keys [exit out err]} (c/sh "snabb" "desktop/stow-home" "--check")]
               (when-not (zero? exit) [(str/trim (str out err))]))]
   ["babashka" #(parse-each (fn [s] (edamame.core/parse-string-all s {:all true :auto-resolve name :readers (fn [_] identity)}))
                            (filter (fn [f] (or (str/ends-with? f ".bb") (re-find #"^#!.*\b(bb|snabb)\b" (first-line f)))) files))]
   ["resolve" #(let [{:keys [exit out err]} (c/sh "snabb" "desktop/build/checks/resolve.bb")]
                  (when-not (zero? exit) (remove str/blank? (str/split-lines (str out err)))))]
   ["no-shell" #(for [f shell-scripts] (str f ": shell script; write it for snabb (#!/usr/bin/env snabb)"))]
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

(def ^:private reads-tree
  #{"babashka" "no-shell" "json" "edn" "hazards" "live-paths" "test-hygiene" "resolve" "parinfer"
    "snabb-only" "ext-reload" "scheme" "build-output" "design"})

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
