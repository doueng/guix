(ns varv.super.host
  "The session host (T258): it runs each
  Router and Worker session as `varv acp --id CONVERSATION` in its own process
  group, speaks ACP to it over stdio, and wakes an idle session with the
  prompt [mail] when its mailbox holds a message: at once when the controller
  or the website pokes it (:wake) after writing mail, when a session opens or
  ends a turn, and every mail-ms besides, for mail no one announced. It
  lives apart from the controller, which restarts when varv's code changes, so
  sessions outlive those restarts.

  The controller reaches it over a loopback socket named in
  <super-dir>/host.edn: one EDN request per connection, {:op :args}, as the
  controller's own socket takes. The ops are :open, :release, :end, :sweep
  and :alive. Transcripts are each session's messages.jsonl, which varv acp
  writes; Tern shows them."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [varv.durable :as durable]
            [varv.inbox :as inbox]
            [varv.super.client :as client]
            [varv.version :as version]
            [varv.sysenv :as sysenv]
            [varv.wake :as wake]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net InetAddress InetSocketAddress ServerSocket Socket]))

(def keep-ended
  "How many ended sessions :sweep keeps listed, the newest, as the daemon
  keeps ended Workers' buffers."
  10)

(def mail-ms
  "How often the host looks for mail no poke announced."
  30000)

(defonce ^:private mail-wake
  (wake/waker))

(defn host-file
  "Where a running host leaves {:port :pid}."
  ([] (host-file (client/super-dir)))
  ([super-dir] (fs/path super-dir "host.edn")))

(defonce sessions
  (atom {}))

(defn- varv-command []
  (or (sysenv/getenv "VARV_HOST_VARV")
      (some-> (fs/which "varv") str)
      (str (fs/expand-home "~/.local/bin/varv"))))

(defn- send! [{:keys [in]} msg]
  (locking in
    (.write in (str (json/generate-string (assoc msg :jsonrpc "2.0")) "\n"))
    (.flush in)))

(defn- reply!
  [s method params & {:keys [ms]}]
  (let [id (swap! (:next-id s) inc)
        reply (promise)]
    (swap! (:pending s) assoc id reply)
    (send! s {:id id :method method :params params})
    (let [r (if ms (deref reply ms ::timeout) @reply)]
      (swap! (:pending s) dissoc id)
      r)))

(defn- request!
  [s method params & opts]
  (let [r (apply reply! s method params opts)]
    (when (and (map? r) (contains? r :result)) (:result r))))

(defn- read-loop!
  [s]
  (future
    (try
      (doseq [line (line-seq (io/reader (:out (:proc s))))
              :let [m (try (json/parse-string line true) (catch Exception _ nil))]
              :when (and m (:id m) (not (:method m)))]
        (when-let [reply (get @(:pending s) (:id m))] (deliver reply m)))
      (catch Exception _ nil)
      (finally
        (doseq [[_ reply] @(:pending s)] (deliver reply {:error :exited}))))))

(defn- alive? [s] (some-> (:proc s) :proc .isAlive))

(defn- signal-group! [s sig]
  (when-let [pid (some-> (:proc s) :proc .pid)]
    (p/shell {:continue true :out :discard :err :discard} "kill" (str "-" sig) "--" (str "-" pid))))

(defn- stop-session!
  [s & {:keys [grace-ms] :or {grace-ms 3000}}]
  (try (.close (:in s)) (catch Exception _ nil))
  (future
    (let [proc (:proc (:proc s))
          exited? (fn [ms] (.waitFor proc ms java.util.concurrent.TimeUnit/MILLISECONDS))]
      (when-not (exited? grace-ms)
        (signal-group! s "TERM")
        (when-not (exited? 2000) (signal-group! s "KILL"))))))

(defn- login-path
  []
  (let [{:keys [exit out err]} (p/shell {:env (sysenv/getenv) :out :string :err :string :continue true}
                                        "bash" "-l" "-c" "printf '\\n%s' \"$PATH\"")
        path (some-> out str/split-lines last str/trim)
        dirs #(remove str/blank? (str/split (or % "") #":"))]
    (if (and (zero? exit) (not (str/blank? path)))
      (str/join ":" (distinct (concat (dirs path) (dirs (sysenv/getenv "PATH")))))
      (binding [*out* *err*]
        (println "varv host: no login PATH from bash -l, so sessions keep the host's:" (str/trim (str err)))))))

(defn- conv-root [conversation]
  (let [d (conversation/dir conversation)]
    (if (fs/exists? d) (conversation/root d) d)))

(defn- format-delivery [{:keys [id kind text]}]
  (let [tag (str (if (= "steer" kind) "[Steering " "[Mail ") id "]")]
    (str tag " " (str/replace-first (str text) #"^\[Steering\] " ""))))

(defn open!
  "Run CONVERSATION's session in DIR with the login PATH and ENV added to
  its environment, replacing one already running it. Reclaims any interrupted
  durable deliveries in session.db so crashes mid-turn resume cleanly. Returns TITLE."
  [{:keys [conversation dir title env]}]
  (when-not (fs/directory? dir) (throw (ex-info (str "No directory " dir " for " conversation) {:error :no-dir})))
  (when-let [old (get @sessions conversation)] (stop-session! old :grace-ms 0))
  (let [root (conv-root conversation)
        _ (when (durable/exists? root)
            (try (durable/with-db root durable/reclaim-interrupted!)
                 (catch Exception e
                   (binding [*out* *err*] (println "varv host: reclaim failed for" conversation ":" (ex-message e))))))
        proc (p/process {:dir (str dir) :err :inherit
                         :env (merge (into {} (sysenv/getenv)) (some->> (login-path) (hash-map "PATH")) env)}
                        "setsid" (varv-command) "acp" "--id" conversation)
        s {:conversation conversation :title title :dir (str dir) :proc proc
           :in (io/writer (:in proc)) :pending (atom {}) :next-id (atom 0) :busy (atom false)}]
    (swap! sessions assoc conversation s)
    (read-loop! s)
    (future
      (when (request! s "initialize" {:protocolVersion 1} :ms 60000)
        (when-let [sid (:sessionId (request! s "session/new" {:cwd (str dir) :mcpServers []} :ms 120000))]
          (swap! sessions (fn [m] (if (= proc (get-in m [conversation :proc])) (assoc-in m [conversation :sid] sid) m)))
          (wake/poke! mail-wake))))
    title))

(defn release!
  "Mark CONVERSATION's session finished, so it takes no more mail, and note
  DIR, where its Worker's workspace went. Its name, or nil when none runs."
  [{:keys [conversation]}]
  (when (get @sessions conversation)
    (swap! sessions assoc-in [conversation :finished] true)
    (get-in @sessions [conversation :title])))

(defn end!
  "End CONVERSATION's session because its Worker ended. Its name, or nil."
  [{:keys [conversation now]}]
  (when-let [s (get @sessions conversation)]
    (swap! sessions update conversation assoc :finished true :ended-at ((or now #(System/currentTimeMillis))))
    (stop-session! s)
    (:title s)))

(defn sweep!
  "End the sessions of ENDED, the conversations of Workers that ended, and
  forget all but the newest keep-ended ended ones. [ended swept watching
  dropped], as eng/varv-super-sweep returns: sessions ended, 0 (the host has no
  timers to cancel), sessions still watching their mailbox, and forgotten."
  [{:keys [ended]}]
  (let [n (count (for [c ended :let [s (get @sessions c)] :when (and s (not (:finished s)))] (end! {:conversation c})))
        old (->> (vals @sessions) (filter :ended-at) (sort-by :ended-at >) (drop keep-ended) (map :conversation))]
    (swap! sessions #(apply dissoc % old))
    [n 0 (count (remove :finished (vals @sessions))) (count old)]))

(defn deliver!
  "Transactionally enqueue a direct delivery into CONVERSATION's session.db
  (exact-once by :id) and wake the hosted session without mailbox/*.json files.
  For :kind \"cancel\", sends JSON-RPC session/cancel directly to the live session."
  [{:keys [conversation id kind text]}]
  (let [root (conv-root conversation)]
    (if (= "cancel" kind)
      (do (when-let [s (get @sessions conversation)]
            (when (and (:sid s) (alive? s))
              (try (send! s {:method "session/cancel" :params {:sessionId (:sid s)}})
                   (catch Exception _ nil))))
          (when (and id (durable/exists? root))
            (durable/with-db root #(do (durable/enqueue! % {:id id :kind "cancel" :text (or text "")})
                                       (durable/mark-done! % id))))
          {:id id :delivered :cancel})
      (let [res (durable/with-db root #(durable/enqueue! % {:id id :kind (or kind "mail") :text text}))]
        (wake/poke! mail-wake)
        res))))

(defn- durable-waiting?
  [conversation]
  (let [root (conv-root conversation)]
    (and (durable/exists? root)
         (boolean (seq (durable/with-db root durable/pending))))))

(defn mail-waiting?
  "Whether CONVERSATION has a pending durable delivery or legacy mailbox message."
  [conversation]
  (or (durable-waiting? conversation)
      (let [root (conv-root conversation)]
        (boolean (some #(not= "cancel" (:kind %)) (inbox/pending root))))))

(defn wake!
  "Prompt each idle session with pending work: prefers direct transactional
  deliveries from session.db (marking turns/deliveries atomically), falling back
  to legacy [mail] wakes for file-based mailbox messages."
  []
  (doseq [{:keys [conversation sid finished busy] :as s} (vals @sessions)
          :when (and sid (not finished) (not @busy) (alive? s) (mail-waiting? conversation))]
    (reset! busy true)
    (future
      (try
        (let [root (conv-root conversation)
              claimed (when (durable/exists? root) (durable/with-db root durable/claim-next!))]
          (if claimed
            (let [{:keys [delivery turn-id]} claimed
                  {:keys [error result]} (reply! s "session/prompt"
                                                 {:sessionId sid :mailbox true
                                                  :prompt [{:type "text" :text (format-delivery delivery)}]})
                  phase (cond error :failed
                              (= "cancelled" (:stopReason result)) :interrupted
                              :else :done)]
              (durable/with-db root #(durable/finish-turn! % turn-id (:id delivery) phase
                                                           (when error (if (map? error) (:message error) (str error)))))
              (when error
                (binding [*out* *err*]
                  (println "varv host:" conversation "turn failed:" (if (map? error) (:message error) error)))))
            (let [{:keys [error]} (reply! s "session/prompt" {:sessionId sid :mailbox true
                                                              :prompt [{:type "text" :text "[mail]"}]})]
              (when error
                (binding [*out* *err*]
                  (println "varv host:" conversation "turn failed:" (if (map? error) (:message error) error)))))))
        (finally (reset! busy false) (wake/poke! mail-wake))))))

(defn handle [{:keys [op args]}]
  (case op
    :alive {:ok true}
    :wake (do (wake/poke! mail-wake) {:ok true})
    :open {:ok (open! args)}
    :deliver {:ok (deliver! args)}
    :release {:ok (release! args)}
    :end {:ok (end! args)}
    :sweep {:ok (sweep! args)}
    :list {:ok (vec (for [{:keys [conversation title sid finished ended-at] :as s} (vals @sessions)]
                      {:conversation conversation :title title :sid sid :finished (boolean finished)
                       :ended-at ended-at :alive (boolean (alive? s)) :busy @(:busy s)}))}
    {:error :unknown-op :message (str "no op " op)}))

(defn- serve-client [^Socket sock]
  (with-open [sock sock
              in (io/reader (.getInputStream sock))
              out (io/writer (.getOutputStream sock))]
    (let [r (try (handle (edn/read-string (.readLine in)))
                 (catch Exception e {:error (or (:error (ex-data e)) :failed) :message (ex-message e)}))]
      (.write out (str (pr-str r) "\n"))
      (.flush out))))

(defn start!
  "Listen on a loopback port named in SUPER-DIR's host-file and check the
  mailboxes every mail-ms. Returns a function that stops both."
  [super-dir]
  (let [server (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
        f (host-file super-dir)
        entry {:port (.getLocalPort server) :pid (.pid (java.lang.ProcessHandle/current))}
        running (atom true)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) (pr-str entry))
    (doto (Thread. #(while @running
                      (try (wake!) (catch Exception e (binding [*out* *err*] (println "varv host: wake:" (ex-message e)))))
                      (wake/wait! mail-wake mail-ms)))
      (.setDaemon true) (.start))
    (doto (Thread. #(while @running
                      (try (let [sock (.accept server)] (future (serve-client sock)))
                           (catch java.io.IOException _ nil))))
      (.setDaemon true) (.start))
    (fn []
      (reset! running false)
      (wake/poke! mail-wake)
      (.close server)
      (when (= entry (try (edn/read-string (slurp (str f))) (catch Exception _ nil)))
        (fs/delete-if-exists f)))))

(def quiet-ms
  "How long after a prompt the Router still counts as in use."
  60000)

(defn idle?
  "Whether ending the host now cuts no work short. A Worker's session holds it
  while actively running a turn; idle/waiting sessions let the host restart
  cleanly so stale code does not linger indefinitely."
  ([] (idle? (System/currentTimeMillis)))
  ([_now]
   (every? (fn [{:keys [finished busy] :as s}]
             (or (not (alive? s))
                 finished
                 (not @busy)))
           (vals @sessions))))

(defn serve!
  "`varv super host`: host sessions until the process ends, which ends them. It
  exits by itself once varv's code changed and it is idle?, and Shepherd starts
  it on the new code."
  []
  (let [super-dir (client/super-dir)
        boot (version/fingerprint)
        stop (start! super-dir)]
    (version/record! (str (client/data-dir)) "host" boot)
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(do (stop) (doseq [s (vals @sessions)] (stop-session! s :grace-ms 0)))))
    (println "varv host: listening for" super-dir "running" boot)
    (version/follow! {:boot boot :interval-ms (or (some-> (sysenv/getenv "VARV_SUPER_FOLLOW_MS") parse-long) 60000)
                      :idle? idle?
                      :gone? #(not (fs/directory? super-dir))
                      :exit! (fn [why]
                               (println "varv host: exiting because" why)
                               (System/exit 0))})
    @(promise)))

(defn call!
  "Send {:op OP :args ARGS} to the running host of SUPER-DIR; its :ok, or
  throw with its :error."
  ([op args] (call! (client/super-dir) op args))
  ([super-dir op args]
   (let [f (host-file super-dir)
         {:keys [port]} (when (fs/exists? f) (edn/read-string (slurp (str f))))]
     (when-not port (throw (ex-info "varv host is not running" {:error :no-host})))
     (with-open [sock (doto (Socket.) (.connect (InetSocketAddress. "127.0.0.1" (int port)) 2000) (.setSoTimeout 30000))
                 out (io/writer (.getOutputStream sock))
                 in (io/reader (.getInputStream sock))]
       (.write out (str (pr-str {:op op :args args}) "\n"))
       (.flush out)
       (let [{:keys [ok error message] :as r} (edn/read-string (.readLine in))]
         (if (contains? r :ok) ok (throw (ex-info (str "varv host: " (name error) (when message (str ": " message))) {:error error}))))))))

(defn poke!
  "Tell the host of SUPER-DIR that mail was written, so it wakes the session
  now. Quiet when no host answers: it looks again every mail-ms anyway."
  ([] (poke! (client/super-dir)))
  ([super-dir] (try (call! super-dir :wake {}) (catch Exception _ nil)) nil))

(defn up?
  "Whether a host answers."
  ([] (up? (client/super-dir)))
  ([super-dir] (try (true? (call! super-dir :alive {})) (catch Exception _ false))))

(defn open-router!
  "The Desk/Router session of CONVERSATION with TOKEN, MODEL (default Sonnet 5.5)
  and VARV_ROLE=router, named Router, in the headless host (T258). Respects an
  explicit VARV_MODEL in the environment (such as a test script)."
  [{:keys [conversation token model]}]
  (let [model (when-not (sysenv/getenv "VARV_MODEL") (or model "claude/claude-sonnet-5-5"))
        spec {:conversation conversation :dir (System/getProperty "user.home") :title "Router"
              :env (cond-> {"VARV_SUPER_TOKEN" token "VARV_ROLE" "router"}
                     model (assoc "VARV_MODEL" model))}]
    {:router (call! :open spec)}))

(defn start-router!
  "Start the Desk/Router now, as the controller does by itself when none runs.
  Registers the Router first, which revokes an earlier Router token, so a
  Router session already open is replaced."
  [dir]
  (let [{:keys [ok error message]} (client/call! dir {:command :register-router! :args {:conversation "router"}})]
    (when error (throw (ex-info (str "register-router!: " (name error) " " message) {:error error})))
    (open-router! {:conversation "router" :token (:token ok)})))
