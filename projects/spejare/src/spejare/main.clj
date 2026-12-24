(ns spejare.main
  "The spejare command. One EDN map on stdout says what happened; a sentence
  for people goes to stderr."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [spejare.biogate :as biogate]
            [spejare.broker :as broker]
            [spejare.facts :as facts]
            [spejare.gate :as gate]
            [spejare.local :as local]
            [spejare.paths :as paths]
            [spejare.perceive :as perceive]
            [spejare.redact :as redact]
            [spejare.segel :as segel]
            [spejare.wire :as wire]))

(def usage
  "usage: spejare annotate PROMPT [--dry-run] [--image PATH]
       spejare clear
       spejare control PROMPT [--allow-test-cap]
       spejare voice [--asr eko|moonshine] [--mode annotate|control] [--toggle]
options: --segel-socket PATH (else SEGEL_SOCKET, else /tmp/segel.sock)
exit: 0 done, 1 failed or unavailable, 2 usage, 3 refused, 4 nothing found or said")

(def ^:private valued #{"--segel-socket" "--image" "--asr" "--mode"})
(def ^:private flags #{"--dry-run" "--allow-test-cap" "--toggle"})

(def ^:private options
  {"annotate" #{"--segel-socket" "--image" "--dry-run"}
   "clear" #{"--segel-socket"}
   "control" #{"--segel-socket" "--allow-test-cap"}
   "voice" (into valued flags)})

(defn- usage! [& msg]
  (throw (ex-info (apply str msg) {:error :usage})))

(defn parse-args
  "ARGV as {:command :prompt} plus the options given, as keywords."
  [[command & argv]]
  (let [allowed (or (options command) (usage! "unknown command " (pr-str command)))]
    (loop [[a & more] argv opts {:command command} words []]
      (cond
        (nil? a) (assoc opts :prompt (str/join " " words))
        (= "--" a) (assoc opts :prompt (str/join " " (into words more)))
        (and (str/starts-with? a "--") (not (allowed a))) (usage! command " takes no option " a)
        (flags a) (recur more (assoc opts (keyword (subs a 2)) true) words)
        (valued a) (if (and (seq more) (not (str/starts-with? (first more) "--")))
                     (recur (rest more) (assoc opts (keyword (subs a 2)) (first more)) words)
                     (usage! a " needs a value"))
        :else (recur more opts (conj words a))))))

;; ---------------------------------------------------------------- the real world

(defn- session-socket [env] (or (not-empty (get env "SEGEL_SOCKET")) "/tmp/segel.sock"))

(defn isolated?
  "Whether the test approval may stand in for biogate: only on a segel named on
  the command line that is not the session's own. A session's segel listens in
  the runtime directory, so nothing there counts, even when SEGEL_SOCKET is
  not set."
  [env {:keys [segel-socket]}]
  (boolean
   (and segel-socket (fs/exists? segel-socket)
        (let [real #(str (fs/real-path %))]
          (and (not-any? #(and (fs/exists? %) (= (real %) (real segel-socket)))
                         [(session-socket env) "/tmp/segel.sock"])
               (not-any? #(and (not (str/blank? %)) (fs/exists? %) (fs/starts-with? (real segel-socket) (real %)))
                         [(get env "XDG_RUNTIME_DIR") "/run"]))))))

(defn- port [env {:keys [image allow-test-cap] :as opts} task]
  (let [segel-socket (or (:segel-socket opts) (session-socket env))
        tiers (perceive/config env)]
    {:observe! #(segel/observe segel-socket (:secrets tiers))
     :locate (fn [prompt obs] (perceive/locate tiers prompt obs image))
     :annotate! #(segel/set-annotations! segel-socket %)
     :clear! #(segel/clear-annotations! segel-socket)
     :arm! #(segel/arm-agent-seat! segel-socket %)
     :disarm! #(segel/disarm-agent-seat! segel-socket)
     :act! #(segel/act! segel-socket %1 %2)
     :approve! (if allow-test-cap
                 (fn [_ _] {:ok true})
                 #(biogate/approve! biogate/socket %1 %2))
     :now-ms #(quot (System/nanoTime) 1000000)
     :pause! #(Thread/sleep 30)
     :audit! #(facts/audit! task %1 %2)}))

;; ---------------------------------------------------------------- commands

(def ^:private exit-of
  {:drawn 0 :dry-run 0 :cleared 0 :done 0 :listening 0 :unsupported 1 :refused 3 :nothing-found 4 :nothing-said 4})

(defn- explain [{:keys [status refusal reason missing]}]
  (case status
    :unsupported (str "this segel build has no " missing " yet; nothing was drawn. Update segel, or use --dry-run.")
    :refused (str "refused: " (name refusal) (when reason (str " (" reason ")")))
    :nothing-found "found nothing on the screen for that prompt"
    :nothing-said "nothing was said"
    nil))

(defn- listen
  "Ends the running dictation and returns what was said, or nil. `eko dictation
  start` on key press begins it."
  [env asr]
  (let [bin (case asr
              "eko" "eko"
              "moonshine" (paths/moonshine env paths/project)
              (usage! "--asr is eko or moonshine"))
        {:keys [exit out]} (try (process/sh [bin "dictation" "stop" "--print"])
                                (catch java.io.IOException _
                                  (throw (ex-info (str "cannot run " bin) {:error :unavailable}))))]
    (case (long exit)
      0 (not-empty (str/trim out))
      4 nil
      (throw (ex-info (str bin " failed with exit " exit) {:error :unavailable})))))

(defn- start-listening!
  "Starts an eko dictation and says whether it did: not when one is running,
  which a connection to eko's socket shows, as in `eko dictation toggle`. An
  exit status would not do: `stop` answers silence and no dictation alike."
  [env]
  (let [socket (or (not-empty (get env "EKO_SOCKET")) (str (get env "XDG_RUNTIME_DIR" "/tmp") "/eko.sock"))]
    (when-not (wire/listening? socket)
      (when-not (try (zero? (:exit (process/sh ["eko" "dictation" "start"])))
                     (catch java.io.IOException _ false))
        (throw (ex-info "eko did not start a dictation" {:error :unavailable})))
      true)))

(defn- run [env {:keys [command prompt] :as opts}]
  (let [task (subs (str (random-uuid)) 0 8)]
    (case command
      "annotate" (do
                   (when (str/blank? prompt) (usage! "annotate needs a prompt"))
                   (when-let [image (:image opts)]
                     (when-not (and (fs/regular-file? image) (fs/readable? image)) (usage! "cannot read the picture " image)))
                   (broker/annotate! (port env opts task) prompt opts))
      "clear" (broker/clear! (port env opts task))
      "control" (let [steps (or (local/steps prompt) (usage! "control takes " local/step-help))]
                  (when (and (:allow-test-cap opts) (not (isolated? env opts)))
                    (usage! "--allow-test-cap needs the --segel-socket of an isolated test desktop"))
                  (broker/control! (port env opts task) task steps))
      "voice" (let [mode (:mode opts "annotate")]
                (when-not (#{"annotate" "control"} mode) (usage! "--mode is annotate or control"))
                (when (and (:toggle opts) (not= "eko" (:asr opts "eko"))) (usage! "--toggle works with eko only"))
                (if (and (:toggle opts) (start-listening! env))
                  {:status :listening}
                  (if-let [said (listen env (:asr opts "eko"))]
                    ;; Speech ends in a full stop, which no step or name wants.
                    (run env (assoc opts :command mode :prompt (str/replace said #"[.!?]+$" "")))
                    {:status :nothing-said}))))))

(defn -main [& argv]
  (let [env (into {} (System/getenv))
        say (fn [s] (binding [*out* *err*] (println (str "spejare: " (redact/scrub (redact/env-secrets env) s)))))
        code (try
               (if (some #{"-h" "--help" "help"} (take 1 argv))
                 (do (println usage) 0)
                 (let [result (run env (parse-args argv))]
                   (prn result)
                   (some-> (explain result) say)
                   (exit-of (:status result))))
               (catch clojure.lang.ExceptionInfo e
                 (case (:error (ex-data e))
                   :usage (do (say (ex-message e)) (binding [*out* *err*] (println usage)) 2)
                   (do (say (ex-message e)) 1))))]
    (gate/close!)
    (shutdown-agents)
    (System/exit code)))
