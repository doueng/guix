(ns spejare.evidence
  "Whether a planner that says it is done may be believed. The planner names
  the kind of evidence; what is compared, and where it is looked for, is the
  host's: the ledger it kept and the screen as it is now."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [spejare.gate :as gate]))

(def ^:private shortest-text 3)

(defn observation-text
  "The names OBS shows, lower case: windows and controls, without the private
  and the secret ones."
  [{:keys [elements controls]}]
  (str/lower-case
   (str/join "\n"
             (concat
              (for [{:keys [label class hidden]} elements :when (not hidden)]
                (str label " " class))
              (for [{:keys [name row value secret]} controls :when (not secret)]
                (str name " " row " " value))))))

(defn- newly-shown?
  "Whether TEXT, taken as it is written and not as a pattern, is on the screen
  now and was not when the task began."
  [{:keys [initial-text]} obs text]
  (let [text (str/lower-case (str/trim (str text)))]
    (and (<= shortest-text (count text))
         (str/includes? (observation-text obs) text)
         (some? initial-text)
         (not (str/includes? initial-text text)))))

(defn- downloaded?
  "Whether a file whose name fits NAME-GLOB came to the ledger's download
  directory after the task began. The directory is the host's, and a glob
  that names one is no file name."
  [{:keys [started-wall-ms download-dir]} name-glob]
  (let [glob (or (not-empty (str/trim (str name-glob))) "*")]
    (boolean
     (and download-dir started-wall-ms
          (fs/directory? download-dir)
          (not (re-find #"[/\\]|\.\.|\*\*" glob))
          (try
            (some (fn [p]
                    (and (fs/regular-file? p)
                         (>= (.toMillis (fs/last-modified-time p)) (long started-wall-ms))))
                  (fs/glob download-dir glob))
            (catch java.util.regex.PatternSyntaxException _ false))))))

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
      (let [text (or (:text claim) (:condition claim) (:pattern claim) (:text-re claim))]
        (if (newly-shown? ledger obs text)
          {:verified true :kind :control-match :reason (str "now shows " (pr-str text))}
          {:verified false :kind :control-match
           :reason (str "no window or control newly shows " (pr-str text)
                        ": name text of three characters or more that was not there before")}))

      :visual
      (let [cond-text (or (:condition claim) (:text claim))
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
      (if (downloaded? ledger (:filename-glob claim))
        {:verified true :kind :download :reason "matching file created after task start"}
        {:verified false :kind :download :reason "no matching download found after task start"})

      {:verified false :kind kind :reason (str "unknown evidence kind " kind)})))

(defn judge-done
  "Holds a finished task to spejare-gate's decide-complete: one that changed
  something needs evidence the host could check. Returns {:ok bool :decision
  kw :evidence map}."
  [port ledger obs claim]
  (let [mutated? (pos? (long (:actions ledger 0)))
        ev (verify-claim port ledger obs claim)
        decision (gate/decide-complete mutated? (boolean (:verified ev)))]
    {:ok (= :ok decision)
     :decision decision
     :evidence ev}))
