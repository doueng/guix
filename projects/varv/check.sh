#!/usr/bin/env snabb
;; varv-heavy: self (see all-cached? below)
;; varv's checks. ./check.sh is what a Worker's land runs (policy :check);
;; ./check.sh --slow adds property runs and the
;; browser and terminal e2e suites, each of which needs a display or Chrome.
;; Timings are in neither: a machine loaded by other work fails them (T436).
;; ./check.sh --perf runs them alone, by hand, on a quiet machine: the ^:perf
;; tests (snabb test:perf) and the phone page's load budgets (snabb perf).
;;
;; Speed (T621). The light steps run at once, side by side, and print with
;; their times; then the unit tests, alone, since a test with a 1 s deadline
;; failed when the light steps started beside it; then the rest. Quint's
;; TLC runs took five of the six minutes, and they depend only on the models,
;; the vendored checker and the quint and Apalache builds, so a step with
;; :inputs is skipped when a green run with the same content key is recorded
;; under ~/.cache/varv/check. The other steps key on the whole checkout, the
;; ~/guix pieces the tests read and the tools' store paths, so a second check
;; of an unchanged tree, as wf attest runs after the Worker's own, takes
;; seconds. --fresh runs everything regardless, and names a failing step whose
;; inputs have a cached green (the key misses an input, or the step is flaky).
;; The last line names what the run left out: cached steps and unrun suites.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def root (str (fs/parent (fs/real-path *file*))))
(def guix (or (System/getenv "VARV_GUIX") (str (fs/home) "/guix")))
(def slow? (some #{"--slow"} *command-line-args*))
(def perf? (some #{"--perf"} *command-line-args*))
(def fresh? (some #{"--fresh"} *command-line-args*))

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
                                    :let [rel (str (fs/relativize root f))]
                                    :when (and (fs/regular-file? f) (not (re-find #"^\.(jj|git)/" rel)))]
                                (str f))))]
    (.update md (.getBytes (str extra) "UTF-8"))
    (doseq [f files]
      (.update md (.getBytes (str "\u0000" f "\u0000") "UTF-8"))
      (.update md (fs/read-all-bytes f)))
    (format "%064x" (BigInteger. 1 (.digest md)))))

(def tree
  "What every step but Quint reads: this checkout, the pieces of ~/guix that
  varv and its tests load (desktop/lib, varv's config, launchers, checks) and
  the tools on PATH, by store path."
  {:sources (into [[root "**"]]
                  (for [g ["desktop/lib/**" "desktop/configs/varv/**" "desktop/bin/**" "desktop/build/checks/**"]]
                    [guix g]))
   :extra (fn [] (str/join "|" (concat [guix] (map which ["snabb" "bb" "jj" "git" "snabb-only" "sqlite3" "node" "claude"]))))})

(def quint-inputs
  {:sources (for [g ["verify/quint/**" "vendor/quint/src/**" "bb.edn"]] [root g])
   :extra tool-id})

(def ^:private key-of
  "An input set's content key, computed once per run, before any step can write."
  (memoize (fn [inputs] (content-key (:sources inputs) ((:extra inputs))))))

(defn- cache-file [{:keys [id inputs]}]
  (str (fs/path cache-dir (str id "-" (key-of inputs)))))

;; A step is {:label :argv}, plus :id and :inputs when its result is a function
;; of those files alone, and :phase: the :light steps run side by side and
;; first, then each :alone step in turn, streaming its output (Quint's TLC
;; takes most of the memory the unit tests would share).
(def steps
  (if perf?
    [{:label "perf tests" :argv ["snabb" "test:perf"] :phase :alone}
     {:label "perf" :argv ["snabb" "perf"] :phase :alone}]
    (concat
     ;; T404: no Python and no bb (snabb-only, from ~/guix's desktop/bin; skipped without it).
     (when (fs/which "snabb-only") [{:label "snabb only" :argv ["snabb-only"] :phase :light :id "snabb-only" :inputs tree}])
     [{:label "parinfer" :argv ["snabb" (str guix "/desktop/build/checks/parinfer.bb") "--root" "."] :phase :light
       :id "parinfer" :inputs tree}
      {:label "test hygiene" :argv ["snabb" "test/test_hygiene.bb"] :phase :light :id "hygiene" :inputs tree}
      {:label "migrate" :argv ["snabb" "test/migrate_test.bb"] :phase :light :id "migrate" :inputs tree}
      ;; The planted faults in dev/faults.edn still find their lines; --slow scores them.
      {:label "fault lines" :argv ["snabb" "dev/faults.bb" "--self-test"] :phase :light :id "faults" :inputs tree}
      {:label "unit tests" :argv ["snabb" "test"] :phase :alone :id "unit" :inputs tree}
      {:label "quint" :argv ["snabb" "verify:quint"] :phase :alone :id "quint" :inputs quint-inputs}]
     (for [[label task] [["properties" "test:props"] ["tern e2e" "test:tern-e2e"]
                         ["tern in rex" "test:tern-rex-e2e"] ["popup e2e" "test:popup-e2e"]
                         ["jj tab e2e" "test:jj-e2e"] ["router view e2e" "test:router-e2e"]
                         ["laptop view e2e" "test:laptop-e2e"] ["heavy tab e2e" "test:heavy-e2e"] ["needs you e2e" "test:needs-you-e2e"]
                         ["inbox keys e2e" "test:inbox-keys-e2e"] ["thumb reach e2e" "test:thumb-reach-e2e"] ["phone look e2e" "test:phone-look-e2e"] ["detail layout e2e" "test:detail-layout-e2e"] ["reconnect e2e" "test:reconnect-e2e"]]
           :when slow?]
       {:label label :argv ["snabb" task] :phase :alone})
     (when slow? [{:label "planted faults" :argv ["snabb" "dev/faults.bb"] :phase :alone}]))))

;; wf and job leave this script out of the heavy slot (varv.heavy/self-marker):
;; a run whose every step has a cached green takes seconds and needs no slot,
;; so it finishes even while another Worker holds the slot. Any other run
;; restarts itself inside the slot here, before a step starts.
(def all-cached?
  (and (not fresh?) (every? :inputs steps) (every? #(fs/exists? (cache-file %)) steps)))

(when-not all-cached?
  (require '[babashka.classpath :as cp])
  ((resolve 'babashka.classpath/add-classpath) (str root "/src"))
  ((requiring-resolve 'varv.heavy/reexec-held!) (into [(str root "/check.sh")] *command-line-args*)))

(defn- secs [t0] (format "%.1f s" (/ (- (System/currentTimeMillis) t0) 1000.0)))

(defn- run-step
  "Run STEP; {:label :ok? :took :out}, :out nil when it streamed or was cached."
  [{:keys [label argv inputs stream] :as step}]
  (let [t0 (System/currentTimeMillis)
        cached (when inputs (cache-file step))]
    (if (and cached (not fresh?) (fs/exists? cached))
      {:label label :ok? true :took "cached" :out nil}
      (let [{:keys [exit out]} @(apply p/process (cond-> {:dir root}
                                                   stream (assoc :inherit true)
                                                   (not stream) (assoc :out :string :err :out))
                                       argv)]
        (when (and cached (zero? exit))
          (fs/create-dirs cache-dir)
          (spit cached (str (java.time.Instant/now))))
        ;; rattle checks its cache against a run without it. A --fresh run that
        ;; fails a step a cached green would have skipped shows the content key
        ;; misses an input the step reads.
        {:label (cond-> label (and cached (not (zero? exit)) (fs/exists? cached))
                  (str " [a cached green has these inputs: its key misses an input, or the step is flaky]"))
         :ok? (zero? exit) :took (secs t0) :out (when-not stream out)}))))

(defn- report! [{:keys [label took out]}]
  (println "==>" label (str "(" took ")"))
  (when (seq out) (print out) (flush)))

(def t0 (System/currentTimeMillis))

(def results
  (let [_ (run! #(when (:inputs %) (cache-file %)) steps)
        {:keys [light alone]} (group-by :phase steps)
        rs (mapv deref (mapv #(future (run-step %)) light))]
    (run! report! rs)
    ;; doall: run the alone steps here, in order, before the summary.
    (into rs (doall (for [s alone]
                      (do (println "==>" (:label s))
                          (let [r (run-step (assoc s :stream true))]
                            (println "<==" (:label s) (str "(" (:took r) ")"))
                            r)))))))

(def failed (map :label (remove :ok? results)))

(def cached (map :label (filter #(= "cached" (:took %)) results)))

;; The last line names what this run did not do, so its log is never taken
;; for a whole, fresh run's (rattle's devloop.sh --landing).
(def left-out
  (cond-> []
    (seq cached) (conj (str "cached: " (str/join ", " cached)))
    perf? (conj "not run: every step but perf (--perf runs only those)")
    (and (not perf?) (not (fs/which "snabb-only"))) (conj "not run: snabb only (no snabb-only on PATH)")
    (not (or slow? perf?)) (conj "not run: properties, e2e suites and planted faults (--slow)")
    (not perf?) (conj "not run: perf (--perf)")))

(println (str "check.sh: " (if (seq failed) (str "failed: " (str/join ", " failed)) "ok") " in " (secs t0)
              (when (seq left-out) (str "; " (str/join "; " left-out)))))
(when (seq failed) (System/exit 1))
