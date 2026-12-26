(ns sim.intake
  "Pulls shrunk nightly sim-hunter findings from guix-builder into varv Inbox
  (Stage 4 of docs/deterministic-sim-design.html).

  One-way pull architecture (matching obs.triage): guix-builder never holds
  credentials to push into the laptop. Instead, builder-prebuild alert pulls
  /var/lib/prebuild/sim-hunter/findings.edn over Tailscale SSH and passes
  unseen signatures through a pure deduplication + daily-cap gate."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.time Duration Instant]))

(def default-config
  {:mode :digest
   :max-per-day 3
   :quiet-days 7
   :auto-fix #{}})

(defn config-file []
  (str (fs/path (System/getProperty "user.home") ".config" "sim-hunter.edn")))

(defn ledger-file []
  (str (fs/path (or (System/getenv "XDG_STATE_HOME")
                    (str (System/getProperty "user.home") "/.local/state"))
                "sim-hunter" "intake-ledger.edn")))

(defn load-config
  ([] (load-config (config-file)))
  ([path]
   (merge default-config
          (when (and path (fs/exists? path))
            (try (edn/read-string (slurp (str path))) (catch Exception _ nil))))))

(defn load-ledger
  ([] (load-ledger (ledger-file)))
  ([path]
   (if (and path (fs/exists? path))
     (try (edn/read-string (slurp (str path))) (catch Exception _ {:seen {} :filed-at []}))
     {:seen {} :filed-at []})))

(defn save-ledger! [path ledger]
  (fs/create-dirs (fs/parent path))
  (spit (str path) (str (pr-str ledger) "\n")))

(defn signature-of [{:keys [sig component invariant oracle-tag top-frame]}]
  (or sig (str component ":" invariant ":" (or oracle-tag top-frame "unknown"))))

(defn format-finding
  [{:keys [repo rev seed profile shrunk-steps replay-cmd trace-path sim-hours] :as finding} auto-fix?]
  (let [sig (signature-of finding)
        rev-short (let [r (str (or rev "unknown"))]
                    (subs r 0 (min 10 (count r))))]
    (str/join "\n"
              [(format "[sim] %s failed on %s@%s after %.0f sim-hours (%d shrunk steps)"
                       sig (or repo "boatyard") rev-short (double (or sim-hours 0)) (long (or shrunk-steps 0)))
               (format "replay: %s" (or replay-cmd "n/a"))
               (format "profile: %s | seed: %s | trace: %s" (or profile "default") (or seed "0") (or trace-path "none"))
               (format "auto-fix: %s" (if auto-fix? "on" "off"))])))

(defn- within-days? [^Instant now iso-str days]
  (when iso-str
    (try
      (< (.toSeconds (Duration/between (Instant/parse (str iso-str)) now))
         (* (long days) 86400))
      (catch Exception _ false))))

(defn- within-24h? [^Instant now iso-str]
  (within-days? now iso-str 1))

(defn plan-intake
  "Pure deduplication, quiet-window, and daily-cap gate.
  Given FINDINGS, LEDGER {:seen {sig iso} :filed-at [iso ...]}, CFG, and NOW (Instant):
  returns {:action (:off | :digest | :file)
           :selected [finding ...]
           :skipped [{:sig :reason} ...]
           :ledger updated-ledger}."
  [findings ledger cfg ^Instant now]
  (let [{:keys [mode max-per-day quiet-days]} (merge default-config cfg)
        seen (or (:seen ledger) {})
        recent-24h (vec (filter #(within-24h? now %) (or (:filed-at ledger) [])))
        budget (max 0 (- (long max-per-day) (count recent-24h)))
        now-iso (str now)]
    (if (= :off mode)
      {:action :off :selected [] :skipped (mapv (fn [f] {:sig (signature-of f) :reason :mode-off}) findings) :ledger ledger}
      (loop [rem findings
             seen seen
             filed-at recent-24h
             left budget
             selected []
             skipped []]
        (if (empty? rem)
          {:action mode
           :selected selected
           :skipped skipped
           :ledger {:seen seen :filed-at filed-at}}
          (let [f (first rem)
                sig (signature-of f)]
            (cond
              (not (:determinism-verified? f true))
              (recur (rest rem) seen filed-at left selected (conj skipped {:sig sig :reason :unverified-determinism}))

              (within-days? now (get seen sig) quiet-days)
              (recur (rest rem) seen filed-at left selected (conj skipped {:sig sig :reason :quiet-window}))

              (zero? left)
              (recur (rest rem) seen filed-at left selected (conj skipped {:sig sig :reason :daily-cap}))

              :else
              (recur (rest rem)
                     (assoc seen sig now-iso)
                     (conj filed-at now-iso)
                     (dec left)
                     (conj selected (assoc f :sig sig))
                     skipped))))))))

(defn file-to-utkik!
  "Files simulation FINDING into utkik's Z3 policy gate as an inferred :sim trigger."
  [finding cfg]
  (let [auto? (contains? (:auto-fix cfg) (:repo finding))
        text (format-finding finding auto?)
        sig (or (:sig finding) (signature-of finding))
        title (str "sim-hunter: " (or (:repo finding) "guix") " " (or (:suite finding) "dst"))
        utkik (str (System/getProperty "user.home") "/.local/bin/utkik")]
    (p/shell utkik "ingest" "--source" "sim" "--inferred"
             "--severity" "medium"
             "--signature" (str sig)
             "--project" (str (or (:repo finding) "guix"))
             "--title" title
             "--text" text)))

(defn run-intake!
  "Apply plan-intake to FINDINGS and either print a digest (:digest) or file
  into utkik (:file), updating LEDGER-PATH when any finding is selected."
  [findings & {:keys [cfg ledger-path now file-fn]
               :or {cfg (load-config)
                    ledger-path (ledger-file)
                    now (Instant/now)
                    file-fn file-to-utkik!}}]
  (let [ledger (load-ledger ledger-path)
        plan (plan-intake findings ledger cfg now)]
    (when (seq (:selected plan))
      (case (:action plan)
        :file (doseq [f (:selected plan)] (file-fn f cfg))
        :digest (doseq [f (:selected plan)]
                  (println (format-finding f (contains? (:auto-fix cfg) (:repo f)))))
        nil)
      (save-ledger! ledger-path (:ledger plan)))
    plan))
