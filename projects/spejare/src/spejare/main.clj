(ns spejare.main
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [spejare.biogate :as biogate]
            [spejare.broker :as broker]
            [spejare.controls :as controls]
            [spejare.ctrl.computer :as computer]
            [spejare.ctrl.protocol :as proto]
            [spejare.facts :as facts]
            [spejare.gate :as gate]
            [spejare.local :as local]
            [spejare.loop :as sloop]
            [spejare.paths :as paths]
            [spejare.perceive :as perceive]
            [spejare.prefs :as prefs]
            [spejare.redact :as redact]
            [spejare.router :as router]
            [spejare.segel :as segel]
            [spejare.session :as session]
            [spejare.wire :as wire]))

(def usage
  "usage: spejare annotate PROMPT [--dry-run] [--image PATH]
       spejare clear
       spejare control PROMPT [--controls EDN-FILE] [--allow-test-cap]
       spejare do GOAL [--approval smart|per-step|dry-run] [--speed default|fastest] [--privacy hybrid|local-only] [--max-steps N] [--allow-test-cap]
       spejare guide GOAL [--privacy hybrid|local-only] [--max-steps N]
       spejare steer TEXT | pause | resume [NOTE] | abort | status | daemon
       spejare voice [--asr eko|moonshine] [--mode annotate|control|do|guide] [--toggle|--snapshot]
options: --segel-socket PATH (else SEGEL_SOCKET, runtime session socket, or /tmp/segel.sock)
         --session-socket PATH (else SPEJARE_SESSION_SOCKET or $XDG_RUNTIME_DIR/spejare-session.sock)
exit: 0 done, 1 failed or unavailable, 2 usage, 3 refused, 4 nothing found or said")

(def ^:private valued #{"--segel-socket" "--session-socket" "--image" "--asr" "--mode" "--controls"
                        "--approval" "--speed" "--privacy" "--max-steps"})
(def ^:private flags #{"--dry-run" "--allow-test-cap" "--toggle" "--snapshot"})

(def ^:private options
  {"annotate" #{"--segel-socket" "--image" "--dry-run"}
   "clear" #{"--segel-socket"}
   "control" #{"--segel-socket" "--allow-test-cap" "--controls"}
   "do" #{"--segel-socket" "--session-socket" "--allow-test-cap" "--approval" "--speed" "--privacy" "--max-steps"}
   "guide" #{"--segel-socket" "--session-socket" "--privacy" "--max-steps"}
   "steer" #{"--session-socket"}
   "pause" #{"--session-socket"}
   "resume" #{"--session-socket"}
   "abort" #{"--session-socket"}
   "status" #{"--session-socket"}
   "daemon" #{"--segel-socket" "--session-socket" "--allow-test-cap"}
   "voice" (into valued flags)})

(defn- usage! [& msg]
  (throw (ex-info (apply str msg) {:error :usage})))

(defn parse-args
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

(defn- session-socket [env] (segel/session-socket env))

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

(defn- snapshot-file [env]
  (if-let [dir (not-empty (get env "XDG_RUNTIME_DIR"))]
    (fs/path dir "spejare-voice.edn")
    (fs/path "/tmp" (str "spejare-voice-" (System/getProperty "user.name") ".edn"))))

(defn take-snapshot!
  [env]
  (let [file (snapshot-file env)]
    (try
      (when (and (fs/regular-file? file {:nofollow-links true})
                 (= (System/getProperty "user.name") (str (fs/owner file {:nofollow-links true}))))
        (let [{:keys [cursor elements] :as then} (edn/read-string (slurp (str file)))]
          (when (and (= 2 (count cursor)) (every? int? cursor) (vector? elements))
            then)))
      (catch Exception _ nil)
      (finally (try (fs/delete-if-exists file) (catch java.io.IOException _ nil))))))

(defn save-snapshot!
  [env obs]
  (let [file (snapshot-file env)]
    (take-snapshot! env)
    (try
      (fs/create-file file {:posix-file-permissions "rw-------"})
      (spit (str file) (pr-str (-> (select-keys obs [:cursor :hash])
                                   (assoc :elements (mapv #(select-keys % [:id :hash :x :y :w :h]) (:elements obs))))))
      (catch java.io.IOException _ (take-snapshot! env)))
    nil))

(defn as-pointed
  "NOW with the cursor of THEN, the snapshot from when the person began to
  speak, if what was under it then still shows unchanged in the same place."
  [then now]
  (let [spot #(some-> (local/window-at % (:cursor then)) (select-keys [:id :hash :x :y :w :h]))
        same? (when then
                (if-let [was (spot then)]
                  (and (:hash was) (= was (spot now)))
                  (and (:hash then) (= (:hash then) (:hash now)))))]
    (if same? (assoc now :cursor (:cursor then)) now)))

(defn- port
  [env {:keys [image allow-test-cap snapshot] :as opts} task tiers]
  (let [segel-socket (or (:segel-socket opts) (session-socket env))
        observe! #(segel/observe segel-socket (:secrets tiers))
        tiers (assoc tiers :observe! observe!)]
    {:observe! #(as-pointed snapshot (observe!))
     :locate (fn [prompt obs] (perceive/locate tiers prompt obs image))
     :warm-batch! (when-not image (fn [prompts obs] (perceive/warm-batch! tiers prompts obs)))
     :second-opinion (when (:local-vlm tiers) #(perceive/second-opinion tiers %))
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

(def ^:private exit-of
  {:drawn 0 :dry-run 0 :cleared 0 :done 0 :listening 0 :snapshotted 0 :steered 0 :ok 0
   :paused 0 :asking 0 :aborted 0 :stopped 0 :timeout 1 :failed 1 :unsupported 1
   :refused 3 :nothing-found 4 :nothing-said 4})

(defn- explain [{:keys [status refusal reason missing answer question]}]
  (case status
    :unsupported (str "this segel build has no " missing " yet; nothing was drawn. Update segel, or use --dry-run.")
    :refused (str "refused: " (name refusal) (when reason (str " (" reason ")")))
    :nothing-found "found nothing on the screen for that prompt"
    :nothing-said "nothing was said"
    :done (when answer answer)
    :asking (when question (str "question: " question))
    :paused "paused by human input; run `spejare resume` to continue"
    :aborted (str "aborted" (when reason (str " (" (name reason) ")")))
    :failed (str "failed" (when reason (str ": " reason)))
    nil))

(defn- pref-overrides [opts]
  (cond-> {}
    (:approval opts) (assoc :approval (keyword (str/lower-case (:approval opts))))
    (:speed opts) (assoc :speed (keyword (str/lower-case (:speed opts))))
    (:privacy opts) (assoc :privacy (keyword (str/lower-case (:privacy opts))))
    (:max-steps opts) (assoc :max-steps (or (parse-long (:max-steps opts))
                                            (usage! "--max-steps must be an integer")))))

(defn- loop-port
  [env opts task rcfg hooks]
  (let [segel-socket (or (:segel-socket opts) (session-socket env))
        ctrl (computer/make segel-socket (:secrets rcfg))
        observe! #(proto/observe! ctrl {})
        rcfg (assoc-in rcfg [:tiers :observe!] observe!)
        p (:prefs rcfg)]
    (merge
     {:observe! observe!
      :locate (fn [prompt obs] (router/ground rcfg prompt obs nil))
      :plan! (fn [req] (router/plan! rcfg req))
      :verify-visual (fn [b a cond-text] (router/verify-visual rcfg b a cond-text false))
      :second-opinion (when (get-in rcfg [:tiers :local-vlm]) #(router/safety-vet rcfg %))
      :capture-png! (fn [obs]
                      (let [[ow oh] (:output obs)]
                        (:bytes (proto/capture! ctrl obs {:x 0 :y 0 :w ow :h oh} {:format :png}))))
      :focus-window! #(proto/focus-window! ctrl %)
      :annotate! #(segel/set-annotations! segel-socket %)
      :clear! #(segel/clear-annotations! segel-socket)
      :arm! #(segel/arm-agent-seat! segel-socket %)
      :disarm! #(segel/disarm-agent-seat! segel-socket)
      :act! #(proto/act! ctrl %1 %2)
      :approve! (if (:allow-test-cap opts)
                  (fn [_ _] {:ok true})
                  #(biogate/approve! biogate/socket %1 %2))
      :speak! (when (:speak? p) #(session/speak-via-tala! (:secrets rcfg) %))
      :now-ms #(quot (System/nanoTime) 1000000)
      :sleep! #(Thread/sleep (long %))
      :audit! #(facts/audit! task %1 %2)}
     hooks)))

(defn- run-loop-session!
  [env opts req hooks]
  (let [rcfg (router/config env (merge (pref-overrides opts)
                                       (select-keys req [:approval :speed :privacy :max-steps])))
        task (:task req)
        lport (loop-port env opts task rcfg hooks)]
    (if (= :guide (:mode req))
      (sloop/guide! lport {:goal (:goal req) :prefs (:prefs rcfg)})
      (sloop/drive! lport {:task task
                           :goal (:goal req)
                           :mode (or (:mode req) :assisted-control)
                           :cage-isolated (boolean (:cage-isolated req))
                           :prefs (:prefs rcfg)}))))

(defn- session-sock [env opts]
  (or (:session-socket opts) (session/socket-path env)))

(defn- listen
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
  [env]
  (let [socket (or (not-empty (get env "EKO_SOCKET")) (str (get env "XDG_RUNTIME_DIR" "/tmp") "/eko.sock"))]
    (when-not (wire/listening? socket)
      (when-not (try (zero? (:exit (process/sh ["eko" "dictation" "start"])))
                     (catch java.io.IOException _ false))
        (throw (ex-info "eko did not start a dictation" {:error :unavailable})))
      true)))

(defn- snapshot-now!
  [env opts]
  (let [{:keys [secrets]} (perceive/config env)]
    (try (save-snapshot! env (segel/observe (or (:segel-socket opts) (session-socket env)) secrets))
         (catch clojure.lang.ExceptionInfo _ (take-snapshot! env)))))

(defn- begin!
  [env opts]
  (let [secrets (try
                  (let [{:keys [secrets]} (perceive/config env)]
                    (when (start-listening! env) secrets))
                  (catch Exception e (take-snapshot! env) (throw e)))]
    (when secrets
      (try (save-snapshot! env (segel/observe (or (:segel-socket opts) (session-socket env)) secrets))
           (catch clojure.lang.ExceptionInfo _ (take-snapshot! env)))
      true)))

(defn- run [env {:keys [command prompt] :as opts}]
  (let [task (subs (str (random-uuid)) 0 8)]
    (case command
      "annotate" (do
                   (when (str/blank? prompt) (usage! "annotate needs a prompt"))
                   (when-let [image (:image opts)]
                     (when-not (and (fs/regular-file? image) (fs/readable? image)) (usage! "cannot read the picture " image)))
                   (broker/annotate! (port env opts task (perceive/config env)) prompt opts))
      "clear" (broker/clear! (port env opts task nil))
      "control" (let [steps (if-let [cfile (:controls opts)]
                              (do
                                (when-not (and (fs/regular-file? cfile) (fs/readable? cfile))
                                  (usage! "cannot read controls file " cfile))
                                (let [snap (edn/read-string (slurp cfile))
                                      res (controls/compile-dsl prompt snap)]
                                  (if (:ok res)
                                    (:steps res)
                                    (usage! "invalid control DSL: " (pr-str (dissoc res :ok))))))
                              (or (local/steps prompt) (usage! "control takes " local/step-help)))]
                  (when (and (:allow-test-cap opts) (not (isolated? env opts)))
                    (usage! "--allow-test-cap needs the --segel-socket of an isolated test desktop"))
                  (if (empty? steps)
                    {:status :done :actions 0}
                    (broker/control! (port env opts task (perceive/config env)) task steps)))
      "do" (do
             (when (str/blank? prompt) (usage! "do needs a goal"))
             (when (and (:allow-test-cap opts) (not (isolated? env opts)))
               (usage! "--allow-test-cap needs the --segel-socket of an isolated test desktop"))
             (let [rcfg (router/config env (pref-overrides opts))
                   lport (loop-port env opts task rcfg {})]
               (sloop/drive! lport {:task task
                                    :goal prompt
                                    :mode :assisted-control
                                    :prefs (:prefs rcfg)})))
      "guide" (do
                (when (str/blank? prompt) (usage! "guide needs a goal"))
                (let [rcfg (router/config env (pref-overrides opts))
                      lport (loop-port env opts task rcfg {})]
                  (sloop/guide! lport {:goal prompt :prefs (:prefs rcfg)})))
      "steer" (do
                (when (str/blank? prompt) (usage! "steer needs text"))
                (let [r (session/request! (session-sock env opts) {:op :steer :text prompt})]
                  (assoc r :status (if (:ok r) :steered :failed))))
      "pause" (let [r (session/request! (session-sock env opts) {:op :pause})]
                (assoc r :status (if (:ok r) :paused :failed)))
      "resume" (let [r (session/request! (session-sock env opts)
                                         (cond-> {:op :resume}
                                           (not (str/blank? prompt)) (assoc :note prompt)))]
                 (assoc r :status (if (:ok r) :ok :failed)))
      "abort" (let [r (session/request! (session-sock env opts) {:op :abort})]
                (assoc r :status (if (:ok r) :aborted :failed)))
      "status" (let [sock (session-sock env opts)]
                 (if (wire/listening? sock)
                   (assoc (session/request! sock {:op :status}) :status :ok)
                   {:status :ok :running false :state :stopped :socket sock}))
      "daemon" (do
                 (when (and (:allow-test-cap opts) (not (isolated? env opts)))
                   (usage! "--allow-test-cap needs the --segel-socket of an isolated test desktop"))
                 (session/serve! (session-sock env opts)
                                 (fn [req hooks] (run-loop-session! env opts req hooks))
                                 {:block? true})
                 {:status :done})
      "voice" (let [mode (:mode opts "annotate")]
                (when-not (#{"annotate" "control" "do" "guide"} mode) (usage! "--mode is annotate, control, do or guide"))
                (when (and (:toggle opts) (:snapshot opts)) (usage! "use either --toggle or --snapshot"))
                (when (and (:toggle opts) (not= "eko" (:asr opts "eko"))) (usage! "--toggle works with eko only"))
                (cond
                  (:snapshot opts) (do (snapshot-now! env opts) {:status :snapshotted})
                  (and (:toggle opts) (begin! env opts)) {:status :listening}
                  :else (let [then (take-snapshot! env)]
                          (if-let [said (listen env (:asr opts "eko"))]
                            (let [spoken (local/spoken (str/replace said #"[.!?]+$" ""))
                                  sock (session-sock env opts)]
                              (if (session/active-session? sock)
                                (let [r (session/request! sock (cond-> {:op :steer :text spoken}
                                                                 (:cursor then) (assoc :cursor (:cursor then))))]
                                  (assoc r :status (if (:ok r) :steered :failed) :text spoken))
                                (run env (assoc opts :command mode :prompt spoken :snapshot then))))
                            {:status :nothing-said})))))))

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
    (wire/close-all!)
    (shutdown-agents)
    (System/exit code)))
