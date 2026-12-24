(ns utkik.core
  "utkik's verified decision core, called from snabb.

  malm/utkik_core.malm is compiled through Zig into build/libutkik_core.so
  (C ABI, zig/ffi.zig) and build/utkik-core (the same ABI as a line
  protocol, zig/main.zig). snabb is static and cannot load the library, so
  this namespace starts utkik-core once and asks it one line per call, or
  many lines in one round trip (classify-threads). It speaks keywords:
  enums cross as their u8 codes, in the order the .malm declares them.
  UTKIK_CORE_BIN overrides the executable path."
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private bin-path
  (or (System/getenv "UTKIK_CORE_BIN")
      (-> (io/file *file*) .getAbsoluteFile .getParentFile .getParentFile .getParentFile
          (io/file "build" "utkik-core")
          .getPath)))

(def abi-version 3)

(defonce ^{:doc "How often utkik-core was written to and waited for. Tests bound a read's
  cost by it, since wall-clock time varies with the machine."}
  round-trips (atom 0))

(defn- start []
  (when-not (.exists (io/file bin-path))
    (throw (ex-info (str "no " bin-path ": run zig build") {:path bin-path})))
  (let [proc (process/process [bin-path] {:err :inherit})]
    {:proc proc
     :in (io/writer (:in proc))
     :out (io/reader (:out proc))}))

(defonce ^:private core (atom nil))
(def ^:private lock (Object.))

(defn- ask
  "utkik-core's answers to request LINES in one round trip, or nil when it has
  died; the next ask then starts a new one."
  [lines]
  (let [{:keys [in out]} (or @core (reset! core (start)))
        _ (swap! round-trips inc)
        answers (try (doseq [line lines] (.write in (str line "\n")))
                     (.flush in)
                     (mapv (fn [_] (.readLine out)) lines)
                     (catch java.io.IOException _ nil))]
    (if (and answers (every? some? answers))
      answers
      (reset! core nil))))

(def ^:private max-pipelined
  "Lines per round trip. Their answers are read only once every line is
  written, so they must fit a pipe (64 KiB), or both sides would block."
  512)

(defn- call-all
  "Sends REQUESTS, each [op & args], to utkik-core (started on first use, and
  again when it has died) and returns their answers, longs, in order."
  [requests]
  (locking lock
    (into []
          (mapcat (fn [chunk]
                    (let [lines (mapv (fn [r] (str/join " " (map #(cond (true? %) 1 (false? %) 0 :else %) r))) chunk)
                          ;; The core keeps no state between requests, so asking a new one again is safe.
                          answers (or (ask lines) (ask lines)
                                      (throw (ex-info "utkik-core exited" {:path bin-path :request (first lines)})))]
                      (mapv (fn [line answer]
                              (let [n (parse-long answer)]
                                (when (= -101 n)
                                  (throw (ex-info "utkik-core could not parse a request" {:request line})))
                                n))
                            lines answers))))
          (partition-all max-pipelined requests))))

(defn- call [op & args] (first (call-all [(cons op args)])))

(defn close!
  "Stops utkik-core; the next call starts it again. Returns nil."
  []
  (locking lock
    (when-let [{:keys [in proc]} @core]
      (.close in)
      @proc
      (reset! core nil))
    nil))

(defn- c-abi-version [] (call "abi"))
(defn- c-classify-bucket [& args] (apply call "bucket" args))
(defn- c-classify-status [& args] (apply call "status" args))
(defn- c-attention-rank [& args] (apply call "rank" args))
(defn- c-step-card [& args] (apply call "step" args))
(defn- c-unread [& args] (= 1 (apply call "unread" args)))
(defn- c-snooze-due [& args] (= 1 (apply call "snooze" args)))
(defn- c-admit-trigger [& args] (apply call "admit" args))
(defn- c-classify-tier [& args] (apply call "tier" args))
(defn- c-can-dispatch [& args] (apply call "dispatch" args))
(defn- c-step-ticket [& args] (apply call "ticket" args))

(let [have (c-abi-version)]
  (when-not (= abi-version have)
    (throw (ex-info "utkik-core has another ABI version"
                    {:path bin-path :want abi-version :have have}))))

;; Declaration order in malm/utkik_core.malm: the index is the u8 code.
(def buckets [:needs-decision :stuck :working :waiting-external :unread :quiet :snoozed :archived])
(def statuses [:on-you :stuck :working :done :snoozed :quiet :archived])
(def card-kinds [:choice :approval :triage :draft])
(def card-states [:open :drafted :dispatched :resolved :dismissed :deferred])
(def actions [:pick :edit-draft :approve :send :accept :defer :dismiss])
(def work-states [:idle :queued :working :waiting :done :failed :cancelled])
(def accept-modes [:off :observe :auto])
(def admit-verdicts [:admit-explicit :admit-inferred :observe-only :reject])
(def mandate-tiers [:big-design :small-project :implementation])
(def mandate-statuses [:active :withdrawn :revoked])
(def executor-roles [:neon-architect :opus-implementer :local-owner])
(def ticket-phases [:intake :designing :awaiting-design-approval :implementing :verifying :done :stopped :failed])
(def ticket-events [:start-design :propose-design :approve-design :start-impl :design-gap :finish-impl :pass-verify :fail-ticket :owner-stop])

(def ^:private errors
  {-1 :not-open
   -2 :stale-version
   -3 :approval-required
   -4 :already-dispatched
   -5 :invalid-action
   -6 :design-approval-required
   -7 :mandate-inactive
   -8 :policy-drift
   -9 :spec-mismatch
   -10 :invalid-transition})

(defn- code-of
  "The u8 code of keyword k in enum values, or an ex-info naming the enum."
  [enum values k]
  (let [i (.indexOf ^java.util.List values k)]
    (when (neg? i)
      (throw (ex-info (str "not a " (name enum) ": " (pr-str k))
                      {:enum enum :value k :allowed values})))
    i))

(defn- decode [values n]
  (if (neg? n)
    (throw (ex-info "libutkik_core.so refused its input" {:code n}))
    (nth values n)))

(defn classify-bucket
  "The bucket of a thread from its flags (booleans, default false) and
  :work-state (default :idle). An open blocking card or due triage always
  gives :needs-decision, even when archived or snoozed."
  [{:keys [has-blocking-card has-due-triage has-trouble work-state
           has-pending-sent unread snoozed snooze-due archived]}]
  (decode buckets
          (c-classify-bucket (boolean has-blocking-card)
                             (boolean has-due-triage)
                             (boolean has-trouble)
                             (code-of :work-state work-states (or work-state :idle))
                             (boolean has-pending-sent)
                             (boolean unread)
                             (boolean snoozed)
                             (boolean snooze-due)
                             (boolean archived))))

(defn classify-status
  "The status glyph of a thread in bucket, with work-state and trouble.
  :needs-decision is always :on-you."
  [bucket work-state has-trouble]
  (decode statuses
          (c-classify-status (code-of :bucket buckets bucket)
                             (code-of :work-state work-states work-state)
                             (boolean has-trouble))))

(defn attention-rank
  "The thread's priority, higher first. Any :needs-decision thread outranks
  every other bucket; counts are capped at 999."
  [bucket open-blocking due-triage]
  (c-attention-rank (code-of :bucket buckets bucket) open-blocking due-triage))

(defn classify-threads
  "What classify-bucket, classify-status, attention-rank, unread? and
  snooze-due? say of each of THREADS at NOW-MS, asked in one round trip per
  512 threads: a vector of {:bucket :status :rank :unread}. A thread is
  {:milestone-seq :read-seq :snoozed-until (ms, nil for none) :archived
  :open-blocking :due-triage (card counts) :has-trouble :work-state
  :has-pending-sent}."
  [now-ms threads]
  (mapv (fn [n]
          (when (neg? n) (throw (ex-info "utkik-core refused its input" {:code n})))
          {:rank (quot n 1000)
           :bucket (nth buckets (rem (quot n 100) 10))
           :status (nth statuses (rem (quot n 10) 10))
           :unread (odd? n)})
        (call-all (map (fn [{:keys [milestone-seq read-seq snoozed-until archived open-blocking due-triage
                                    has-trouble work-state has-pending-sent]}]
                         ["thread" milestone-seq read-seq (some? snoozed-until) (or snoozed-until 0) now-ms
                          (boolean archived) open-blocking due-triage (boolean has-trouble)
                          (code-of :work-state work-states (or work-state :idle)) (boolean has-pending-sent)])
                       threads))))

(defn step-card
  "Applies an owner action to a decision card: {:ok next-state} or
  {:error kw}, kw one of :not-open :stale-version :approval-required
  :already-dispatched :invalid-action. Outbound actions (:send :approve
  :accept) need :owner-confirmed true and :expected-ver equal to
  :current-ver."
  [{:keys [state kind action expected-ver current-ver owner-confirmed]}]
  (let [n (c-step-card (code-of :card-state card-states state)
                       (code-of :card-kind card-kinds kind)
                       (code-of :action actions action)
                       expected-ver
                       current-ver
                       (boolean owner-confirmed))]
    (if-let [e (errors n)]
      {:error e}
      {:ok (decode card-states n)})))

(defn unread?
  "Whether a thread has a milestone newer than what the owner has read."
  [milestone-seq read-seq]
  (c-unread milestone-seq read-seq))

(defn snooze-due?
  "Whether a snooze (snooze-until-ms, nil for none) has run out at now-ms."
  [snooze-until-ms now-ms]
  (c-snooze-due (some? snooze-until-ms) (or snooze-until-ms 0) now-ms))

(defn admit-trigger
  "Deterministic trigger admission gate: :admit-explicit, :admit-inferred,
  :observe-only, or :reject."
  [{:keys [source-listening actor-allowed is-explicit accept-mode has-matching-rule]}]
  (decode admit-verdicts
          (c-admit-trigger (boolean source-listening)
                           (boolean actor-allowed)
                           (boolean is-explicit)
                           (code-of :accept-mode accept-modes (or accept-mode :observe))
                           (boolean has-matching-rule))))

(defn classify-tier
  "Deterministic + Jev work-tier classification: :big-design or :small-project."
  [{:keys [explicit-design explicit-small repo-default-big jev-available jev-says-small jev-confident]}]
  (decode mandate-tiers
          (c-classify-tier (boolean explicit-design)
                           (boolean explicit-small)
                           (boolean repo-default-big)
                           (boolean jev-available)
                           (boolean jev-says-small)
                           (boolean jev-confident))))

(defn can-dispatch-assignment
  "Whether an assignment may dispatch under its mandate: {:ok true} or
  {:error kw}, enforcing the Neon design approval law, policy validity,
  and spec hash matching."
  [{:keys [mandate-status mandate-tier design-approved executor-role policy-valid spec-match]}]
  (let [n (c-can-dispatch (code-of :mandate-status mandate-statuses mandate-status)
                          (code-of :mandate-tier mandate-tiers mandate-tier)
                          (boolean design-approved)
                          (code-of :executor-role executor-roles executor-role)
                          (boolean policy-valid)
                          (boolean spec-match))]
    (if-let [e (errors n)]
      {:error e}
      {:ok (= 1 n)})))

(defn step-ticket
  "Applies ticket event EV to phase PHASE: {:ok next-phase} or {:error kw}."
  [{:keys [phase event owner-confirmed]}]
  (let [n (c-step-ticket (code-of :ticket-phase ticket-phases phase)
                         (code-of :ticket-event ticket-events event)
                         (boolean owner-confirmed))]
    (if-let [e (errors n)]
      {:error e}
      {:ok (decode ticket-phases n)})))
