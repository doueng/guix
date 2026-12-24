(ns varv.session
  "A conversation: its transcript, REPL and model engine, reported as events.

  Events are maps with a :type of :text, :thought, :tool-call, :tool-result or
  :usage."
  (:require [babashka.fs :as fs]
            [varv.checkpoint :as checkpoint]
            [varv.conversation :as conversation]
            [varv.delimiters :as delimiters]
            [varv.inbox :as inbox]
            [varv.limits :as limits]
            [varv.repl :as repl]
            [varv.runs :as runs]
            [varv.sysenv :as sysenv]
            [varv.transcript :as transcript]
            [varv.usage :as usage]
            [varv.wake :as wake]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:private max-rounds 100)

(defn- cap [s n]
  (if (<= (count s) n)
    s
    (let [half (quot n 2)]
      (str (subs s 0 half) "\n[... " (- (count s) n) " chars elided ...]\n" (subs s (- (count s) half))))))

(defn render [{:keys [out err value]} max-chars]
  (cap (->> [(when (seq out) (str "out:\n" (str/trimr out)))
             (when (seq err) (str "err:\n" (str/trimr err)))
             (when value (str "=> " value))]
            (remove nil?)
            (str/join "\n"))
       max-chars))

(defn spill!
  "TEXT for the model. When it is longer than MAX-CHARS, the full text is saved
  under the conversation's outputs/ directory and the capped text starts with
  its path."
  [s id text max-chars]
  (if (<= (count text) max-chars)
    text
    (let [f (fs/path (conversation/file (:dir @s) :outputs) (str (str/replace (str id) #"[^A-Za-z0-9_.-]" "_") ".txt"))]
      (fs/create-dirs (fs/parent f))
      (spit (str f) text)
      (str "[varv] Full output (" (count text) " chars) saved to " f ". "
           (if (:sandbox? @s)
             "Your sandbox cannot read files; filter or select keys in Clojure instead."
             "Read parts with read-lines.")
           "\n"
           (cap text max-chars)))))

(defn new-session
  "DIR holds the transcript and logs, INIT is loaded into every new REPL, CWD is
  where the REPL runs with ENV added to its environment, MODEL names the engine
  MAKE-ENGINE builds, and EMIT receives every event. A SANDBOX? session, the super-agent's Router, evaluates in
  varv.super.sandbox instead of the REPL's own namespace and keeps no checkpoint. The REPL keeps its port file in DIR even after /resume
  moves the transcript, so a front end finds it under the id it started with."
  [{:keys [dir init cwd model make-engine emit notes env sandbox? effort]}]
  (let [messages (transcript/load-messages dir)
        {:keys [input at-ms]} (when (seq messages) (runs/last-llm dir))
        chain-teq (if (seq messages) (runs/chain-teq dir) 0.0)]
    (atom {:dir dir :repl-dir dir :init init :cwd (or cwd (str (fs/cwd))) :env env :sandbox? (boolean sandbox?)
           :effort effort
           :model model :make-engine make-engine :engine (make-engine model)
           :emit (or emit (fn [_])) :notes (vec notes)
           :messages messages
           :interrupted false :evaluating false :cancel nil
           :manifest repl/defaults :repl nil :spent 0.0 :limits nil
           :context-size nil :last-input input :last-request-ms at-ms :chain-teq chain-teq :turn-usage nil
           :born-ms (System/currentTimeMillis) :resources-at (System/currentTimeMillis)
           :code-lock (Object.) :taken {}})))

(defn mail-root
  "The directory whose mailbox/ holds S's mail: the rollover root of the
  conversation S is on, which /resume can change."
  [s]
  (conversation/root (:dir @s)))

(def mail-wake
  "The prompt a front end sends when the mailbox has mail. The session puts the
  mail in its place."
  "[mail]")

(defn- mail-tag
  "The tag that marks MESSAGE where it is handed to the model."
  [{:keys [id kind]}]
  (str (if (= "steer" kind) "[Steering " "[Mail ") id "]"))

(defn- held?
  "Whether S's transcript already holds MESSAGE: a session that died between
  recording it and deleting its file finds the file again when it restarts."
  [s message]
  (let [tag (mail-tag message)]
    (boolean (some #(and (#{"user" "tool"} (:role %)) (string? (:content %)) (str/includes? (:content %) tag))
                   (:messages @s)))))

(defn- claimable
  "S's mailbox messages that no input holds yet. A cancel is a control, not mail,
  and a cancelled session takes nothing. A message the transcript already holds
  is removed unread, so it is delivered once."
  [s]
  (when-not (:cancelled @s)
    (let [root (mail-root s)]
      (doall
       (remove #(or (= "cancel" (:kind %))
                    (contains? (:taken @s) (:id %))
                    (when (held? s %) (inbox/ack! {:root root} (:id %)) true))
               (inbox/pending root))))))

(defn take-mail!
  "Claim S's pending mailbox messages, serialized with evaluation, as the text
  that hands them to the model, or nil when there are none."
  [s]
  (locking (:code-lock @s)
    (let [messages (claimable s)]
      (when (seq messages)
        (swap! s update :taken into (map (juxt :id mail-tag) messages))
        (str/join "\n\n" (map #(str (mail-tag %) " " (str/replace-first (:text %) #"^\[Steering\] " "")) messages))))))

(defn emit! [s event]
  ((:emit @s) event))

(defn record! [s msg]
  (transcript/append! (:dir @s) msg)
  (swap! s update :messages conj msg)
  (when (#{"user" "tool"} (:role msg))
    (locking (:code-lock @s)
      (doseq [[id tag] (:taken @s)
              :when (str/includes? (or (:content msg) "") tag)]
        (inbox/ack! {:root (mail-root s)} id)
        (swap! s update :taken dissoc id)))))

(defn trace-run!
  "Append a run of KIND that started at START-MS to the current turn's trace.
  FIELDS can override the default \"ok\" :status."
  [s kind start-ms fields]
  (let [{:keys [dir trace model manifest]} @s
        turn? (= "turn" kind)]
    (runs/append! dir start-ms
                  (merge {:id (if turn? trace (str (random-uuid))) :trace trace :parent (when-not turn? trace)
                          :kind kind :model model :effort (some-> (:effort manifest) name) :status "ok"}
                         fields))))

(defn- sample-fields
  "The run fields of one model reply."
  [{:keys [message usage truncated interrupted]}]
  (cond-> {:usage (select-keys usage [:input :cached :written :output :thinking :cost])
           :tool-calls (count (:tool_calls message))}
    truncated (assoc :truncated true)
    interrupted (assoc :status "interrupted")))

(defn- traced-sample!
  "Call the engine's sample function and record the request as an llm run."
  [s req opts]
  (let [start (System/currentTimeMillis)]
    (try (let [r ((:sample (:engine @s)) req opts)]
           (trace-run! s "llm" start (sample-fields r))
           r)
         (catch Exception e
           (trace-run! s "llm" start {:status "error" :error (ex-message e)})
           (throw e)))))

(defn- checkpoint-path
  "The conversation's checkpoint. It lives with the transcript, so /resume brings the definitions back."
  [s]
  (conversation/file (:dir @s) :checkpoint))

(defn start-repl!
  "Start the REPL, load init and replay the checkpoint. Returns a problem description or nil."
  [s]
  (let [{:keys [repl-dir init cwd env]} @s
        conn (repl/start! {:dir repl-dir :cwd cwd :env env
                           :heap (get-in @s [:manifest :repl-heap] (:repl-heap repl/defaults))})
        r (when (and init (fs/exists? init))
            (repl/eval! conn (str "(load-file " (pr-str (str init)) ")") 30000))]
    (swap! s assoc :repl conn :repl-ns "user" :checkpoint (checkpoint/replay! (checkpoint-path s) conn))
    (when (or (:timeout r) (:died r) (:error? r))
      (str "Loading " init " failed:\n" (render r 4000)))))

(defn- after-restart
  "What the last restart did to the model's definitions, for its messages."
  [s]
  (let [{:keys [restored failed quarantined error]} (:checkpoint @s)]
    (cond quarantined
          (str "init.clj was reloaded, but replaying the checkpoint failed (" error "), so it was moved to "
               quarantined " and live definitions are gone.")
          restored
          (str "init.clj was reloaded and " restored (if (= 1 restored) " definition was" " definitions were")
               " restored from the checkpoint."
               (when (seq failed)
                 (str " These failed on replay and were dropped: "
                      (str/join "; " (map (fn [[source err]] (str source " (" err ")")) failed)))))
          :else "live definitions are gone and init.clj was reloaded.")))

(defn- collect-garbage!
  "Have the REPL collect garbage while no one waits on it, so it gives back the
  heap a big evaluation left behind (docs/varv-memory.html)."
  [s]
  (when-let [conn (:repl @s)]
    (future (repl/call conn "(System/gc)" 10000))))

(defn restart-repl! [s]
  (some-> (:repl @s) repl/kill!)
  (start-repl! s))

(defmulti turn!
  "Run the model on the transcript, whose last message is the user's."
  (fn [s] (get-in @s [:engine :kind])))

(defmulti stop-engine!
  "Release whatever the engine keeps running between turns."
  (fn [s] (get-in @s [:engine :kind])))

(defmethod stop-engine! :default [_] nil)

(defn- delete-if-unused! [dir]
  (when (and dir (fs/directory? dir)
             (every? #(conversation/bookkeeping (str (fs/file-name %))) (fs/list-dir dir)))
    (fs/delete-tree dir)))

(defn close!
  "Stop the engine and the REPL. A session nobody talked to leaves no folder behind for /resume to skip."
  [s]
  (stop-engine! s)
  (some-> (:repl @s) repl/kill!)
  (delete-if-unused! (:repl-dir @s)))

(defn interrupt!
  "Abort the model's turn, killing the REPL if it is evaluating."
  [s]
  (let [{:keys [cancel evaluating repl]} @s]
    (swap! s assoc :interrupted true)
    (some-> cancel (apply []))
    (when evaluating
      ;; sh commands run detached to survive a deadline, so killing the REPL alone would leave them running.
      (some-> repl (repl/call "(when-let [f (resolve 'varv.env/kill-running!)] (f))" 2000))
      (some-> repl repl/kill!))))

(defn receive-control!
  "Act on a typed cancellation at once, outside the front end turn lock: mark
  S cancelled so no mailbox message starts another turn, interrupt, then
  remove the message, which tells its sender. Returns true when MESSAGE was a
  control."
  [s {:keys [id kind]}]
  (when (= "cancel" kind)
    (swap! s assoc :cancelled true)
    (interrupt! s)
    (inbox/ack! {:root (mail-root s)} id)
    true))

(defn watch-controls!
  "For a front end that has no mailbox poller of its own, such as ACP: watch
  S's mailbox and act on each cancellation as it arrives. Returns a function
  that stops the watch."
  [s & {:keys [scan-ms] :or {scan-ms 10000}}]
  ;; The sender's SIGUSR2 pokes the waker (inbox/mail-waker, T467); SCAN-MS
  ;; is only the fallback for a lost signal.
  (let [stopped (atom false)
        w (inbox/mail-waker)]
    (doto (Thread. #(do (while (not @stopped)
                          (try (doseq [m (inbox/pending (mail-root s))]
                                 (receive-control! s m))
                               (catch Exception e (binding [*out* *err*] (println "varv controls:" (ex-message e)))))
                          (wake/wait! w scan-ms))
                        (inbox/drop-waker! w)))
      (.setDaemon true) (.start))
    #(do (reset! stopped true) (wake/poke! w))))

(defn mailbox-handler
  "The mailbox poller's DELIVER for a terminal session S. A cancellation acts at
  once and never starts a turn. Other messages wake S one at a time, and the
  turn takes all mail waiting, so a burst becomes one turn. Once S is cancelled
  a message is removed unread. PROMPT! runs a turn, SHOW! prints a line, ACK!
  removes a message."
  [s {:keys [prompt! show! ack!]}]
  (let [exec (java.util.concurrent.Executors/newSingleThreadExecutor
              (reify java.util.concurrent.ThreadFactory
                (newThread [_ r] (doto (Thread. ^Runnable r) (.setDaemon true)))))]
    (fn [{:keys [id text] :as message}]
      (if (receive-control! s message)
        (show! text)
        (.execute exec
                  (fn []
                    (try
                      (if (:cancelled @s)
                        (ack! id)
                        (do (show! text) (prompt! mail-wake)))
                      (catch Exception e (show! (str "mailbox: " (ex-message e)))))))))))

(defn- add-request [turn {:keys [input cached written output thinking cache] :as request}]
  (-> (or turn {})
      (update :requests (fnil inc 0))
      (update :input (fnil + 0) input)
      (update :cached (fnil + 0) cached)
      (update :written (fnil + 0) (or written 0))
      (update :output (fnil + 0) (or output 0))
      (update :thinking (fnil + 0) (or thinking 0))
      (cond-> (= :miss cache) (update :misses (fnil conj []) (select-keys request [:n :ratio :input])))))

(defn add-usage!
  "Account for one usage report, a map of :input :cached :written :output
  :thinking :cost and :size, any of which may be missing. A report with :input
  is one model request, classified against the request before it: :cold when
  there was none to reuse, :miss when less than half of that request's input
  was read back from the cache, and :hit otherwise."
  [s {:keys [input cost size] :as report}]
  (let [{:keys [last-input turn-usage]} @s
        cached (or (:cached report) 0)
        request (when input
                  (assoc (select-keys report [:input :written :output :thinking])
                         :cached cached
                         :effort (:effort (:manifest @s))
                         :n (inc (:requests turn-usage 0))
                         :cache (cond (nil? last-input) :cold
                                      (< cached (* 0.5 last-input)) :miss
                                      :else :hit)
                         :ratio (if (pos? input) (/ (double cached) input) 0.0)))
        st (swap! s #(cond-> (-> % (update :spent + (or cost 0))
                                 (update-in [:turn-usage :cost] (fnil + 0) (or cost 0)))
                       size (assoc :context-size size)
                       request (-> (assoc :last-input input :last-request-ms (System/currentTimeMillis))
                                   (update :chain-teq (fnil + 0.0) (runs/token-equivalents report))
                                   (update :turn-usage add-request request))))]
    (emit! s {:type :usage :used (:last-input st) :size (:context-size st) :spent (:spent st)
              :request request})))

(defn- prompt-key [p]
  ((juxt :model :effort :system :tool-description) p))

(defn- record-prompt!
  "Append the prompt to prompts.jsonl when it differs from the conversation's
  last recorded one, so the transcript says what the model was told."
  [s system]
  (let [{:keys [dir model manifest messages recorded-prompt]} @s
        p {:at (count messages) :time (str (java.time.Instant/now)) :model model
           :effort (some-> (:effort manifest) name) :system system
           :tool-description (:tool-description manifest)}
        last-key (if (= dir (first recorded-prompt))
                   (second recorded-prompt)
                   (some-> (peek (transcript/load-prompts dir)) prompt-key))]
    (when (not= last-key (prompt-key p))
      (transcript/append-prompt! dir p))
    (swap! s assoc :recorded-prompt [dir (prompt-key p)])))

(defn system-prompt!
  "Refresh the manifest and return the system prompt, noting invalid entries.
  Session :effort or VARV_EFFORT overrides the default effort when the manifest
  does not set :effort explicitly; Fable models otherwise default to high."
  [s]
  (let [{:keys [manifest explicit problems]} (repl/manifest (:repl @s))
        override-effort (when-not (contains? explicit :effort)
                          (or (:effort @s) (not-empty (sysenv/getenv "VARV_EFFORT"))))
        manifest (cond
                   override-effort (assoc manifest :effort override-effort)
                   (and (not (contains? explicit :effort))
                        (some-> (:model @s) str (str/includes? "fable")))
                   (assoc manifest :effort "high")
                   :else manifest)
        _ (swap! s assoc :manifest manifest)
        system (cond-> (:system manifest)
                 (seq problems) (str "\n\n[varv] varv.env/manifest is invalid, so these defaults apply:\n"
                                     (str/join "\n" problems)))]
    (record-prompt! s system)
    system))

(def ^:private max-extension-ms
  "How far past its deadline an evaluation may run when a helper such as job-wait asks for it."
  600000)

(defn- deadline-file [s] (conversation/file (:repl-dir @s) :deadline))

(defn- extended-until
  "The instant the REPL asked this evaluation's deadline to move to, capped at CAP."
  [s cap]
  (fn [] (some-> (try (slurp (deadline-file s)) (catch Exception _ nil)) str/trim parse-long (min cap))))

(defn- name-hint
  "For an evaluation that failed on an unresolved symbol, the names varv.env/similar-names offers, as a line for the
  model, or nil."
  [s r]
  (when-let [[_ sym] (and (:error? r) (re-find #"Unable to resolve symbol: ([^\s\[\]]+)" (str (:err r))))]
    (let [{:keys [value]} (repl/call (:repl @s) (str "(when-let [f (resolve 'varv.env/similar-names)] (vec (f " (pr-str sym) ")))") 5000)]
      (when (seq value) (str "\n[varv] Similar names: " (str/join ", " value))))))

(def resources-every-ms
  "How often a tool result carries the resources line."
  (* 15 60 1000))

(def ^:private window-labels
  {:five_hour "5h" :seven_day "7d" :seven_day_opus "7d Opus" :seven_day_sonnet "7d Sonnet"})

(defn- dur [ms]
  (let [m (quot (max 0 ms) 60000)]
    (if (< m 60) (str m "m") (format "%dh%02dm" (quot m 60) (rem m 60)))))

(def window-teq
  "Approximate Opus input-token equivalents in one 5-hour subscription window (T416)."
  22000000.0)

(defn resources-line
  "The [varv] line on what session ST has used at NOW (epoch ms): time since
  it started, context against the continuation threshold (rollover-due?'s),
  cumulative thread spend in token-equivalents, and the usage windows Claude
  Code last reported."
  [{:keys [born-ms last-input context-size manifest limits chain-teq]} now]
  (let [limit (cond-> (:rollover-at-tokens manifest) context-size (min (long (* 0.8 context-size))))
        teq (double (or chain-teq 0.0))
        pct (when (pos? teq) (Math/round (* 100.0 (/ teq window-teq))))
        windows (for [[k {:keys [utilization resetsAt]}] (sort-by key limits)
                      :when (number? utilization)
                      :let [reset (when (number? resetsAt) (cond-> (long resetsAt) (< resetsAt 100000000000) (* 1000)))]]
                  (str (get window-labels (keyword k) (name k)) " window " (Math/round (* 100.0 utilization)) "% used"
                       (when reset (str ", resets in " (dur (- reset now))))))]
    (str "[varv] Resources: " (dur (- now born-ms)) " since this session started"
         (when (and last-input limit)
           (str "; context " (quot last-input 1000) "k of " (quot limit 1000) "k tokens before a continuation session"))
         (when (pos? teq)
           (str "; thread spent " (format "%.1fM" (/ teq 1e6)) " teq (" pct "% of a 5h window)"))
         (when (seq windows) (str "; " (str/join ", " windows)))
         (if (and pct (>= pct 50))
           ". Over half a 5h window spent on this thread: wrap up soon or ask the person before spending more."
           ". Keep context lean; a usage limit pauses you and resumes you after its reset."))))

(defn run-code!
  "Evaluate CODE for tool call ID, healing a truncated form or extra trailing
  closers first. Emits the call and its result and returns the text the model
  sees."
  [s id code]
  (locking (:code-lock @s)
    (emit! s {:type :tool-call :id id :code code})
    (let [start (System/currentTimeMillis)
          {:keys [repl manifest interrupted sandbox?]} @s
          {:keys [content note]} (delimiters/repair code)
          sent (cond->> (or content code)
                 sandbox? (pr-str)
                 sandbox? (format "((requiring-resolve 'varv.super.sandbox/eval!) %s)"))
          r (when-not interrupted
              (swap! s assoc :evaluating true)
              (fs/delete-if-exists (deadline-file s))
              (repl/announce-deadline! repl (:deadline-ms manifest))
              (try (repl/eval! repl sent (:deadline-ms manifest)
                               (extended-until s (+ start (:deadline-ms manifest) max-extension-ms)))
                   (finally (swap! s assoc :evaluating false))))
          _ (trace-run! s "tool" start
                        (cond-> {:tool-call-id id :chars (count (render r Long/MAX_VALUE))
                                 :status (cond (:interrupted @s) "interrupted"
                                               (or (:timeout r) (:died r) (:error? r)) "error"
                                               :else "ok")}
                          (or (:timeout r) (:died r)) (assoc :restart true)))
          [text status]
          (cond interrupted
                ["Skipped because the user interrupted." :failed]
                (or (:timeout r) (:died r))
                (let [why (cond (:interrupted @s) "The user interrupted the evaluation."
                                (:timeout r) (str "Timed out after " (:deadline-ms manifest) " ms.")
                                :else "The REPL process exited.")
                      init-problem (restart-repl! s)
                      partial (spill! s id (render r Long/MAX_VALUE) (:max-output-chars manifest))]
                  [(str why " The REPL process was killed and restarted, so " (after-restart s)
                        (when init-problem (str "\n" init-problem))
                        (when (seq partial) (str "\nOutput before that:\n" partial)))
                   :failed])
                :else
                (do (when-not (or (:error? r) sandbox?)
                      (checkpoint/record! (checkpoint-path s) repl (or content code) (symbol (:repl-ns @s "user")))
                      (when (:ns r) (swap! s assoc :repl-ns (:ns r))))
                    [(str (spill! s id (render r Long/MAX_VALUE) (:max-output-chars manifest)) (when-not sandbox? (name-hint s r)))
                     (if (:error? r) :failed :completed)]))
          text (cond->> text note (str note "\n"))]
      (let [text (if-let [mail (take-mail! s)] (str mail "\n\n" text) text)
            now (System/currentTimeMillis)
            resources? (and (not sandbox?) (>= (- now (:resources-at @s now)) resources-every-ms))
            text (if resources?
                   (do (swap! s assoc :resources-at now) (str text "\n\n" (resources-line @s now)))
                   text)]
        (emit! s {:type :tool-result :id id :code code :text text :status status})
        text))))

(def tool-input-schema
  {:type "object"
   :properties {:code {:type "string" :description "Clojure source to evaluate."}}
   :required ["code"]})

(defn- call-tool! [s {:keys [id function]}]
  (let [code (try (:code (json/parse-string (:arguments function) true)) (catch Exception _ nil))]
    (cond (not= "clojure" (:name function)) (str "Unknown tool " (:name function) ". The only tool is clojure.")
          (not (string? code)) "Arguments must be JSON of the form {\"code\": \"...\"}."
          :else (run-code! s id code))))

(defn- note! [s text]
  (emit! s {:type :text :text (str "[varv] " text "\n\n")}))

(defn rollover-due?
  "Whether the last request's input reached :rollover-at-tokens, or most of the
  model's window when that is smaller."
  [s]
  (let [{:keys [last-input context-size manifest interrupted]} @s]
    (and last-input (not interrupted)
         (>= last-input (cond-> (:rollover-at-tokens manifest)
                          context-size (min (long (* 0.8 context-size))))))))

(defn cold-wake?
  "Whether session S has been idle past :cold-wake-minutes with at least
  :cold-wake-tokens in context, so waking it would rewrite a cold 1-hour
  prompt cache at 2x instead of starting fresh."
  ([s] (cold-wake? s (System/currentTimeMillis)))
  ([s now]
   (let [{:keys [last-input last-request-ms manifest interrupted]} @s
         mins (:cold-wake-minutes manifest)
         tokens (:cold-wake-tokens manifest)]
     (boolean (and last-input last-request-ms (not interrupted) mins tokens
                   (>= last-input tokens)
                   (>= (- now last-request-ms) (* 60000 (long mins))))))))

(defn- last-user-message
  "The text of the last user message of MESSAGES that is not one of varv's own
  notes, clipped to N characters."
  [messages n]
  (when-let [text (some #(let [c (:content %)]
                           (when (and (= "user" (:role %)) (string? c) (not (str/blank? c)) (not (str/starts-with? c "[varv] ")))
                             (str/trim c)))
                        (rseq (vec messages)))]
    (if (> (count text) n) (str (subs text 0 n) " [...]") text)))

(defn- roll-over!
  "Move S to a new conversation that links back to this one, keeping the REPL.
  Returns the notice for the model. WHY is :context (default) or :cold-wake.
  A SANDBOX? session, the Router, cannot read the old transcript, so its notice
  points at the event log instead and quotes its last user message."
  ([s] (roll-over! s :context))
  ([s why]
   (let [{:keys [dir messages last-input sandbox?]} @s
         id (transcript/new-id)
         cold? (= :cold-wake why)]
     (stop-engine! s)
     (let [new-dir (conversation/continue! dir id)
           checkpoint (checkpoint-path s)]
       (when (fs/exists? checkpoint) (fs/copy checkpoint (conversation/file new-dir :checkpoint)))
       (swap! s assoc :dir new-dir :messages [] :last-input nil :last-request-ms nil :turn-from 0))
     (note! s (if cold?
                (str "Prompt cache went cold while idle (" last-input " tokens), so this continues fresh in conversation " id ".")
                (str "Context reached " (or last-input "the model's limit of") " tokens, so this continues in conversation " id ".")))
     (str "This is a continuation session. "
          (if cold?
            "The previous session's prompt cache expired while idle, so varv started fresh instead of rewriting it. "
            "The previous session ended because its context filled up. ")
          (if sandbox?
            (str "Your sandbox cannot read its transcript, so get context as you need it from (super-events {:after seq}), "
                 "(super-threads) and (super-thread id), rather than all up front. ")
            (str "Its transcript has " (count messages) " messages, one JSON object per line with role, content and tool_calls, in "
                 (conversation/file dir :messages) ". "
                 "Get context from it only as you need it, during the session, rather than reading it all up front. "
                 "It can start with a link to an earlier session. "))
          "The REPL kept running, so live definitions remain."
          (when-let [m (and sandbox? (last-user-message messages 1500))]
            (str "\n\nYour last user message, copied from the old transcript: " m))))))

(defn continue-mid-turn!
  "Roll over during a turn, leaving a user message that resumes the work."
  [s]
  (record! s {:role "user"
              :content (str "[varv] " (roll-over! s)
                            " It ended in the middle of a turn, so read its last user request and its latest messages, then carry on with that work.")}))

(defn- sample! [s system messages]
  (let [{:keys [manifest dir]} @s]
    (try
      (traced-sample!
       s
       {:messages (into [{:role "system" :content system}] messages)
        :tools [{:type "function"
                 :function {:name "clojure" :description (:tool-description manifest)
                            :parameters tool-input-schema}}]
        :effort (:effort manifest)
        :max-tokens (:max-tokens manifest)
        :session-id (str (fs/file-name dir))}
       {:on-text #(when (seq %) (emit! s {:type :text :text %}))
        :on-thought #(when (seq %) (emit! s {:type :thought :text %}))
        :on-open #(swap! s assoc :cancel %)
        :on-retry #(note! s %)})
      (finally (swap! s assoc :cancel nil)))))

(def quiet-rounds
  "Tool rounds in a row without text for the user before varv asks for an update."
  5)

(def ^:private max-reminders 3)

(def cut-off-call
  "[varv] Your reply hit the model's output limit, so this call's code is incomplete and did not run. Split the work into smaller evaluations.")

(defn- close-cut-off-call
  "MESSAGE with its last call's arguments replaced by {} when the output limit
  left them as invalid JSON, which providers reject in later requests."
  [message]
  (let [i (dec (count (:tool_calls message)))
        args (get-in message [:tool_calls i :function :arguments])]
    (if (try (json/parse-string args) true (catch Exception _ false))
      message
      (assoc-in message [:tool_calls i :function :arguments] "{}"))))

(def quiet-reminder
  "[varv] The user hasn't heard from you in a while. In your next reply, write one sentence on what you're doing and make your next tool call in the same reply.")

(def after-reminder
  "A text-only reply right after the reminder may be the status line rather than the end of the work."
  "[varv] If the task is not finished, continue with your next tool call. Otherwise give your final answer.")

(defmethod turn! :loop [s]
  (loop [round 1 overflowed false quiet 0 reminders 0 reminded false]
    (let [system (system-prompt! s)
          _ (when (rollover-due? s) (continue-mid-turn! s))
          _ (when-let [mail (take-mail! s)] (record! s {:role "user" :content mail}))
          result (when-not (:interrupted @s)
                   (try (sample! s system (:messages @s))
                        (catch clojure.lang.ExceptionInfo e
                          (if (and (:overflow (ex-data e)) (not overflowed)) ::overflow (throw e)))))]
      (if (= ::overflow result)
        (do (continue-mid-turn! s)
            (when-not (:interrupted @s) (recur round true quiet reminders reminded)))
        (let [{:keys [message usage truncated]} result
              message (cond-> message
                        (:interrupted @s) (dissoc :tool_calls)
                        (and truncated (seq (:tool_calls message))) close-cut-off-call)
              calls (:tool_calls message)]
          (when (or (seq (:content message)) (seq calls))
            (record! s message))
          (when usage
            (add-usage! s usage))
          (when (and truncated (empty? calls) (not (:interrupted @s)))
            (note! s "The reply hit the model's output limit and was cut off."))
          (cond
            (seq calls)
            ;; Recorded into the tool result so every later request's prefix (prompt cache) stays the same.
            (let [quiet (if (str/blank? (:content message)) (inc quiet) 0)
                  remind? (and (>= quiet quiet-rounds) (< reminders max-reminders))
                  last-id (:id (peek calls))]
              (doseq [call calls]
                (let [text (if (and truncated (= last-id (:id call)))
                             cut-off-call
                             (call-tool! s call))]
                  (record! s {:role "tool" :tool_call_id (:id call)
                              :content (cond-> text (and remind? (= last-id (:id call)))
                                         (str "\n\n" quiet-reminder))})))
              (cond (:interrupted @s) nil
                    (< round max-rounds) (recur (inc round) false (if remind? 0 quiet) (cond-> reminders remind? inc) remind?)
                    :else (swap! s update :notes conj (str "The previous turn stopped after " max-rounds " tool rounds."))))

            (and reminded (not truncated) (not (:interrupted @s)) (< round max-rounds))
            (do (record! s {:role "user" :content after-reminder})
                (recur (inc round) false 0 reminders false))))))))

(defn set-model! [s model]
  (let [engine ((:make-engine @s) model)]
    (stop-engine! s)
    (swap! s assoc :model model :engine engine :last-input nil :context-size nil)
    (emit! s {:type :model :model model})
    model))

(defn- conversation-ids
  "The other saved conversations beside this one, newest first."
  [s]
  (let [dir (fs/path (:dir @s))]
    (->> (fs/list-dir (fs/parent dir))
         (filter conversation/saved?)
         (map #(str (fs/file-name %)))
         (remove #{(str (fs/file-name dir))})
         sort
         reverse)))

(defn- one-line [text n]
  (let [line (str/trim (str/replace (str text) #"\s+" " "))]
    (if (> (count line) n) (str (subs line 0 (dec n)) "…") line)))

(defn- latest-ids
  "The conversations beside this one that never continued into another,
  newest first."
  [s]
  (let [root (fs/parent (fs/path (:dir @s)))]
    (remove #(conversation/continued? (fs/path root %)) (conversation-ids s))))

(defn- list-conversations [s]
  (let [root (fs/parent (fs/path (:dir @s)))
        ids (take 10 (latest-ids s))]
    (if (empty? ids)
      "No other conversations."
      (str/join "\n"
                (concat
                 (for [id ids
                       :let [messages (transcript/load-messages (fs/path root id))
                             prompt (some #(when (= "user" (:role %)) (:content %)) messages)]]
                   (str id "  " (count messages) " messages  "
                        (one-line (str/replace (str prompt) #"(?s).*</skill>" "") 60)))
                 ["/resume ID or /resume last continues one."])))))

(defn resume!
  "Move S to the saved conversation ID, or to the newest other one for last,
  in a fresh REPL. Returns what the user needs to know, blank when it went well."
  [s id]
  (let [ids (conversation-ids s)
        id (if (= "last" id) (first (latest-ids s)) id)]
    (if-not (some #{id} ids)
      "No such conversation. /resume lists them."
      (let [dir (conversation/continuation (conversation/dir (str (fs/parent (fs/path (:dir @s)))) id))
            messages (transcript/load-messages dir)
            {:keys [input at-ms]} (when (seq messages) (runs/last-llm dir))
            _ (stop-engine! s)
            _ (swap! s assoc :dir dir :messages messages :last-input input :last-request-ms at-ms :chain-teq (runs/chain-teq dir))
            problem (restart-repl! s)
            _ (swap! s assoc :notes [(str "This conversation resumed in a new REPL, so " (after-restart s))])]
        (str problem)))))

(declare commands)

(defn all-commands
  "varv's commands, then the varv.env/commands its expand-prompt handles, as
  {:name :description} maps."
  [s]
  (let [{:keys [value]} (repl/call (:repl @s) "(when-let [f (resolve 'varv.env/commands)] (f))" 10000)]
    (concat (for [[k {:keys [doc]}] (sort commands)] {:name k :description doc})
            (when (sequential? value) value))))

(def commands
  {"help" {:doc "List commands."
           :run (fn [s _] (str/join "\n" (for [{:keys [name description]} (all-commands s)]
                                              (str "/" name "  " description))))}
   "port" {:doc "Show the nREPL port for cider-connect."
           :run (fn [s _] (str "nREPL 127.0.0.1:" (:port (:repl @s))))}
   "restart" {:doc "Kill and restart the REPL. The transcript stays."
              :run (fn [s _]
                     (let [problem (restart-repl! s)]
                       (swap! s update :notes conj (str "The user restarted the REPL, so " (after-restart s)))
                       (str "REPL restarted on port " (:port (:repl @s)) (when problem (str "\n" problem)))))}
   "model" {:doc "Show the model, or switch with /model ID."
            :run (fn [s args]
                   (if (str/blank? args)
                     (str "Model: " (:model @s))
                     (str "Model: " (set-model! s (str/trim args)))))}
   "resume" {:doc "List other conversations, or continue one with /resume ID or /resume last."
             :run (fn [s args] (if (str/blank? args) (list-conversations s) (resume! s (str/trim args))))}
   "usage" {:doc "Show subscription limits and spend."
            :run (fn [s _] (usage/report {:limits (:limits @s) :spent (:spent @s)}))}})

(defn- take-notes! [s]
  (let [notes (:notes @s)]
    (swap! s assoc :notes [])
    notes))

(defn- expand
  "Let the env rewrite user input through varv.env/expand-prompt, which returns
  a prompt string, {:reply text} to answer without the model, or nil."
  [s text]
  (let [first? (not-any? #(= "user" (:role %)) (:messages @s))
        {:keys [value error]} (repl/call (:repl @s)
                                         (str "(when-let [f (resolve 'varv.env/expand-prompt)] (f "
                                              (pr-str {:text text :first? first?}) "))")
                                         10000)]
    (cond error (do (emit! s {:type :text :text (str "[varv] varv.env/expand-prompt " error "\n\n")})
                    {:prompt text})
          (string? value) {:prompt value}
          (:reply value) {:reply (str (:reply value))}
          :else {:prompt text})))

(def retry-delays
  "Waits in ms before each retry of a turn that a transient failure, such as
  an overloaded or rate-limited API, stopped. A session's :retry-delays
  overrides them."
  [15000 60000 240000])

(defn- wait! [s ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (while (and (not (:interrupted @s)) (< (System/currentTimeMillis) end))
      (Thread/sleep (long (min 200 ms))))))

(defn limit-note
  "What the transcript says when LIMIT, the session's :limit, stopped a turn."
  [{:keys [window until]}]
  (str "[varv] Paused at the " (limits/label window)
       (if until (str " until " (limits/clock until)) ", with no reset time given")
       ". varv super resumes this conversation after the reset; a prompt you type tries again now.\n\n"))

(defn- run-turn!
  "Run turn! on S. A transient failure is retried after each of the retry
  delays with a recorded request to continue; a usage limit ends the turn,
  noted in the transcript and kept as S's :limit {:at :until :window :text}
  for agent.json, and returns :limited. A turn that completes clears :limit."
  [s]
  (loop [delays (:retry-delays @s retry-delays)]
    (let [failure (try (turn! s) nil (catch Exception e e))
          why (some-> failure ex-message)
          c (when (and failure (not (:interrupted @s))) (limits/classify why :windows (:limits @s)))]
      (cond
        (nil? failure) (do (swap! s dissoc :limit) nil)
        (= :limit (:kind c))
        (let [limit (assoc (select-keys c [:window :until]) :at (System/currentTimeMillis) :text why)]
          (swap! s assoc :limit limit)
          (emit! s {:type :text :text (str "\n\n" (limit-note limit))})
          :limited)
        (and (= :transient (:kind c)) (seq delays))
        (do (emit! s {:type :text :text (format "\n\n[varv] %s; retrying in %d s.\n\n" why (quot (first delays) 1000))})
            (wait! s (first delays))
            (when-not (:interrupted @s)
              (record! s {:role "user" :content (str "[varv] The model request failed (" why "); continue where you left off.")})
              (recur (rest delays))))
        :else (throw failure)))))

(defn prompt!
  "Handle one user input: a varv command, an env reply, a mail wake or a model
  turn. Returns :end-turn or :cancelled, and throws for a /command nothing
  handles. MAILBOX? marks input from the mailbox, which a cancelled session
  ignores. A wake is mailbox input whose text the waiting mail replaces."
  [s text & {:keys [mailbox?]}]
  (let [wake? (= mail-wake text)
        mailbox? (or mailbox? wake?)
        [_ cmd args] (re-matches #"(?s)/(\S+)\s*(.*)" text)]
    ;; One swap, so a cancellation that lands just before cannot be cleared by it.
    (swap! s (fn [st] (assoc st :interrupted (boolean (and mailbox? (:cancelled st))) :turn-usage nil :trace nil :taken {})))
    (cond
      (and wake? (empty? (claimable s)))
      (if (:interrupted @s) :cancelled :end-turn)

      (get commands cmd)
      (do (emit! s {:type :text :text ((:run (get commands cmd)) s args)}) :end-turn)

      :else
      (let [{:keys [prompt reply]} (if wake? {:prompt text} (expand s text))]
        (cond
          reply
          (do (emit! s {:type :text :text reply}) :end-turn)

          (and (= prompt text) (not wake?) (re-matches #"(?s)/[^\s/]+(\s.*)?" text))
          (throw (ex-info (str "Unknown command " (first (str/split text #"\s")) ". /help lists commands.") {}))

          :else
          (let [_ (when (:last-input @s)
                    (swap! s assoc :manifest (:manifest (repl/manifest (:repl @s)))))
                _ (when-let [why (cond (rollover-due? s) :context (cold-wake? s) :cold-wake)]
                    (swap! s update :notes conj (roll-over! s why)))
                notes (take-notes! s)
                start (System/currentTimeMillis)
                _ (swap! s assoc :trace (str (random-uuid)) :turn-from (count (:messages @s)))
                finish! #(trace-run! s "turn" start
                                     (merge {:messages [(:turn-from @s) (count (:messages @s))] :usage (:turn-usage @s)} %))
                mail (take-mail! s)
                prompt (cond (and wake? mail) mail
                             mail (str mail "\n\n" prompt)
                             :else prompt)
                _ (when (and wake? mail) (emit! s {:type :text :text (str mail "\n\n")}))]
            (record! s {:role "user"
                        :content (if (seq notes) (str "[varv] " (str/join " " notes) "\n\n" prompt) prompt)})
            (let [limited (try (run-turn! s)
                               (catch Exception e
                                 (finish! {:status "error" :error (ex-message e)})
                                 (throw e))
                               (finally (collect-garbage! s)))]
              (finish! (cond (:interrupted @s) {:status "interrupted"}
                             limited {:status "limited" :error (:text (:limit @s))})))
            (if (:interrupted @s) :cancelled :end-turn)))))))
