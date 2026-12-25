(ns utkik.conn.agy
  "The :agy connector: Antigravity CLI sessions in utkik, through documented
  surfaces only. One `agy acp` process (utkik.conn.agy-acp) is the two-way
  channel: session/list finds sessions with their cwd and title, and utkik
  starts, prompts, steers, cancels and closes sessions through it, showing
  its session/update stream and its permission requests as approval cards.
  bin/utkik-agy-hook (utkik.conn.agy-hook) pushes live state from the hooks
  of interactive agy in Kaj, and for a session ACP does not hold, the poller
  tails its transcript.jsonl from the byte offset it reached last.

  While the shared agy server runs (utkik.conn.agy-server), archiving goes
  both ways, its run state comes before the transcript's, and subagents'
  conversations are left out. Without it everything else works the same.

  One conversation has one writer: two lose turns (antigravity-cli #1884).
  Text for a conversation whose interactive agy lives in a Kaj pane is pasted
  into that pane, and ACP never loads it; :open closes the ACP session before
  Kaj resumes it.

  Options (ctx :options :agy): :acp-argv (agy-acp/default-argv), :acp-env,
  :brain-dir (default brain-dir), :proc-dir to find live agy in (/proc),
  :summaries-db, agy's own list of conversations (default summaries-db),
  :quiet-ms before a conversation that list says nothing of counts as idle
  (600000), :paster (fn [pane text] truthy when pasted) for Kaj, :interval-ms between
  session/list polls (5000), :limit sessions kept (30), :idle-ms before an
  idle session is closed (600000), :debounce-ms between streamed previews
  (750), :backoff-base-ms and :backoff-max-ms (1000, 30000), :background
  (true; false runs no poll loop, for poll-once! and poll-usage! by hand),
  :server (fn [] {:ok endpoint}) finding the shared agy server
  (agy-server/discover), :scan-ms between readings of its whole list (60000),
  :usage (fn [] {:ok pools}) reading the live quota (agy-server/usage!) every
  :usage-interval-ms (600000)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [utkik.acp :as acp]
            [utkik.conn.agy-acp :as agy-acp]
            [utkik.conn.agy-hook :as hook]
            [utkik.conn.agy-server :as agy-server]
            [utkik.connector :as connector]
            [utkik.sqlite :as sqlite])
  (:import [java.io RandomAccessFile]
           [java.util.concurrent Executors ScheduledExecutorService TimeUnit]))

(defn brain-dir
  "AGY_BRAIN_DIR, else ~/.gemini/antigravity-cli/brain."
  []
  (or (System/getenv "AGY_BRAIN_DIR")
      (str (fs/path (System/getProperty "user.home") ".gemini" "antigravity-cli" "brain"))))

(defn summaries-db
  "AGY_SUMMARIES_DB, else ~/.gemini/antigravity-cli/conversation_summaries.db."
  []
  (or (System/getenv "AGY_SUMMARIES_DB")
      (str (fs/path (System/getProperty "user.home") ".gemini" "antigravity-cli" "conversation_summaries.db"))))

(defn transcript-file [brain id]
  (str (fs/path brain id ".system_generated" "logs" "transcript.jsonl")))

(defn thread-id [id] (str "agy:" id))

(defn conversation-id [tid] (second (re-matches #"agy:(.+)" (str tid))))

(defn short-handle [id] (subs id 0 (min 8 (count id))))

(defn- now-ms [] (System/currentTimeMillis))

(defn- log! [& xs] (binding [*out* *err*] (apply println "utkik agy:" xs)))

(defn- project-of [cwd] (when (and (string? cwd) (str/starts-with? cwd "/")) (str (fs/file-name cwd))))


(defn read-new-lines
  "The complete lines FILE has after byte OFFSET: {:lines :offset :reset}.
  A trailing line without its newline waits for the next read. A file now
  shorter than OFFSET was replaced, so it is read again from 0 (:reset true)."
  [file offset]
  (with-open [raf (RandomAccessFile. (str file) "r")]
    (let [len (.length raf)
          reset (< len offset)
          start (if reset 0 offset)
          n (- len start)]
      (if (<= n 0)
        {:lines [] :offset start :reset reset}
        (let [buf (byte-array n)
              _ (.seek raf start)
              _ (.readFully raf buf)
              last-nl (loop [i (dec n)] (cond (neg? i) -1 (= 10 (aget buf i)) i :else (recur (dec i))))]
          (if (neg? last-nl)
            {:lines [] :offset start :reset reset}
            {:lines (str/split-lines (String. buf 0 (int (inc last-nl)) "UTF-8"))
             :offset (+ start last-nl 1)
             :reset reset}))))))

(defn fold-record
  "Summary S after transcript record R (a parsed JSON map):
  {:first-input :final :mid-turn :updated-at}."
  [s {:strs [type content tool_calls status created_at]}]
  (let [s (cond-> s created_at (assoc :updated-at created_at))]
    (case type
      "USER_INPUT" (cond-> (assoc s :mid-turn true)
                     (nil? (:first-input s)) (assoc :first-input (hook/user-text content)))
      "PLANNER_RESPONSE" (cond-> (assoc s :mid-turn (boolean (or (seq tool_calls) (= "RUNNING" status))))
                           (not (str/blank? content)) (assoc :final (str/trim content)))
      ("GENERIC" "SYSTEM_MESSAGE") (assoc s :mid-turn true)
      s)))

(defn- parse-record [line]
  (try (let [r (json/parse-string line)] (when (map? r) r)) (catch Exception _ nil)))

(defn tail!
  "Reads what session ID's transcript gained since TAILS ({id {:offset
  :summary}}) last saw it, and returns TAILS with its new offset and summary."
  [tails brain id]
  (let [f (transcript-file brain id)
        {:keys [offset summary] :or {offset 0 summary {}}} (get tails id)]
    (if-not (fs/exists? f)
      tails
      (let [{:keys [lines offset reset]} (read-new-lines f offset)]
        (assoc tails id {:offset offset
                         :summary (reduce fold-record (if reset {} summary) (keep parse-record lines))})))))

(defn- fallback-titles
  "The titles THREAD of session SID has only until agy names it: its id, its
  handle, FIRST-INPUT, and the request the hook titled it with."
  [sid thread first-input]
  [sid (short-handle sid) first-input (get-in thread [:meta :agy :request-title])])

(defn thread-args
  "utkik :upsert-thread! args for session S (session/list's {:sessionId
  :cwd :title :updatedAt}) whose thread is now THREAD (nil when new). An
  ACP-ATTACHED session's turn state comes from ACP alone, so its transcript
  SUMMARY is not used. The title follows utkik.acp/stable-title."
  [{:keys [sessionId cwd title updatedAt]} summary thread attached]
  (let [h (short-handle sessionId)
        {:keys [final first-input]} (when-not attached summary)
        ;; A thread the hook made first is titled with its full id until agy names it.
        t (acp/stable-title (:title thread) (fallback-titles sessionId thread first-input) (or (not-empty title) first-input h))]
    (cond-> {:id (thread-id sessionId)
             :handle h
             :title t
             :updated-at (or (when-not attached (:updated-at summary)) updatedAt (:updated-at thread))}
      (project-of cwd) (assoc :project (project-of cwd))
      (nil? thread) (assoc :jump (cond-> {:kind :agy :conversation sessionId} (project-of cwd) (assoc :cwd cwd)))
      ;; The transcript does not say a question is open: only the hook does,
      ;; and its next report, or the turn's end, says it was answered.
      (not attached) (assoc :work-state (cond (not (:mid-turn summary)) :idle
                                              (= :waiting (:work-state thread)) :waiting
                                              :else :working))
      (and final (not attached)) (assoc :preview (hook/clean-line final 160) :final final :final-from "agy"))))


(defn- flag-value
  "The value of the first flag in FLAGS in ARGV, as --flag V or --flag=V."
  [argv flags]
  (some (fn [[a b]]
          (or (when (flags a) b)
              (some #(when (str/starts-with? a (str % "=")) (subs a (inc (count %)))) flags)))
        (partition 2 1 (concat argv [nil]))))

(defn proc-owner
  "The live owner a process with ARGV and ENV (a map) is, or nil:
  {:conversation :token :pane} when it is an interactive agy that resumed a
  conversation inside a Kaj pane."
  [argv env]
  (let [conv (flag-value argv #{"--conversation" "-r" "--resume"})
        pane (get env "KAJ_PANE")
        token (get env "OSC7577_TOKEN")]
    (when (and (hook/interactive-agy? argv)
               (not (str/blank? conv)) (not (str/blank? pane)) (not (str/blank? token)))
      {:conversation conv :token token :pane pane})))

(defn- nul-fields [f] (remove str/blank? (str/split (slurp f) #"\u0000")))

(defn- environ [proc-dir pid]
  (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v])))
        (nul-fields (fs/file proc-dir (str pid) "environ"))))

(defn live-owners
  "The live owners (proc-owner) among the processes under PROC-DIR."
  [proc-dir]
  (vec (for [d (try (fs/list-dir proc-dir) (catch Exception _ nil))
             :when (re-matches #"\d+" (str (fs/file-name d)))
             :let [o (try (proc-owner (vec (nul-fields (fs/file d "cmdline"))) (environ proc-dir (fs/file-name d)))
                          (catch Exception _ nil))]
             :when o]
         o)))

(defn owner-pane
  "The Kaj pane of the live owner of conversation ID whose pane token is
  TOKEN, or nil. The token is the pane's own secret, so a reused pane id or
  another terminal's agy never matches."
  [owners id token]
  (when-not (str/blank? token)
    (some #(when (and (= id (:conversation %)) (= token (:token %))) (:pane %)) owners)))

(defn recorded-owner
  "The Kaj pane of the interactive agy the hook recorded in jump J, when that
  very process still runs: same pid and start time (so not a reused pid),
  still interactive agy, in the pane with J's token. This finds an agy
  started bare, without --conversation, which proc-owner cannot."
  [proc-dir {:keys [agy-pid agy-start kaj-token kaj-pane]}]
  (when (and agy-pid agy-start (not (str/blank? kaj-token)) (not (str/blank? kaj-pane)))
    (let [st (hook/proc-stat proc-dir agy-pid)
          env (try (environ proc-dir agy-pid) (catch Exception _ nil))]
      (when (and st (= agy-start (:start st))
                 (hook/interactive-agy? (hook/cmdline proc-dir agy-pid))
                 (= kaj-token (get env "OSC7577_TOKEN"))
                 (= kaj-pane (get env "KAJ_PANE")))
        kaj-pane))))

(defn live-kaj-owner
  "The Kaj pane whose live interactive agy holds conversation ID (thread
  jump J), or nil: one resumed with --conversation ID in the pane with J's
  token, or the process J's hook recorded."
  [proc-dir id j]
  (or (owner-pane (live-owners proc-dir) id (:kaj-token j))
      (recorded-owner proc-dir j)))

(defn- b64 [^String s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8")))

(defn kaj-paste!
  "Pastes TEXT into Kaj pane PANE and presses Enter. Truthy when Kaj took both."
  [pane text]
  (let [ctl (fn [cmd data]
              (let [r (try (p/sh ["kaj" "ctl" cmd (str pane) (b64 data)]) (catch Exception _ nil))]
                (and r (zero? (:exit r)) (str/includes? (str (:out r)) "\"ok\":true"))))]
    (and (ctl "paste" text) (ctl "input" "\r"))))

(defn jump
  "The jump descriptor of session ID whose thread has jump J."
  [id j]
  (merge {:kind :agy :conversation id} (select-keys j [:cwd :kaj-token :kaj-pane :agy-pid :agy-start])))


(defn handle-of
  "The running :agy connector's handle in connector ctx CTX, or nil."
  [ctx]
  (get (some-> (:handles ctx) deref) :agy))

(defn- client!
  "H's live agy acp client, waiting a little for one that is starting."
  [h]
  (or (agy-acp/await-client (:sup h) (get-in h [:opts :client-wait-ms] 10000))
      (throw (ex-info (str "agy acp is not running"
                           (when-let [e (or (:auth @(:status h)) (:error @(:sup-status h)))] (str ": " e)))
                      {:error :unavailable}))))

(defn- thread-of [h tid] (:ok ((:call (:ctx h)) :thread {:id tid})))

(defn- commit! [h command args]
  (let [r ((:call (:ctx h)) command args)]
    (when (:error r) (log! (name command) "refused:" (:message r)))
    r))

(defn- meta-with
  "Thread TID's :meta with :agy merged with M: :meta is written whole, so
  what is there already is kept."
  [h tid m]
  (update (or (:meta (thread-of h tid)) {}) :agy merge m))

(defn- sign-in-message [e]
  (if (= acp/auth-required (:code (ex-data e) (get-in e [:error :code])))
    "Antigravity CLI not signed in — run: agy acp --login"
    (if (map? e) (str (get-in e [:error :message])) (ex-message e))))

(defn- flush-turn!
  "Writes session SID's streamed news when its debounce allows, and
  schedules a later write when it does not yet."
  [h sid]
  (let [now (now-ms)
        debounce (get-in h [:opts :debounce-ms] 750)
        out (volatile! nil)]
    (swap! (:state h) (fn [s]
                        (let [acc (get-in s [:attached sid :acc])
                              plan (when (get-in s [:attached sid :turn]) (some-> acc (acp/flush-plan now debounce)))]
                          (vreset! out [plan acc])
                          (if (:flush plan) (update-in s [:attached sid :acc] acp/flushed now) s))))
    (let [[plan acc] @out
          tid (thread-id sid)]
      (cond (:flush plan)
            (locking (:turn-lock h)
              ;; The turn may have ended since the plan; its end is the newer news.
              (when (get-in @(:state h) [:attached sid :turn])
                (let [t (thread-of h tid)
                      title (acp/stable-title (:title t) (fallback-titles sid t nil) (:title acc))
                      live (acp/live-output acc)]
                  (commit! h :upsert-thread! (cond-> {:id tid :work-state :working}
                                               (acp/preview acc) (assoc :preview (acp/preview acc))
                                               live (assoc :final live :final-from "agy (streaming)")
                                               (not= title (:title t)) (assoc :title title))))))
            (:at plan)
            (when-not (get-in @(:state h) [:attached sid :scheduled])
              (swap! (:state h) assoc-in [:attached sid :scheduled] true)
              (.schedule ^ScheduledExecutorService (:sched h)
                         ^Runnable (fn [] (swap! (:state h) update-in [:attached sid] #(some-> % (dissoc :scheduled)))
                                     (try (flush-turn! h sid) (catch Exception e (log! "flush failed:" (ex-message e)))))
                         (long (max 1 (- (:at plan) now))) TimeUnit/MILLISECONDS))))))

(defn- on-notify [h _client {:keys [method params]}]
  (when (= "session/update" method)
    (let [sid (:sessionId params)
          s (get-in @(:state h) [:attached sid])]
      ;; While session/load runs, agy replays the session's history: not news.
      (when (and s (not (:loading s)) (:turn s))
        (swap! (:state h) update-in [:attached sid] #(-> % (update :acc acp/fold-update (:update params)) (assoc :last (now-ms))))
        (flush-turn! h sid)))))

(defn- turn-ended!
  "Session SID's session/prompt was answered with MSG (or went unanswered,
  its process gone): the thread is idle with agy's text as its final, or
  cancelled, or failed with the reason as its trouble."
  [h client sid msg]
  (let [att (get-in @(:state h) [:attached sid])
        acc (:acc att)
        tid (thread-id sid)
        text (some-> (:text acc) str/trim not-empty)
        stop (get-in msg [:result :stopReason])
        usage (acp/turn-usage msg)]
    (locking (:turn-lock h)
     (commit! h :upsert-thread!
              (cond (:error msg)
                    {:id tid :work-state :failed
                     :trouble (str "agy turn failed: " (sign-in-message msg)
                                   (when (= :disconnected (get-in msg [:error :code]))
                                     (when-let [t (not-empty (agy-acp/stderr-tail client))] (str "\n" t))))}
                    :else
                    (cond-> {:id tid :work-state (if (= "cancelled" stop) :cancelled :idle) :trouble nil}
                      text (assoc :preview (hook/clean-line text 160) :final text :final-from "agy")
                      usage (assoc :meta (meta-with h tid {:usage usage})))))
     (when usage
       (let [tok (acp/usage-tokens usage)]
         (when (pos? tok)
           (commit! h :record-usage! {:provider :agy :tokens tok :thread tid}))))
     (when-let [aid (:assignment att)]
       (commit! h :assignment-ended!
                {:assignment aid
                 :outcome (cond (:error msg) :failed (= "cancelled" stop) :cancelled :else :done)
                 :summary (or text (when (:error msg) (sign-in-message msg)))}))
    ;; Only now, so whoever waits for the turn to end sees its end committed.
     (swap! (:state h) (fn [s] (if (get-in s [:attached sid])
                                 (update-in s [:attached sid] #(-> % (dissoc :turn :acc) (assoc :last (now-ms))))
                                 s))))))

(defn- on-request
  "agy asks the owner for permission: an approval card, answered once by
  :approve or :dismiss. When there is no thread to put it on, no owner can
  answer, so agy hears cancelled at once."
  [h client msg]
  (let [sid (get-in msg [:params :sessionId])
        r (commit! h :upsert-card! (assoc (acp/permission-card msg (:run-id client)) :thread (thread-id sid)))]
    (if (:error r)
      (agy-acp/answer-once! client (:id msg) (acp/permission-outcome :cancel nil))
      (swap! (:state h) assoc-in [:attached sid :last] (now-ms)))))

(defn- sweep!
  "Dismisses the live ACP cards no process LIVE-RUN-ID can answer."
  [h live-run-id]
  (let [threads (for [s (:sections (:ok ((:call (:ctx h)) :sections {:source :agy}))) t (:threads s)] t)]
    (doseq [c (acp/sweep threads live-run-id)]
      (commit! h (:command c) (:args c)))))

(defn- on-exit
  "agy acp went away: its sessions are no longer attached (each running
  turn already heard it failed), and its cards are dismissed."
  [h _client {:keys [planned exit]}]
  ;; :sent is forgotten too, so the next poll writes the transcript's state again.
  (swap! (:state h) assoc :attached {} :sent {})
  (when-not planned
    (log! "agy acp exited" (str "(" exit ")"))
    (sweep! h nil)))

(defn- file-block [caps path]
  (let [f (fs/file path)]
    (acp/content-block caps path
                       (try (when (<= (.length f) acp/max-inline) (fs/read-all-bytes f))
                            (catch java.io.IOException _ nil)))))

(defn- blocks
  "The prompt blocks for TEXT and the files at ATTACHMENTS, as CLIENT's agy
  takes them."
  [client text attachments]
  (let [caps (get-in client [:init :agentCapabilities :promptCapabilities])]
    (into [{:type "text" :text text}] (map #(file-block caps %)) attachments)))

(defn- prompt!
  "Starts a turn in attached session SID with prompt BLOCKS and returns at
  once: the turn's stream and end arrive on the client's executor."
  [h client sid blocks]
  (swap! (:state h) #(-> % (update-in [:attached sid] assoc :turn true :acc (acp/begin-turn (now-ms)) :last (now-ms))
                          (update :sent dissoc sid)))
  (agy-acp/request! client "session/prompt" {:sessionId sid :prompt blocks}
                    #(turn-ended! h client sid %))
  nil)

(defn- steer!
  "Adds prompt BLOCKS to session SID's running turn. agy answers
  promptRequired when the turn ended meanwhile, and then BLOCKS start the next
  turn."
  [h client sid blocks]
  (let [r (agy-acp/call! client "_session/steering"
                         {:sessionId sid :prompt blocks :idleBehavior "promptRequired"} 10000)]
    (when (= "promptRequired" (:outcome r)) (prompt! h client sid blocks))
    nil))

(defn- load!
  "Attaches session SID (in CWD) through session/load, with the directories
  and system prompt its thread's :meta says it was started with."
  [h client sid cwd]
  (swap! (:state h) assoc-in [:attached sid] {:loading true :last (now-ms)})
  (try (agy-acp/call! client "session/load"
                      (assoc (acp/session-params (assoc (select-keys (get-in (thread-of h (thread-id sid)) [:meta :agy]) [:dirs :system-prompt])
                                                        :cwd (or cwd (System/getProperty "user.home"))))
                             :sessionId sid)
                      60000)
       (swap! (:state h) update-in [:attached sid] dissoc :loading)
       (catch Exception e
         (swap! (:state h) update :attached dissoc sid)
         (throw e))))

(defn- await-state [h ms pred]
  (let [pr (promise) k (gensym "await") ref (:state h)]
    (add-watch ref k (fn [_ _ _ s] (when (pred s) (deliver pr true))))
    (try (or (pred @ref) (deref pr ms false))
         (finally (remove-watch ref k)))))

(defn- cancel-turn!
  "Asks agy to stop session SID's turn; agy's held permission requests for
  it hear cancelled, as ACP asks. Returns the commands that dismiss their
  cards."
  [h client sid]
  (agy-acp/notify! client "session/cancel" {:sessionId sid})
  (doseq [m (agy-acp/held client sid)]
    (agy-acp/answer-once! client (:id m) (acp/permission-outcome :cancel nil)))
  (let [tid (thread-id sid)]
    (vec (for [c (:cards (thread-of h tid))
               :when (= sid (get-in c [:stale-meta :session]))]
           {:command :resolve-card! :args {:thread tid :card (:short-id c) :state :dismissed}}))))

(defn- close!
  "Detaches session SID: session/close within MS. A running turn is
  cancelled first (and given MS to end), since Kaj must not resume a
  conversation ACP still writes. Returns the card commands cancelling left."
  [h sid ms]
  (when-let [client (agy-acp/current (:sup h))]
    (let [cmds (when (get-in @(:state h) [:attached sid :turn])
                 (let [cmds (cancel-turn! h client sid)]
                   (await-state h ms #(not (get-in % [:attached sid :turn])))
                   cmds))]
      (swap! (:state h) #(-> % (update :attached dissoc sid) (update :sent dissoc sid)))
      (agy-acp/call! client "session/close" {:sessionId sid} ms)
      (vec cmds))))

(defn reap-idle!
  "Closes the attached sessions idle for :idle-ms, so their per-session agy
  processes go."
  [h]
  (doseq [sid (acp/idle-sessions (:attached @(:state h)) (now-ms) (get-in h [:opts :idle-ms] 600000))]
    (try (close! h sid 2000)
         (catch Exception e (log! "closing" sid "failed:" (ex-message e))))))


(defn list-sessions
  "session/list's sessions, newest first, at most LIMIT, following its
  cursor."
  [client limit]
  (loop [cursor nil acc [] pages 0]
    (let [r (agy-acp/call! client "session/list" (cond-> {} cursor (assoc :cursor cursor)) 20000)
          acc (into acc (filter #(string? (:sessionId %))) (:sessions r))]
      (if (and (:nextCursor r) (< (count acc) limit) (< pages 20))
        (recur (:nextCursor r) acc (inc pages))
        (->> acc (sort-by #(str (:updatedAt %)) #(compare %2 %1)) (take limit) vec)))))

(defn- endpoint
  "The shared agy server's endpoint, or nil when none runs."
  [h]
  (some-> (:ok ((get-in h [:opts :server] agy-server/discover)))
          (update :timeout-ms #(or % 5000))))

(defn- server-failed!
  "Logs what the agy server answered, once per distinct error, and returns nil."
  [h {:keys [message]}]
  (when-not (= message (:server-error @(:status h)))
    (log! "agy server:" message)
    (swap! (:status h) assoc :server-error message))
  nil)

(defn- list-conversations
  "{:ok {:conversations :whole}}: the newest page, or every page when WHOLE."
  [ep whole]
  (loop [token nil acc []]
    (let [{:keys [ok] :as r} (agy-server/list-conversations ep (cond-> {:page-size 50 :include-archived true}
                                                                 token (assoc :page-token token)))
          acc (into acc (:conversations ok))
          token (:next-page-token ok)]
      (cond (:error r) r
            (and whole token) (recur token acc)
            :else {:ok {:conversations acc :whole whole}}))))

(defn- server-snapshot
  "What the shared agy server says now of SESSIONS and its newest
  conversations: {:conversations {id conversation} :undecided #{id} :whole :pushes},
  nil when it does not answer; :undecided may be subagents'. The whole list is read only every :scan-ms, since archiving
  a conversation does not move it up."
  [{:keys [opts state status] :as h} sessions]
  (when-let [ep (endpoint h)]
    (let [{:keys [pushes scanned-at subagents]} @state
          {:keys [ok] :as r} (list-conversations ep (or (nil? scanned-at) (<= (:scan-ms opts 60000) (- (now-ms) scanned-at))))]
      (if-not ok
        (server-failed! h r)
        (let [listed (into {} (map (juxt :id identity)) (:conversations ok))
              ;; The list leaves out subagents' conversations without saying so.
              asked (into {} (for [{id :sessionId} sessions
                                   :when (not (or (listed id) (contains? subagents id)))]
                               [id (agy-server/get-conversation ep id)]))
              found (into listed (keep (fn [[id {c :ok}]] (when c [id c]))) asked)
              failed (into {} (remove #(contains? #{nil :not-found} (:error (val %)))) asked)]
          (if (seq failed)
            (server-failed! h (val (first failed)))
            (swap! status dissoc :server-error))
          (swap! state update :subagents into (keep (fn [[id c]] (when (:parent-id c) id))) found)
          {:conversations found :undecided (set (keys failed)) :whole (:whole ok) :pushes pushes})))))

(defn- server-turn
  "[SEEN' MID-TURN] for a conversation the agy server says is RUN-STATE, whose
  transcript is read up to OFFSET; MID-TURN is nil when the transcript must
  tell. The server also calls idle a turn that another agy process runs, so
  idle counts only for a turn SEEN running there, and until the transcript
  grows again."
  [seen run-state offset]
  (case run-state
    (:running :cancelling) [:running true]
    :idle (if (contains? #{:running {:ended offset}} seen) [{:ended offset} false] [nil nil])
    [seen nil]))

(defn- hear-run-state!
  "Whether session ID is inside a turn by the agy server's RUN-STATE, or nil
  when its transcript must tell."
  [{:keys [state]} id run-state]
  (let [{:keys [turns tails]} @state
        [seen mid-turn] (server-turn (turns id) run-state (get-in tails [id :offset]))]
    (swap! state assoc-in [:turns id] seen)
    mid-turn))

(defn- agree-archived!
  "Records that utkik and agy last agreed on conversation ID being ARCHIVED."
  [h id archived]
  (let [tid (thread-id id)]
    (when-not (= archived (boolean (get-in (thread-of h tid) [:meta :agy :archived])))
      (commit! h :upsert-thread! {:id tid :meta (meta-with h tid {:archived archived})}))
    (swap! (:state h) assoc-in [:archived id] archived)))

(defn- mirror-archived!
  "Archives and reopens threads as agy did. Only a change since the two last
  agreed is agy's doing: a mere difference is the owner's, made here while no
  server ran. A snapshot from before an owner's own change went out is stale."
  [{:keys [state] :as h} {:keys [conversations whole pushes]}]
  (locking (:archive-lock h)
    (when (= pushes (:pushes @state))
      (doseq [[id {:keys [parent-id annotations]}] conversations
              :let [archived (boolean (:archived annotations))]
              :when (and (not parent-id) (not= archived (get-in @state [:archived id])))
              :let [tid (thread-id id)
                    t (thread-of h tid)]
              :when t]
        ;; Without :from-source it would wait for a dispatch, which may be waiting for this lock.
        (when-not (and (not= archived (boolean (get-in t [:meta :agy :archived])))
                       (not= archived (some? (:archived-at t)))
                       (:error (commit! h (if archived :archive! :reopen!) {:thread tid :from-source true})))
          (agree-archived! h id archived)))
      (when whole (swap! state assoc :scanned-at (now-ms))))))

(defn- push-archived!
  "Makes agy's conversation ID archived or not, as its thread is now: a retry
  must not undo what the owner has done since. Nothing happens when no server
  runs or it does not know the conversation."
  [h id]
  (locking (:archive-lock h)
    (when-let [ep (endpoint h)]
      (let [t (or (thread-of h (thread-id id)) (throw (ex-info "its thread cannot be read" {:error :unavailable})))
            archived (some? (:archived-at t))
            _ (swap! (:state h) update :pushes inc)
            {:keys [error message]} (agy-server/update-conversation! ep id {:archived archived})]
        (case error
          nil (agree-archived! h id archived)
          (:unreachable :not-found) nil
          (throw (ex-info message {:error (if (= :invalid-argument error) :failed :unavailable)})))))))

(defn- poll-session!
  "Upserts session S, whose thread is now T (nil when new), when it says
  something new. MID-TURN, unless nil, comes before the transcript's. A later
  :updated-at alone is not news: a working session's moves at every poll, and
  each write is an event kept forever."
  [{:keys [state] :as h} {:keys [sessionId] :as s} t attached mid-turn]
  (let [{:keys [summary offset]} (get-in @state [:tails sessionId])
        summary (cond-> summary (some? mid-turn) (assoc :mid-turn mid-turn))
        args (thread-args s summary t attached)
        ;; A whole turn can pass between two polls and end as the last one did.
        ;; Where the transcript ended tells them apart, or the thread stays
        ;; working.
        news (cond-> (dissoc args :updated-at)
               (= :idle (:work-state args)) (assoc :turn-end offset))
        ;; A reply T already has must not take the preview back from what the
        ;; owner has said since.
        fresh (cond-> args (= (:final args) (:final t)) (dissoc :preview))
        changed (dissoc fresh :updated-at)]
    ;; Against what was sent, so the hook's newer state is not undone by an
    ;; unchanged transcript; against T, so a restart does not write it all again.
    (when-not (= news (get-in @state [:sent sessionId]))
      (when-not (and (not= changed (select-keys t (keys changed)))
                     (:error (commit! h :upsert-thread! fresh)))
        (swap! state assoc-in [:sent sessionId] news)))))

(def settle-ms
  "How long a thread's news must be old before agy's list may overrule it: the
  hook reports a turn before agy writes its row."
  60000)

(defn- instant-ms
  "S, an instant as utkik or agy's database writes it, in epoch ms, or nil."
  [s]
  (try (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse (str/replace-first (str s) " " "T"))))
       (catch java.time.format.DateTimeParseException _ nil)))

(defn settled?
  "Whether agy's ROW for a conversation says no turn runs at NOW, for a
  thread whose last news is from UPDATED (epoch ms). agy leaves :status empty
  both after some turns and while a command runs, so an empty one counts only
  once the conversation has been still for QUIET-MS."
  [{:keys [status not_fully_idle last_modified_time]} updated now quiet-ms]
  (let [older? (fn [t ms] (and t (<= ms (- now t))))]
    (boolean (and (= 0 not_fully_idle)
                  (older? updated settle-ms)
                  (or (= "CASCADE_RUN_STATUS_IDLE" status)
                      (and (= "" status) (older? updated quiet-ms)
                           (older? (instant-ms last_modified_time) quiet-ms)))))))

(defn- summary-rows
  "agy's rows for conversations IDS, by id."
  [db ids]
  (let [conn (sqlite/open db {:read-only true :busy-timeout-ms 500})]
    (try (into {} (map (juxt :conversation_id identity))
               (sqlite/query conn (into [(str "select conversation_id, status, not_fully_idle, last_modified_time"
                                              " from conversation_summaries where conversation_id in ("
                                              (str/join "," (repeat (count ids) "?")) ")")]
                                        ids)))
         (finally (sqlite/close! conn)))))

(defn- reconcile!
  "Marks idle the working threads that neither SESSIONS (session/list's, only
  the newest), an attached session nor the agy server's CONVERSATIONS speaks
  for, once agy's list says their turn is over: the hook that would have said
  so never ran."
  [{:keys [opts state status] :as h} sessions conversations]
  (let [seen (-> (set (map :sessionId sessions))
                 (into (keys (:attached @state)))
                 (into (keep (fn [[id c]] (when (#{:running :cancelling} (:run-state c)) id))) conversations))
        working (for [s (:sections (:ok ((:call (:ctx h)) :sections {:source :agy :include-archived true})))
                      t (:threads s)
                      :let [id (conversation-id (:id t))]
                      :when (and id (= :working (:work-state t)) (not (seen id)))]
                  [id t])
        db (or (:summaries-db opts) (summaries-db))]
    (when (and (seq working) (fs/exists? db))
      (try (let [rows (summary-rows db (map first working))]
             (doseq [[id t] working
                     :when (settled? (rows id) (instant-ms (:updated-at t)) (now-ms) (:quiet-ms opts 600000))]
               (commit! h :upsert-thread! {:id (:id t) :work-state :idle}))
             (swap! status dissoc :summaries-error))
           (catch Exception e
             (when-not (= (ex-message e) (:summaries-error @status))
               (log! "reading" db "failed:" (ex-message e))
               (swap! status assoc :summaries-error (ex-message e))))))))

(defn poll-once!
  "One poll of connector handle H: list sessions through ACP, tail the
  transcripts of those ACP does not hold, upsert what changed, mirror what agy
  archived, and settle the working threads the list left out. Returns the
  sessions seen, without subagents'."
  [h]
  (let [{:keys [opts state]} h
        brain (or (:brain-dir opts) (brain-dir))
        attached? #(contains? (:attached @state) %)
        listed (mapv #(assoc % :attached (attached? (:sessionId %))) (list-sessions (client! h) (:limit opts 30)))
        _ (doseq [{id :sessionId :keys [attached]} listed :when (not attached)]
            (swap! state update :tails tail! brain id))
        ;; After the transcripts, so that what it says of a turn is the newer news.
        server (server-snapshot h listed)
        subagents (:subagents @state)
        sessions (into [] (remove #(subagents (:sessionId %))) listed)]
    (doseq [{id :sessionId :keys [attached] :as s} sessions
            ;; ACP took or gave it up meanwhile: what was read is of the wrong kind.
            :when (= attached (attached? id))
            :let [mid-turn (hear-run-state! h id (get-in server [:conversations id :run-state]))]]
      (let [{:keys [ok error message]} ((:call (:ctx h)) :thread {:id (thread-id id)})]
        ;; A read that failed is not a new thread: taken for one, the upsert
        ;; would replace the jump and lose the pane token the hook put there.
        (cond (not (contains? #{nil :not-found} error)) (log! "reading" (thread-id id) "failed:" message)
              (or ok (not (contains? (:undecided server) id))) (poll-session! h s ok attached mid-turn))))
    (when server (mirror-archived! h server))
    (reconcile! h sessions (:conversations server))
    sessions))

(defn poll-usage!
  "Reads the live quota into connector handle H. When agy cannot tell, the
  quota is unknown, not the last one known."
  [{:keys [opts quota]}]
  (let [{:keys [ok message]} (try ((:usage opts agy-server/usage!))
                                  (catch Exception e {:message (ex-message e)}))]
    (reset! quota (if ok {:at (now-ms) :pools ok} {:at (now-ms) :error (or message "agy usage failed")}))))

(defn start
  "Starts the agy acp supervisor and the poller. Returns the handle. Cards
  left by an earlier daemon's agy are swept first: their process is gone."
  [ctx]
  (let [opts (get-in ctx [:options :agy])
        run-base (str (random-uuid))
        h {:ctx ctx :opts opts :run-base run-base
           :state (atom {:tails {} :sent {} :attached {} :turns {} :subagents #{} :archived {} :pushes 0})
           :quota (atom nil)
           :status (atom {:polls 0})
           :stopped (atom false)
           :sched (Executors/newSingleThreadScheduledExecutor)
           :turn-lock (Object.)
           :archive-lock (Object.)}
        _ (sweep! h nil)
        sup (agy-acp/supervise! run-base {:argv (:acp-argv opts) :env (:acp-env opts)
                                          :backoff-base-ms (:backoff-base-ms opts) :backoff-max-ms (:backoff-max-ms opts)
                                          :on-notify #(on-notify h %1 %2)
                                          :on-request #(on-request h %1 %2)
                                          :on-exit #(on-exit h %1 %2)})
        h (assoc h :sup sup :sup-status (:status sup))
        interval (or (:interval-ms opts) 5000)
        body (fn []
               (loop [auth-attempt 0]
                 (when-not @(:stopped h)
                   (let [wait (try (poll-once! h)
                                   (reap-idle! h)
                                   (swap! (:status h) #(-> % (update :polls inc) (assoc :error nil :auth nil)))
                                   interval
                                   (catch Exception e
                                     (let [auth (= acp/auth-required (:code (ex-data e)))]
                                       (when-not (= (ex-message e) (:error @(:status h))) (log! "poll failed:" (ex-message e)))
                                       (swap! (:status h) assoc :error (ex-message e) :auth (when auth (sign-in-message e)))
                                       ;; Not signed in: wait longer each time rather than spin.
                                       (if auth
                                         (acp/backoff-ms auth-attempt (or (:backoff-base-ms opts) 1000) (or (:backoff-max-ms opts) 30000))
                                         interval))))
                         auth? (some? (:auth @(:status h)))]
                     (let [deadline (+ (now-ms) wait)]
                       (while (and (not @(:stopped h)) (< (now-ms) deadline)) (Thread/sleep 50)))
                     (recur (if auth? (inc auth-attempt) 0))))))]
    (cond-> h
      (:background opts true) (assoc :usage-sched
                                     ;; Its own thread, since agy usage can take its whole timeout.
                                     (doto (Executors/newSingleThreadScheduledExecutor)
                                       (.scheduleWithFixedDelay ^Runnable (fn [] (poll-usage! h)) 0
                                                                (long (:usage-interval-ms opts 600000)) TimeUnit/MILLISECONDS)))
      (:background opts true) (assoc :thread (doto (Thread. ^Runnable body "utkik-agy") (.setDaemon true) (.start))))))

(defn stop [{:keys [stopped ^Thread thread sup sched usage-sched]}]
  (reset! stopped true)
  (when thread (.join thread 3000))
  (agy-acp/stop-supervisor! sup)
  (.shutdownNow ^ScheduledExecutorService sched)
  (when usage-sched (.shutdownNow ^ScheduledExecutorService usage-sched))
  nil)


(def config-options
  "utkik new's flags and the session/set_config_option ids agy names them,
  ordered so :model is applied before :effort (thought_level)."
  [[:model "model"] [:effort "thought_level"] [:mode "mode"]])

(defn- open-session!
  "Starts a session through METHOD (session/new or session/fork) with PARAMS,
  attaches it with state ATTACH, and sets the config-options in ARGS. Returns
  its id. One that refuses an option is closed again."
  [h client method params attach args]
  (let [sid (:sessionId (agy-acp/call! client method params 60000))]
    (when-not (string? sid) (throw (ex-info (str "agy acp: " method " gave no sessionId") {:error :failed})))
    (swap! (:state h) assoc-in [:attached sid] (assoc attach :last (now-ms)))
    (try (doseq [[k id] config-options
                 :let [v (get args k)]
                 :when (not (str/blank? (str v)))]
           (agy-acp/call! client "session/set_config_option" {:sessionId sid :configId id :value (str v)} 20000))
         (catch Exception e
           (try (close! h sid 2000) (catch Exception _ nil))
           (throw e)))
    sid))

(defn- running-handle [ctx]
  (or (handle-of ctx) (throw (ex-info "the agy connector is not running" {:error :unavailable}))))

(defn- existing-dir [dir]
  (when-not (and (str/starts-with? (str dir) "/") (fs/directory? dir))
    (throw (ex-info (str "not a directory: " dir) {:error :invalid})))
  (str (fs/canonicalize dir)))

(defn prepare-thread
  "Starts the agy session a new thread is: session/new in :cwd (default
  home; agy makes its own jj workspace there, as AGENTS.md asks) with :dirs
  and :system-prompt (utkik.acp/session-params), then
  session/set_config_option for :model, :effort and :mode. Runs outside the
  store lock. Returns ARGS with the session id as :external-id."
  [ctx args]
  (let [h (running-handle ctx)
        args (cond-> (assoc args :cwd (existing-dir (or (not-empty (:cwd args)) (System/getProperty "user.home"))))
               (:dirs args) (update :dirs #(mapv existing-dir %)))]
    (assoc args :external-id (open-session! h (client! h) "session/new" (acp/session-params args) {} args))))

(defn fork-thread
  "Copies thread T's session, history and all, through session/fork, with the
  directory, prompt and options T was started with. The original goes on by
  itself, in Kaj too: a fork only reads it. Returns prepare-thread's kind of
  args, with ARGS' :title or T's marked as a fork."
  [ctx t args]
  (let [sid (or (conversation-id (:id t)) (throw (ex-info (str "not an agy thread: " (:id t)) {:error :invalid})))
        h (running-handle ctx)
        args (merge (select-keys (get-in t [:meta :agy]) [:dirs :system-prompt :model :effort :mode])
                    {:cwd (or (get-in t [:jump :cwd]) (System/getProperty "user.home"))
                     :title (str (:title t) " (fork)")
                     :forked-from (:id t)}
                    args)]
    (assoc args :external-id (open-session! h (client! h) "session/fork"
                                            (assoc (acp/session-params args) :sessionId sid) {} args))))

(defn new-thread
  "The commands for a thread prepare-thread started: the thread, and when
  there is a BODY, the owner's note that becomes its first prompt once the
  thread is committed."
  [_state {:keys [external-id title body attachments cwd] :as args}]
  (when (str/blank? external-id) (throw (ex-info "an agy thread needs its session started first" {:error :invalid})))
  (let [tid (thread-id external-id)
        h (short-handle external-id)]
    (cond-> [{:command :upsert-thread!
              :args (cond-> {:id tid :handle h :title (or (not-empty title) h)
                             :work-state (if (str/blank? body) :idle :working)
                             :jump {:kind :agy :conversation external-id :cwd cwd}
                             :meta {:agy (into {:owner :acp} (filter (comp some? val))
                                          (select-keys args [:model :effort :mode :dirs :system-prompt :forked-from]))}}
                      (project-of cwd) (assoc :project (project-of cwd)))}]
      (not (str/blank? body)) (conj {:command :note! :args (cond-> {:thread tid :text body} attachments (assoc :attachments attachments))})
      ;; the owner made it, so it is read
      true (conj {:command :read! :args {:thread tid}}))))


(defn- answer-card!
  "Answers the permission request CARD stands for with owner DECISION, once.
  Returns the card's resolution: :resolved when the tool may run, else
  :dismissed (also when the process that asked is gone)."
  [h decision card]
  (let [client (agy-acp/current (:sup h))
        req (when client (acp/card-request card (:run-id client) (agy-acp/held client)))
        acp-request (:id req)
        outcome (when req (acp/permission-outcome decision (get-in req [:params :options])))
        answered (when req (agy-acp/answer-once! client acp-request outcome))]
    (if (and answered (acp/approved? outcome (get-in req [:params :options]))) :resolved :dismissed)))

(defn- resolve-project-cwd [ctx project]
  (let [pol (:ok ((:call ctx) :policy {}))
        repo (when project (get-in pol [:projects (str project) :repo]))
        expanded (when repo (str (fs/expand-home repo)))]
    (if (and expanded (fs/directory? expanded))
      (str (fs/canonicalize expanded))
      (System/getProperty "user.home"))))

(defn architect-instructions
  "What a Gemini Neon assignment appends to agy's system prompt: the role, and
  how its design gets to the owner. It holds for every turn of the session,
  after a compaction too."
  [{:keys [ticket spec-path]}]
  (str "Your role is Gemini Neon (Architect) for Utkik ticket " ticket ". Own the design decision and invariants."
       (when spec-path
         (str "\nWrite the canonical design spec to: " spec-path
              "\nThen submit it for owner approval with:\n"
              "  utkik propose-plan " ticket " " spec-path " \"<one-line summary>\""))
       "\nDo not delegate unapproved architectural changes to Opus."))

(defn architect-prompt
  "The first prompt of a Gemini Neon design or escalation assignment."
  [{:keys [ticket project text reason evidence]}]
  (str "Utkik Architect Assignment [" ticket "]"
       (when project (str " (project: " project ")"))
       "\n\n"
       (if reason
         (str "An Opus implementer escalated a design gap:\n" reason
              (when evidence (str "\nEvidence: " evidence)))
         (str "Request:\n" text))))

(defn- assign-neon! [ctx {:keys [ticket assignment project reason] :as decision}]
  (let [h (running-handle ctx)
        pol (:ok ((:call ctx) :policy {}))
        model (or (get-in ctx [:options :agy :neon-model])
                  (:model decision)
                  (if reason (:escalation-model pol) (:neon-model pol)))
        effort (or (get-in ctx [:options :agy :neon-effort])
                   (:effort decision)
                   (if reason (:escalation-effort pol) (:neon-effort pol)))
        cwd (resolve-project-cwd ctx project)
        instructions (architect-instructions decision)
        client (client! h)
        sid (open-session! h client "session/new" (acp/session-params {:cwd cwd :system-prompt instructions})
                           {:ticket ticket :assignment assignment} {:model model :effort effort})
        tid (thread-id sid)
        jump {:kind :agy :conversation sid :cwd cwd}]
    ;; Kept before the turn starts, because load! needs the instructions again
    ;; once the idle session was closed.
    (commit! h :upsert-thread! {:id tid :handle (short-handle sid) :jump jump
                                :meta (meta-with h tid {:owner :acp :system-prompt instructions})})
    (prompt! h client sid [{:type "text" :text (architect-prompt decision)}])
    [{:command :assignment-started!
      :args {:assignment assignment
             :external-session sid
             :jump jump}}]))

(defn dispatch [ctx {:keys [action thread card text attachments] :as decision}]
  (if (= :assign action)
    (assign-neon! ctx decision)
    (let [id (or (conversation-id thread) (throw (ex-info (str "not an agy thread: " thread) {:error :invalid})))
          opts (get-in ctx [:options :agy])
          h (handle-of ctx)
          t (:ok ((:call ctx) :thread {:id thread}))
          j (jump id (or (:jump decision) (:jump t)))
          owner-meta (fn [o] (update (or (:meta t) {}) :agy merge {:owner o}))
          resolve (fn [cmds] (cond-> cmds card (conj {:command :resolve-card! :args {:thread thread :card (:short-id card) :state :resolved}})))]
      (case action
        :open
        (let [cmds (when (and h (contains? (:attached @(:state h)) id))
                     (close! h id (get-in h [:opts :open-close-ms] 2000)))]
          (into [{:command :upsert-thread! :args {:id thread :jump j :meta (owner-meta :detached)}}] cmds))

        (:send :note)
        (cond
          (str/blank? text) []
          ;; agy cannot tell a repeated :request-id, so a send that may have gone out is not sent again.
          (:repeat decision)
          (throw (ex-info "an earlier attempt to send this to agy has an unknown outcome; not sending it twice" {:error :failed}))
          :else
          (let [pane (live-kaj-owner (or (:proc-dir opts) "/proc") id j)
                attached (when h (get-in @(:state h) [:attached id]))
                how (acp/route {:kaj-pane pane :attached (some? attached) :turn (:turn attached)})]
            (if (= :paste how)
              ;; Never ACP here, even when Kaj is down: a second writer loses turns.
              (do (when-not ((or (:paster opts) kaj-paste!) pane (connector/text-with-paths text attachments))
                    (throw (ex-info (str "Kaj pane " pane " did not take the text; its agy holds the conversation") {:error :failed})))
                  (resolve [{:command :upsert-thread! :args {:id thread :work-state :working :meta (owner-meta :kaj)}}]))
              (let [h (or h (running-handle ctx))
                    client (client! h)
                    blocks (blocks client text attachments)]
                (case how
                  :steer (steer! h client id blocks)
                  :prompt (prompt! h client id blocks)
                  :load (do (load! h client id (:cwd j)) (prompt! h client id blocks)))
                (resolve [{:command :upsert-thread! :args {:id thread :work-state :working :trouble nil :meta (owner-meta :acp)}}])))))

        (:approve :dismiss)
        (if (and h card (get-in card [:stale-meta :acp-run-id]))
          [{:command :resolve-card! :args {:thread thread :card (:short-id card) :state (answer-card! h action card)}}]
          [])

        :cancel
        (if-let [client (and h (get-in @(:state h) [:attached id :turn]) (agy-acp/current (:sup h)))]
          (cancel-turn! h client id)
          [])

        (:archive :reopen)
        (do (when h (push-archived! h id))
            ;; The outbox reported the attempts that failed before this one.
            (if (re-find #"^(archive|reopen) failed: " (str (:trouble t)))
              [{:command :upsert-thread! :args {:id thread :trouble nil}}]
              []))

        []))))

(connector/register! {:source :agy :start start :stop stop :dispatch dispatch :quota #(deref (:quota %))
                      :prepare-thread prepare-thread :new-thread new-thread
                      :fork-thread fork-thread :attachments true})
