#!/usr/bin/env snabb
;; varv-heavy: self (see alone-cached? below)
;; varv's checks.
;;   ./check.sh --fast   Tier 1 Worker check: light checks pre-slot + per-namespace
;;                       CAS fast unit tests + quick Quint check on changed specs.
;;   ./check.sh          Tier 2 full/merge check: light checks + full unit tests +
;;                       per-spec Quint TLC (cached per .qnt module).
;;   ./check.sh --slow   Adds property runs and browser/terminal E2E suites.
;;   ./check.sh --perf   Timing budgets (^:perf + phone page load budgets).
;;   ./check.sh --fresh  Bypasses all step and per-namespace caches.
;;
;; Light steps run pre-slot in parallel with narrowed input keys; any failure
;; stops immediately without queueing for the heavy slot. Heavy :alone steps
;; acquire the slot only when at least one uncached step must run, and fail-fast
;; so a unit test failure never wastes minutes running Quint TLC.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/parent (fs/real-path *file*))))
(def guix (or (System/getenv "VARV_GUIX") (str (fs/home) "/guix")))
(def fast? (some #{"--fast"} *command-line-args*))
(def slow? (some #{"--slow"} *command-line-args*))
(def perf? (some #{"--perf"} *command-line-args*))
(def fresh? (or (some #{"--fresh"} *command-line-args*) (= "1" (System/getenv "VARV_FRESH"))))

(def cache-dir
  (str (fs/path (or (System/getenv "XDG_CACHE_HOME") (fs/path (fs/home) ".cache")) "varv" "check")))

(defn- which [cmd] (some-> (fs/which cmd) fs/real-path str))

(defn- tool-id
  "What names the quint and Apalache builds the Quint step runs: their store
  paths, which change with any upgrade, else the Guix package that builds them."
  []
  (let [pkg (fs/path (or (System/getenv "QUINT_GUIX_MODULES") (fs/path guix "modules")) "engstrand" "packages" "quint.scm")]
    (str (which "quint") "|" (which "apalache-mc") "|"
         (when-not (and (which "quint") (which "apalache-mc")) (when (fs/exists? pkg) (slurp (str pkg)))))))

(defn- content-key
  "SHA-256 over EXTRA and every file under each [DIR GLOB] of SOURCES, by path and bytes."
  [sources extra]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")
        files (sort (into #{} (for [[dir g] sources :when (fs/directory? dir)
                                    f (fs/glob dir g {:hidden true})
                                    :let [rel (try (str (fs/relativize root f)) (catch Exception _ (str f)))]
                                    :when (and (fs/regular-file? f)
                                               (not (re-find #"^\.(jj|git)/" rel)))]
                                (str f))))]
    (.update md (.getBytes (str extra) "UTF-8"))
    (doseq [f files]
      (let [label (try (str (fs/relativize root f)) (catch Exception _ f))]
        (.update md (.getBytes (str "\u0000" label "\u0000") "UTF-8"))
        (.update md (fs/read-all-bytes f))))
    (format "%064x" (BigInteger. 1 (.digest md)))))

(defn- base-tools []
  (str/join "|" (concat [guix] (map which ["snabb" "bb" "jj" "git" "snabb-only" "sqlite3" "node" "claude"]))))

;; Narrowed per-step inputs so editing docs, CSS, or unrelated scripts never
;; invalidates every step.
(def parinfer-inputs
  {:sources [[root "**.{clj,cljs,cljc,bb,edn}"]
             [guix "desktop/build/checks/parinfer.bb"]]
   :extra #(str (which "snabb"))})

(def hygiene-inputs
  {:sources [[root "test/**"] [root "verify/quint/**"] [root "bb.edn"] [root "check.sh"]]
   :extra #(str (which "snabb"))})

(def migrate-inputs
  {:sources [[root "migrate.bb"] [root "test/migrate_test.bb"]]
   :extra #(str (which "snabb"))})

(def faults-inputs
  {:sources [[root "dev/faults.*"] [root "src/**"]]
   :extra #(str (which "snabb"))})

(def snabb-only-inputs
  {:sources [[root "src/**"] [root "test/**"] [root "bin/**"] [root "dev/**"]
             [root "check.sh"] [root "migrate.bb"]]
   :extra #(str (which "snabb-only"))})

;; Unit tests have their own per-namespace CAS in varv.check-cache; keep a
;; whole-code-tree fast-path key excluding docs/README/evidence so unchanged
;; checkouts finish in milliseconds without booting test_runner.
(def unit-inputs
  {:sources (into [[root "src/**"] [root "test/**"] [root "bin/**"] [root "config/**"] [root "dev/**"]
                   [root "principles/**"] [root "verify/quint/**"] [root "bb.edn"] [root "check.sh"]]
                  (for [g ["desktop/lib/**" "desktop/configs/varv/**" "desktop/bin/**" "desktop/build/checks/**"]]
                    [guix g]))
   :extra #(str (if fast? "fast|" "default|") (base-tools))})

(defn- quint-entries []
  (let [f (fs/path root "verify" "quint" "checks.edn")]
    (when (fs/exists? f)
      (edn/read-string (slurp (str f))))))

(defn- quint-entry-inputs
  "Key each Quint model check strictly on its own .qnt file, its own checks.edn
  entry, vendor/quint/src and the quint/apalache store paths — never bb.edn."
  [mode {:keys [file main] :as entry}]
  {:sources [[root (str "verify/quint/" file)]
             [root "vendor/quint/src/**"]]
   :extra #(str mode "|" (pr-str entry) "|" (tool-id))})

(def ^:private key-of
  "An input set's content key, computed once per run, before any step can write."
  (memoize (fn [inputs] (content-key (:sources inputs) ((:extra inputs))))))

(defn- cache-file [{:keys [id inputs]}]
  (str (fs/path cache-dir (str id "-" (key-of inputs)))))

(def steps
  (if perf?
    [{:label "perf tests" :argv ["snabb" "test:perf"] :phase :alone}
     {:label "perf" :argv ["snabb" "perf"] :phase :alone}]
    (concat
     (when (fs/which "snabb-only")
       [{:label "snabb only" :argv ["snabb-only"] :phase :light :id "snabb-only" :inputs snabb-only-inputs}])
     [{:label "parinfer" :argv ["snabb" (str guix "/desktop/build/checks/parinfer.bb") "--root" "."] :phase :light
       :id "parinfer" :inputs parinfer-inputs}
      {:label "test hygiene" :argv ["snabb" "test/test_hygiene.bb"] :phase :light :id "hygiene" :inputs hygiene-inputs}
      {:label "migrate" :argv ["snabb" "test/migrate_test.bb"] :phase :light :id "migrate" :inputs migrate-inputs}
      {:label "fault lines" :argv ["snabb" "dev/faults.bb" "--self-test"] :phase :light :id "faults" :inputs faults-inputs}
      {:label (if fast? "unit tests (fast)" "unit tests")
       :argv (cond-> ["snabb" "test"] fast? (conj "--fast") fresh? (conj "--fresh"))
       :phase :alone
       :id (if fast? "unit-fast" "unit")
       :inputs unit-inputs
       ;; Never let an inherited VARV_TEST_BUDGET=fast poison the full "unit" cache stamp.
       :unset-env (when-not fast? ["VARV_TEST_BUDGET"])}]
     ;; Per-entry Quint checks: --fast runs bounded --quick only on changed specs;
     ;; full/merge runs TLC per entry so editing workflow.qnt never re-runs super.qnt workers.
     (if fast?
       (for [file (distinct (map :file (quint-entries)))
             :let [entries (filter #(= file (:file %)) (quint-entries))
                   mains (mapv :main entries)]]
         {:label (str "quint-quick " file)
          :argv (into ["snabb" "verify:quint" "--quick"] mains)
          :phase :alone
          :id (str "quint-quick-" (str/replace file #"[^a-zA-Z0-9._-]" "_"))
          :inputs {:sources [[root (str "verify/quint/" file)] [root "vendor/quint/src/**"]]
                   :extra #(str "quick|" (pr-str entries) "|" (tool-id))}})
       (for [{:keys [file main] :as entry} (quint-entries)]
         {:label (str "quint " file ":" main)
          :argv ["snabb" "verify:quint" main]
          :phase :alone
          :id (str "quint-" (str/replace (str file "-" main) #"[^a-zA-Z0-9._-]" "_"))
          :inputs (quint-entry-inputs "tlc" entry)}))
     (for [[label task] [["properties" "test:props"] ["tern e2e" "test:tern-e2e"]
                         ["popup e2e" "test:popup-e2e"]
                         ["jj tab e2e" "test:jj-e2e"] ["router view e2e" "test:router-e2e"]
                         ["laptop view e2e" "test:laptop-e2e"] ["heavy tab e2e" "test:heavy-e2e"] ["needs you e2e" "test:needs-you-e2e"]
                         ["utkik tab e2e" "test:utkik-e2e"]
                         ["inbox keys e2e" "test:inbox-keys-e2e"] ["thumb reach e2e" "test:thumb-reach-e2e"] ["phone look e2e" "test:phone-look-e2e"] ["detail layout e2e" "test:detail-layout-e2e"] ["reconnect e2e" "test:reconnect-e2e"]]
           :when slow?]
       {:label label :argv ["snabb" task] :phase :alone})
     (when slow? [{:label "planted faults" :argv ["snabb" "dev/faults.bb"] :phase :alone}]))))

(defn- secs [t0] (format "%.1f s" (/ (- (System/currentTimeMillis) t0) 1000.0)))

(defn- step-cached? [{:keys [inputs] :as step}]
  (and inputs (not fresh?) (fs/exists? (cache-file step))))

(defn- run-step
  "Run STEP; {:label :ok? :took :out}, :out nil when it streamed or was cached."
  [{:keys [label argv inputs stream unset-env] :as step}]
  (let [t0 (System/currentTimeMillis)
        cached (when inputs (cache-file step))]
    (if (step-cached? step)
      {:label label :ok? true :took "cached" :out nil}
      (let [env (when (seq unset-env)
                  (apply dissoc (into {} (System/getenv)) unset-env))
            opts (cond-> {:dir root}
                   env (assoc :env env)
                   stream (assoc :inherit true)
                   (not stream) (assoc :out :string :err :out))
            {:keys [exit out]} @(apply p/process opts argv)]
        (when (and cached (zero? exit))
          (fs/create-dirs cache-dir)
          (spit cached (str (java.time.Instant/now))))
        {:label (cond-> label (and cached (not (zero? exit)) (fs/exists? cached))
                  (str " [a cached green has these inputs: its key misses an input, or the step is flaky]"))
         :ok? (zero? exit) :took (secs t0) :out (when-not stream out)}))))

(defn- report! [{:keys [label took out]}]
  (println "==>" label (str "(" took ")"))
  (when (seq out) (print out) (flush)))

(def t0 (System/currentTimeMillis))

(def grouped (group-by :phase steps))
(def light (:light grouped))
(def alone (:alone grouped))

;; Pre-compute keys once before any step runs.
(run! #(when (:inputs %) (cache-file %)) steps)

;; 1. Run :light steps in parallel BEFORE acquiring the heavy slot.
;; If any light step fails, exit immediately without waiting in the heavy queue.
;; When re-exec'd inside the heavy slot with --light-done, skip re-printing already-passed light steps
;; without exporting any marker env var that would leak into child test processes.
(def light-done? (boolean (some #{"--light-done"} *command-line-args*)))

(def light-results
  (if light-done?
    (mapv (fn [s] {:label (:label s) :ok? true :took "cached" :out nil}) light)
    (let [rs (mapv deref (mapv #(future (run-step %)) light))]
      (run! report! rs)
      rs)))

(when-let [light-failed (seq (map :label (remove :ok? light-results)))]
  (println (str "check.sh: failed: " (str/join ", " light-failed) " in " (secs t0) " (stopped before heavy steps)"))
  (System/exit 1))

;; 2. Acquire the heavy slot ONLY if at least one :alone step actually misses cache.
(def alone-cached? (every? step-cached? alone))

(when-not alone-cached?
  (require '[babashka.classpath :as cp])
  ((resolve 'babashka.classpath/add-classpath) (str root "/src"))
  ((requiring-resolve 'varv.heavy/reexec-held!)
   (into [(str root "/check.sh") "--light-done"] (remove #{"--light-done"} *command-line-args*))))

;; 3. Run :alone steps in order, failing fast so a unit failure never runs Quint TLC.
(def alone-results
  (loop [xs alone acc []]
    (if-let [s (first xs)]
      (do
        (println "==>" (:label s))
        (let [r (run-step (assoc s :stream true))]
          (println "<==" (:label s) (str "(" (:took r) ")"))
          (if (:ok? r)
            (recur (rest xs) (conj acc r))
            (conj acc r))))
      acc)))

(def results (into light-results alone-results))
(def failed (map :label (remove :ok? results)))
(def cached (map :label (filter #(= "cached" (:took %)) results)))

(def left-out
  (cond-> []
    (seq cached) (conj (str "cached: " (str/join ", " cached)))
    fast? (conj "not run: full PBT/sim trials and exhaustive Quint TLC (--fast; full ./check.sh runs on merge)")
    perf? (conj "not run: every step but perf (--perf runs only those)")
    (and (not perf?) (not (fs/which "snabb-only"))) (conj "not run: snabb only (no snabb-only on PATH)")
    (not (or slow? perf?)) (conj "not run: properties, e2e suites and planted faults (--slow)")
    (not perf?) (conj "not run: perf (--perf)")))

(println (str "check.sh: " (if (seq failed) (str "failed: " (str/join ", " failed)) "ok") " in " (secs t0)
              (when (seq left-out) (str "; " (str/join "; " left-out)))))
(when (seq failed) (System/exit 1))
