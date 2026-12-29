(ns spejare.evidence
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [spejare.gate :as gate]))

(defn- matches-text?
  [haystack pattern]
  (let [p (str/trim (str pattern))]
    (if (str/blank? p)
      false
      (let [re (try (re-pattern (str "(?i)" p))
                    (catch Exception _ (re-pattern (str "(?i)\\Q" p "\\E"))))]
        (boolean (re-find re (str haystack)))))))

(defn- observation-text
  [{:keys [elements controls]}]
  (str/join "\n"
            (concat
             (for [{:keys [label class hidden]} elements :when (not hidden)]
               (str label " " class))
             (for [{:keys [name row value secret]} controls :when (not secret)]
               (str name " " row " " value)))))

(defn- check-download
  [{:keys [started-ms]} {:keys [dir filename-glob]}]
  (let [root (or dir (some-> (System/getenv "HOME") (fs/path "Downloads") str))
        glob (or (not-empty filename-glob) "*")]
    (when (and root (fs/directory? root))
      (boolean
       (some (fn [p]
               (and (fs/regular-file? p)
                    (>= (.toMillis (fs/last-modified-time p)) (long (or started-ms 0)))))
             (fs/glob root glob))))))

(defn verify-claim
  "Checks CLAIM against LEDGER and fresh OBS (plus optional PORT :verify-visual).
  Returns {:verified bool :reason str :kind kw}."
  [port ledger obs claim]
  (let [kind (keyword (or (:kind claim) :hash-change))
        mutated? (pos? (long (:actions ledger 0)))
        obs-count (long (:observations ledger 0))]
    (case kind
      :read-only
      (if (and (not mutated?) (pos? obs-count))
        {:verified true :kind :read-only :reason "read-only goal satisfied from live observation"}
        {:verified false :kind :read-only
         :reason (if mutated? "mutating actions occurred; provide post-action evidence" "no observation recorded")})

      :hash-change
      (let [before (:initial-hash ledger)
            after (or (:state-hash obs) (:hash obs))]
        (if (and mutated? before after (not= before after))
          {:verified true :kind :hash-change :reason (str "state hash changed " before " -> " after)}
          {:verified false :kind :hash-change
           :reason "state hash did not change after actions"}))

      :control-match
      (let [pat (or (:text-re claim) (:pattern claim) (:condition claim))]
        (if (matches-text? (observation-text obs) pat)
          {:verified true :kind :control-match :reason (str "matched " (pr-str pat))}
          {:verified false :kind :control-match :reason (str "no visible control/window matched " (pr-str pat))}))

      :visual
      (let [cond-text (or (:condition claim) (:text-re claim))
            before-png (:before-png ledger)
            after-png (:after-png ledger)
            verify! (:verify-visual port)]
        (cond
          (not (and verify! before-png after-png (not (str/blank? cond-text))))
          {:verified false :kind :visual :reason "visual verifier or before/after frames unavailable"}
          :else
          (let [res (verify! before-png after-png cond-text)]
            (if (:yes res)
              {:verified true :kind :visual :p (:p res) :reason "visual postcondition confirmed"}
              {:verified false :kind :visual :p (:p res) :reason "visual postcondition not confirmed"}))))

      :download
      (if (check-download ledger claim)
        {:verified true :kind :download :reason "matching file created after task start"}
        {:verified false :kind :download :reason "no matching download found after task start"})

      {:verified false :kind kind :reason (str "unknown evidence kind " kind)})))

(defn judge-done
  "Enforces NOCA evidence-before-done through the Z3-proved Malm gate
  `spejare.gate/decide-complete`. Returns {:ok bool :decision kw :evidence map}."
  [port ledger obs claim]
  (let [mutated? (pos? (long (:actions ledger 0)))
        ev (verify-claim port ledger obs claim)
        decision (gate/decide-complete mutated? (boolean (:verified ev)))]
    {:ok (= :ok decision)
     :decision decision
     :evidence ev}))
