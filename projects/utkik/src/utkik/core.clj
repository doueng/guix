(ns utkik.core
  "Bridge to the Z3-verified Zig `utkik-core` binary (compiled from malm/utkik_core.malm),
   plus a 1-to-1 portable reference implementation for differential verification."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str])
  (:import [java.io BufferedReader BufferedWriter InputStreamReader OutputStreamWriter]))

(def desk-intents [:ops :steer-mission :spawn-run :orchestrate])
(def accept-modes [:off :observe :auto])
(def admit-verdicts [:admit-explicit :admit-inferred :observe-only :reject])
(def delivery-modes [:immediate-cancel :steer-live :queue-after-turn :start-turn])
(def gate-kinds [:question :approval :triage :escalation])
(def gate-states [:open :resolved :dismissed])
(def gate-actions [:reply :approve :dismiss])
(def mission-phases [:idle :designing :awaiting-approval :running :verifying :done :failed :cancelled])
(def mission-events [:start-design :propose-plan :approve-plan :start-run :escalate-gap
                     :finish-run :pass-verify :fail-run :cancel-mission :reopen-mission])
(def attentions [:needs-you :stuck :working :quiet :archived])

(def err-codes
  {-1 :not-open
   -2 :stale-version
   -3 :owner-required
   -4 :approval-required
   -5 :invalid-action
   -6 :invalid-transition
   -7 :capability-missing
   -8 :provider-unavailable
   -9 :frozen
   -10 :step-budget-exceeded
   -11 :retry-budget-exceeded
   -12 :wall-time-exceeded
   -100 :bad-input
   -101 :malformed})

(defn- idx [v k]
  (let [i (.indexOf ^java.util.List v k)]
    (when (neg? i) (throw (ex-info (str "Unknown enum keyword: " k) {:enum v :value k})))
    i))

(defn- b [x] (if x 1 0))

;; --- Pure reference implementation (differentially verified against Z3 Zig binary) ---

(defn ref-classify-intent [{:keys [targets-mission is-ops explicit-orchestrate explicit-spawn]}]
  (cond
    targets-mission :steer-mission
    explicit-orchestrate :orchestrate
    explicit-spawn :spawn-run
    is-ops :ops
    :else :spawn-run))

(defn ref-effective-accept-mode [global-mode loop-mode]
  (cond
    (or (= global-mode :off) (= loop-mode :off)) :off
    (and (= global-mode :auto) (= loop-mode :auto)) :auto
    :else :observe))

(defn ref-admit-signal
  [{:keys [source-enabled actor-owner is-explicit accept-mode loop-accept-mode
           rule-matched frozen dedup-active cooldown-active daily-cap-hit]}]
  (let [lmode (or loop-accept-mode :auto)]
    (cond
      (not source-enabled) :reject
      is-explicit (if actor-owner :admit-explicit :reject)
      (or (not rule-matched) frozen dedup-active cooldown-active daily-cap-hit) :reject
      :else (case (ref-effective-accept-mode accept-mode lmode)
              :off :reject
              :observe :observe-only
              :auto :admit-inferred))))

(defn ref-step-loop-guard
  [{:keys [frozen step-count max-steps is-retry retries max-retries active-ms max-active-ms]}]
  (cond
    frozen {:error :frozen}
    (>= (long step-count) (long max-steps)) {:error :step-budget-exceeded}
    (and is-retry (>= (long retries) (long max-retries))) {:error :retry-budget-exceeded}
    (>= (long active-ms) (long max-active-ms)) {:error :wall-time-exceeded}
    :else {:ok true}))

(defn ref-select-delivery [run-active provider-can-steer is-stop]
  (cond
    is-stop :immediate-cancel
    (not run-active) :start-turn
    provider-can-steer :steer-live
    :else :queue-after-turn))

(defn ref-step-gate [state kind action expected-ver current-ver owner-confirmed]
  (cond
    (not= state :open) {:error :not-open}
    (not owner-confirmed) {:error :owner-required}
    (not= (long expected-ver) (long current-ver)) {:error :stale-version}
    :else (case action
            :dismiss {:ok :dismissed}
            :approve {:ok :resolved}
            :reply (if (= kind :approval)
                     {:error :approval-required}
                     {:ok :resolved}))))

(defn ref-step-mission [phase event owner-confirmed]
  (cond
    (= phase :cancelled)
    (if (= event :reopen-mission)
      (if owner-confirmed {:ok :idle} {:error :owner-required})
      {:error :invalid-transition})

    (= event :cancel-mission)
    (if owner-confirmed {:ok :cancelled} {:error :owner-required})

    (= event :reopen-mission)
    (if owner-confirmed {:ok :idle} {:error :owner-required})

    :else
    (case phase
      :idle (case event :start-design {:ok :designing} :start-run {:ok :running} :fail-run {:ok :failed} {:error :invalid-transition})
      :designing (case event :propose-plan {:ok :awaiting-approval} :finish-run {:ok :done} :fail-run {:ok :failed} {:error :invalid-transition})
      :awaiting-approval (case event
                           :approve-plan (if owner-confirmed {:ok :running} {:error :owner-required})
                           :start-design {:ok :designing}
                           :fail-run {:ok :failed}
                           {:error :invalid-transition})
      :running (case event :escalate-gap {:ok :designing} :finish-run {:ok :verifying} :fail-run {:ok :failed} {:error :invalid-transition})
      :verifying (case event :pass-verify {:ok :done} :start-run {:ok :running} :escalate-gap {:ok :designing} :fail-run {:ok :failed} {:error :invalid-transition})
      :done (case event :start-design {:ok :designing} :start-run {:ok :running} {:error :invalid-transition})
      :failed (case event :start-design {:ok :designing} :start-run {:ok :running} {:error :invalid-transition})
      {:error :invalid-transition})))

(defn ref-classify-attention [{:keys [has-open-gate has-failed-run has-active-run has-queued-prompt archived]} open-gates]
  (let [att (cond
              has-open-gate :needs-you
              archived :archived
              has-failed-run :stuck
              (or has-active-run has-queued-prompt) :working
              :else :quiet)
        rank (case att
               :needs-you (+ 1000000 (min (long (or open-gates 0)) 999))
               :stuck 700
               :working 500
               :quiet 300
               :archived 100)]
    {:attention att :rank rank}))

(defn ref-can-use-provider
  [{:keys [healthy rate-limited can-workspace can-fork can-steer]}
   {:keys [needs-workspace needs-fork needs-steer]}]
  (cond
    (not healthy) {:error :provider-unavailable}
    rate-limited {:error :provider-unavailable}
    (and needs-workspace (not can-workspace)) {:error :capability-missing}
    (and needs-fork (not can-fork)) {:error :capability-missing}
    (and needs-steer (not can-steer)) {:error :capability-missing}
    :else {:ok true}))

;; --- Native Z3-verified Zig helper process ---

(defonce ^:private proc-state (atom nil))

(defn resolve-core-bin []
  (let [root (System/getProperty "utkik.root")
        candidates (remove nil?
                           [(System/getenv "UTKIK_CORE_BIN")
                            (when root (str (fs/path root "build" "utkik-core")))
                            (when root (str (fs/path (fs/parent (fs/parent root)) "bazel-bin" "projects" "utkik" "utkik_core")))
                            (str (fs/path "bazel-bin" "projects" "utkik" "utkik_core"))
                            (str (fs/path ".." ".." "bazel-bin" "projects" "utkik" "utkik_core"))
                            (str (fs/path "build" "utkik-core"))])]
    (first (filter #(and (fs/regular-file? %) (fs/executable? %)) candidates))))

(defn- start-proc! [bin]
  (let [proc (p/process [bin] {:in :pipe :out :pipe :err :inherit})
        in (BufferedWriter. (OutputStreamWriter. (:in proc) "UTF-8"))
        out (BufferedReader. (InputStreamReader. (:out proc) "UTF-8"))]
    {:proc proc :in in :out out :bin bin :lock (Object.)}))

(defn- get-proc! []
  (when-let [bin (resolve-core-bin)]
    (or @proc-state
        (locking proc-state
          (or @proc-state
              (let [st (start-proc! bin)]
                (reset! proc-state st)
                st))))))

(defn native-available? []
  (boolean (resolve-core-bin)))

(defn raw-call! [line]
  (when-let [{:keys [in out lock]} (get-proc!)]
    (locking lock
      (.write ^BufferedWriter in ^String line)
      (.newLine ^BufferedWriter in)
      (.flush ^BufferedWriter in)
      (let [resp (.readLine ^BufferedReader out)]
        (when-not resp
          (reset! proc-state nil)
          (throw (ex-info "utkik-core EOF" {:line line})))
        (parse-long (str/trim resp))))))

(defn- decode-result [table code]
  (if (neg? code)
    {:error (get err-codes code :unknown)}
    {:ok (nth table code)}))

(defn classify-intent [m]
  (if-let [r (raw-call! (format "intent %d %d %d %d"
                                (b (:targets-mission m))
                                (b (:is-ops m))
                                (b (:explicit-orchestrate m))
                                (b (:explicit-spawn m))))]
    (nth desk-intents r)
    (ref-classify-intent m)))

(defn effective-accept-mode [global-mode loop-mode]
  (if-let [r (raw-call! (format "effmode %d %d"
                                (idx accept-modes global-mode)
                                (idx accept-modes loop-mode)))]
    (nth accept-modes r)
    (ref-effective-accept-mode global-mode loop-mode)))

(defn admit-signal [m]
  (let [lmode (or (:loop-accept-mode m) :auto)]
    (if-let [r (raw-call! (format "admit %d %d %d %d %d %d %d %d %d %d"
                                  (b (:source-enabled m))
                                  (b (:actor-owner m))
                                  (b (:is-explicit m))
                                  (idx accept-modes (:accept-mode m))
                                  (idx accept-modes lmode)
                                  (b (:rule-matched m))
                                  (b (:frozen m))
                                  (b (:dedup-active m))
                                  (b (:cooldown-active m))
                                  (b (:daily-cap-hit m))))]
      (nth admit-verdicts r)
      (ref-admit-signal m))))

(defn step-loop-guard [m]
  (if-let [r (raw-call! (format "loopguard %d %d %d %d %d %d %d %d"
                                (b (:frozen m))
                                (long (:step-count m))
                                (long (:max-steps m))
                                (b (:is-retry m))
                                (long (:retries m))
                                (long (:max-retries m))
                                (long (:active-ms m))
                                (long (:max-active-ms m))))]
    (if (neg? r) {:error (get err-codes r :unknown)} {:ok (= 1 r)})
    (ref-step-loop-guard m)))

(defn select-delivery [run-active provider-can-steer is-stop]
  (if-let [r (raw-call! (format "deliver %d %d %d" (b run-active) (b provider-can-steer) (b is-stop)))]
    (nth delivery-modes r)
    (ref-select-delivery run-active provider-can-steer is-stop)))

(defn step-gate [state kind action expected-ver current-ver owner-confirmed]
  (if-let [r (raw-call! (format "gate %d %d %d %d %d %d"
                                (idx gate-states state)
                                (idx gate-kinds kind)
                                (idx gate-actions action)
                                (long expected-ver)
                                (long current-ver)
                                (b owner-confirmed)))]
    (decode-result gate-states r)
    (ref-step-gate state kind action expected-ver current-ver owner-confirmed)))

(defn step-mission [phase event owner-confirmed]
  (if-let [r (raw-call! (format "mission %d %d %d"
                                (idx mission-phases phase)
                                (idx mission-events event)
                                (b owner-confirmed)))]
    (decode-result mission-phases r)
    (ref-step-mission phase event owner-confirmed)))

(defn classify-attention [flags open-gates]
  (if-let [r (raw-call! (format "attention %d %d %d %d %d %d"
                                (b (:has-open-gate flags))
                                (b (:has-failed-run flags))
                                (b (:has-active-run flags))
                                (b (:has-queued-prompt flags))
                                (b (:archived flags))
                                (long (or open-gates 0))))]
    {:attention (nth attentions (mod r 10))
     :rank (quot r 10)}
    (ref-classify-attention flags open-gates)))

(defn can-use-provider [caps req]
  (if-let [r (raw-call! (format "provider %d %d %d %d %d %d %d %d"
                                (b (:healthy caps))
                                (b (:rate-limited caps))
                                (b (:can-workspace caps))
                                (b (:can-fork caps))
                                (b (:can-steer caps))
                                (b (:needs-workspace req))
                                (b (:needs-fork req))
                                (b (:needs-steer req))))]
    (if (neg? r) {:error (get err-codes r :unknown)} {:ok (= 1 r)})
    (ref-can-use-provider caps req)))
