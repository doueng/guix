(ns bbh.super.host
  "The headless session host (T258): what the bbh-super Emacs daemon does for
  the controller, without Emacs, for when Tern is the frontend. It runs each
  Router and Worker session as `bbh acp --id CONVERSATION` in its own process
  group, speaks ACP to it over stdio, and wakes an idle session with the
  prompt [mail] when its mailbox holds a message, checking every second as
  eng/bbh-mail-watch does. It lives apart from the controller, which restarts
  when bbh's code changes, so sessions outlive those restarts as they outlive
  them in the daemon.

  The controller reaches it over a loopback socket named in
  <super-dir>/host.edn: one EDN request per connection, {:op :args}, as the
  controller's own socket takes. The ops are those the controller called
  through emacsclient: :open (eng/bbh-super-open), :release, :end, :sweep and
  :alive. Transcripts are each session's messages.jsonl, which bbh acp
  writes; Tern shows them."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bbh.conversation :as conversation]
            [bbh.inbox :as inbox]
            [bbh.super.client :as client]
            [bbh.super.emacs :as emacs]
            [bbh.super.frontend :as frontend]
            [bbh.sysenv :as sysenv]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net InetAddress InetSocketAddress ServerSocket Socket]))

(def keep-ended
  "How many ended sessions :sweep keeps listed, the newest, as the daemon
  keeps ended Workers' buffers."
  10)

(def mail-ms 1000)

(defn host-file
  "Where a running host leaves {:port :pid}."
  ([] (host-file (client/super-dir)))
  ([super-dir] (fs/path super-dir "host.edn")))

;;; Sessions.

(defonce sessions
  ;; conversation -> {:conversation :title :dir :proc :in :pending :next-id
  ;;                  :sid :busy :finished :ended-at}
  (atom {}))

(defn- bbh-command []
  (or (sysenv/getenv "BBH_HOST_BBH")
      (some-> (fs/which "bbh") str)
      (str (fs/expand-home "~/.local/bin/bbh"))))

(defn- send! [{:keys [in]} msg]
  (locking in
    (.write in (str (json/generate-string (assoc msg :jsonrpc "2.0")) "\n"))
    (.flush in)))

(defn- reply!
  "Call METHOD on session S and return its whole JSON-RPC reply, ::timeout
  after MS, or {:error :exited} when the session exits first."
  [s method params & {:keys [ms]}]
  (let [id (swap! (:next-id s) inc)
        reply (promise)]
    (swap! (:pending s) assoc id reply)
    (send! s {:id id :method method :params params})
    (let [r (if ms (deref reply ms ::timeout) @reply)]
      (swap! (:pending s) dissoc id)
      r)))

(defn- request!
  "Call METHOD on session S and return the result; nil when it errs or times out."
  [s method params & opts]
  (let [r (apply reply! s method params opts)]
    (when (and (map? r) (contains? r :result)) (:result r))))

(defn- read-loop!
  "Answer each response from session S's stdout to the request that waits on it."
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
  "Close session S's stdin, as agent-shell's shutdown does, then end its
  process group if it has not exited within GRACE-MS."
  [s & {:keys [grace-ms] :or {grace-ms 3000}}]
  (try (.close (:in s)) (catch Exception _ nil))
  (future
    (let [proc (:proc (:proc s))
          exited? (fn [ms] (.waitFor proc ms java.util.concurrent.TimeUnit/MILLISECONDS))]
      (when-not (exited? grace-ms)
        (signal-group! s "TERM")
        (when-not (exited? 2000) (signal-group! s "KILL"))))))

(defn- login-path
  "PATH as the person's login shell sets it, followed by the host's own
  entries it lacks, or nil when bash fails. The bbh-host service runs with
  only the Guix profiles on PATH, as the Emacs daemon did, but every Emacs
  loads Doom's envvar file, the login PATH, so its sessions found claude, wf
  and the other launchers in ~/.local/bin. The host has no such file, so it
  asks the login shell, as Rex does when it resumes a pane."
  []
  (let [{:keys [exit out err]} (p/shell {:env (sysenv/getenv) :out :string :err :string :continue true}
                                        "bash" "-l" "-c" "printf '\\n%s' \"$PATH\"")
        path (some-> out str/split-lines last str/trim)
        dirs #(remove str/blank? (str/split (or % "") #":"))]
    (if (and (zero? exit) (not (str/blank? path)))
      (str/join ":" (distinct (concat (dirs path) (dirs (sysenv/getenv "PATH")))))
      (binding [*out* *err*]
        (println "bbh host: no login PATH from bash -l, so sessions keep the host's:" (str/trim (str err)))))))

(defn open!
  "Run CONVERSATION's session in DIR with the login PATH and ENV added to
  its environment, replacing one already running it. Returns TITLE, its name."
  [{:keys [conversation dir title env]}]
  (when-not (fs/directory? dir) (throw (ex-info (str "No directory " dir " for " conversation) {:error :no-dir})))
  (when-let [old (get @sessions conversation)] (stop-session! old :grace-ms 0))
  (let [proc (p/process {:dir (str dir) :err :inherit
                         :env (merge (into {} (sysenv/getenv)) (some->> (login-path) (hash-map "PATH")) env)}
                        "setsid" (bbh-command) "acp" "--id" conversation)
        s {:conversation conversation :title title :dir (str dir) :proc proc
           :in (io/writer (:in proc)) :pending (atom {}) :next-id (atom 0) :busy (atom false)}]
    (swap! sessions assoc conversation s)
    (read-loop! s)
    (future
      (when (request! s "initialize" {:protocolVersion 1} :ms 60000)
        (when-let [sid (:sessionId (request! s "session/new" {:cwd (str dir) :mcpServers []} :ms 120000))]
          (swap! sessions (fn [m] (if (= proc (get-in m [conversation :proc])) (assoc-in m [conversation :sid] sid) m))))))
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
  [{:keys [conversation]}]
  (when-let [s (get @sessions conversation)]
    (swap! sessions update conversation assoc :finished true :ended-at (System/currentTimeMillis))
    (stop-session! s)
    (:title s)))

(defn sweep!
  "End the sessions of ENDED, the conversations of Workers that ended, and
  forget all but the newest keep-ended ended ones. [ended swept watching
  dropped], as eng/bbh-super-sweep returns: sessions ended, 0 (the host has no
  timers to cancel), sessions still watching their mailbox, and forgotten."
  [{:keys [ended]}]
  (let [n (count (for [c ended :let [s (get @sessions c)] :when (and s (not (:finished s)))] (end! {:conversation c})))
        old (->> (vals @sessions) (filter :ended-at) (sort-by :ended-at >) (drop keep-ended) (map :conversation))]
    (swap! sessions #(apply dissoc % old))
    [n 0 (count (remove :finished (vals @sessions))) (count old)]))

;;; Mail.

(defn mail-waiting?
  "Whether CONVERSATION's mailbox holds a message for the agent. A cancel is
  not one: bbh acts on it without a turn."
  [conversation]
  (let [d (conversation/dir conversation)
        root (if (fs/exists? d) (conversation/root d) d)]
    (boolean (some #(not= "cancel" (:kind %)) (inbox/pending root)))))

(defn wake!
  "Prompt each idle session with mail waiting with [mail]. A turn that fails
  goes to stderr, the bbh-host log, as the Emacs daemon showed it in the
  session's buffer."
  []
  (doseq [{:keys [conversation sid finished busy] :as s} (vals @sessions)
          :when (and sid (not finished) (not @busy) (alive? s) (mail-waiting? conversation))]
    (reset! busy true)
    (future
      (try (let [{:keys [error]} (reply! s "session/prompt" {:sessionId sid :prompt [{:type "text" :text "[mail]"}]})]
             (when error
               (binding [*out* *err*]
                 (println "bbh host:" conversation "turn failed:" (if (map? error) (:message error) error)))))
           (finally (reset! busy false))))))

;;; The socket.

(defn handle [{:keys [op args]}]
  (case op
    :alive {:ok true}
    :open {:ok (open! args)}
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
        running (atom true)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) (pr-str {:port (.getLocalPort server) :pid (.pid (java.lang.ProcessHandle/current))}))
    (doto (Thread. #(while @running
                      (try (wake!) (catch Exception e (binding [*out* *err*] (println "bbh host: wake:" (ex-message e)))))
                      (Thread/sleep mail-ms)))
      (.setDaemon true) (.start))
    (doto (Thread. #(while @running
                      (try (let [sock (.accept server)] (future (serve-client sock)))
                           (catch java.io.IOException _ nil))))
      (.setDaemon true) (.start))
    (fn []
      (reset! running false)
      (.close server)
      (fs/delete-if-exists f))))

(defn serve!
  "`bbh super host`: host sessions until the process ends. Ending it ends them."
  []
  (let [stop (start! (client/super-dir))]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(do (stop) (doseq [s (vals @sessions)] (stop-session! s :grace-ms 0)))))
    (println "bbh host: listening for" (client/super-dir))
    @(promise)))

;;; The controller's side.

(defn call!
  "Send {:op OP :args ARGS} to the running host of SUPER-DIR; its :ok, or
  throw with its :error."
  ([op args] (call! (client/super-dir) op args))
  ([super-dir op args]
   (let [f (host-file super-dir)
         {:keys [port]} (when (fs/exists? f) (edn/read-string (slurp (str f))))]
     (when-not port (throw (ex-info "bbh host is not running" {:error :no-host})))
     (with-open [sock (doto (Socket.) (.connect (InetSocketAddress. "127.0.0.1" (int port)) 2000) (.setSoTimeout 30000))
                 out (io/writer (.getOutputStream sock))
                 in (io/reader (.getInputStream sock))]
       (.write out (str (pr-str {:op op :args args}) "\n"))
       (.flush out)
       (let [{:keys [ok error message] :as r} (edn/read-string (.readLine in))]
         (if (contains? r :ok) ok (throw (ex-info (str "bbh host: " (name error) (when message (str ": " message))) {:error error}))))))))

(defn in-emacs!
  "Call elisp F on CONVERSATION in the bbh-super Emacs when that daemon runs,
  else nil. For the switch from Emacs to the host (T258): sessions opened
  before bbh-host started still run in the daemon until they end."
  [f conversation & args]
  (when (emacs/alive?) (apply emacs/call! f conversation args)))

(defn open-here!
  "Open SPEC's session in the host, first ending the same conversation's
  session in the Emacs daemon when one runs there, so a session that moves
  to the host, as the Router does when it restarts after the switch, never
  runs twice with both answering its mail. Returns its name."
  [spec]
  (in-emacs! "eng/bbh-super-end" (:conversation spec))
  (call! :open spec))

(defn up?
  "Whether a host answers."
  ([] (up? (client/super-dir)))
  ([super-dir] (try (true? (call! super-dir :alive {})) (catch Exception _ false))))

(defn use?
  "Whether the controller's sessions go to this host: bbh.super.frontend
  picks it and one answers. While none does, they go to the Emacs daemon, so
  switching the frontend before the host runs strands no Worker."
  []
  (and (= :headless (frontend/host))
       (up?)))
