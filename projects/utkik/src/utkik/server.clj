(ns utkik.server
  "`utkik serve`: the daemon. It binds 127.0.0.1 (port 0 or UTKIK_PORT),
  writes port and an owner-only token to the data dir, and answers one EDN
  request line per connection. Every write runs through utkik.store/commit!,
  so the event log is the truth. After a commit that writes events it POSTs
  `changed` to each port in listeners/ and wakes :wait callers. An owner
  decision reaches its connector only after the core validated it and the
  store committed it."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [utkik.client :as client]
            [utkik.conn.agy]
            [utkik.conn.local]
            [utkik.conn.varv]
            [utkik.connector :as connector]
            [utkik.jev :as jev]
            [utkik.model :as model]
            [utkik.policy :as policy]
            [utkik.store :as store])
  (:import [java.net InetAddress ServerSocket Socket SocketException]
           [java.security SecureRandom]))

(defn new-token
  "32 random bytes as 64 hex chars."
  []
  (let [b (byte-array 32)]
    (.nextBytes (SecureRandom.) b)
    (apply str (map #(format "%02x" (bit-and 0xff (int %))) b))))

(defn- http-post! [port body]
  (with-open [sock (Socket. "127.0.0.1" (int port))
              out (io/writer (.getOutputStream sock))]
    (.write out (str "POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: text/plain\r\nContent-Length: "
                     (count body) "\r\nConnection: close\r\n\r\n" body))
    (.flush out)))

(defn notify-views!
  "POSTs `changed` to every port registered in DIR's listeners/. A port that
  refuses the connection is forgotten."
  [dir]
  (let [ld (client/listeners-dir dir)]
    (doseq [f (when (fs/exists? ld) (sort-by str (fs/list-dir ld)))
            :let [port (try (parse-long (str/trim (slurp (str f)))) (catch Exception _ nil))]]
      (if-not port
        (fs/delete-if-exists f)
        (try (http-post! port "changed")
             (catch java.io.IOException _ (fs/delete-if-exists f)))))))

(defn register-view!
  "Remembers the view listening on PORT, so commits reload it."
  [dir port]
  (let [port (if (integer? port) port (parse-long (str port)))]
    (when-not (and port (< 0 port 65536)) (throw (ex-info "register-view! needs a :port" {:error :invalid})))
    (fs/create-dirs (client/listeners-dir dir))
    (spit (str (fs/path (client/listeners-dir dir) (str port))) (str port))
    {:port port}))

;; ---------------------------------------------------------------- commits

(defn- now-ms [ctx] ((:now ctx)))

(defn- changed! [ctx]
  (let [p @(:changed ctx)]
    (reset! (:changed ctx) (promise))
    (deliver p true))
  (try ((:notify ctx) (:dir ctx))
       (catch Exception e (binding [*out* *err*] (println "utkik: notifying views failed:" (ex-message e))))))

(declare run-commands!)

(defn- transient-error?
  "Whether exception E represents a temporary upstream failure worth retrying
  from the durable outbox."
  [e]
  (or (instance? java.io.IOException e)
      (contains? #{:down :unavailable :timeout} (:error (ex-data e)))))

(defn- outbox-backoff-ms [ctx attempts]
  (let [base (long (or (:outbox-backoff-ms ctx) 1000))
        cap (long (or (:outbox-max-backoff-ms ctx) 30000))]
    (min cap (* base (bit-shift-left 1 (min 15 (max 0 (dec (long attempts)))))))))

(defn- wake-outbox! [ctx]
  (when-let [a (:outbox-wake ctx)]
    (let [p @a]
      (reset! a (promise))
      (deliver p true))))

(defn- withdrawn-assign?
  "Whether PAYLOAD would start an assignment that was stopped or started
  since it was enqueued."
  [ctx {:keys [action assignment]}]
  (and (= :assign action) (not (model/assignment-pending? @(:state ctx) assignment))))

(defn- superseded-assign?
  "Whether PAYLOAD starts an assignment its ticket has moved on from. The
  ticket is not in trouble when that fails, and nothing would clear it."
  [ctx {:keys [action assignment]}]
  (and (= :assign action) (model/assignment-superseded? @(:state ctx) assignment)))

(defn- storage-error?
  "Whether E is SQLite failing, so nothing is known against the row at hand."
  [e]
  (contains? (ex-data e) :sql))

(defn- settle-failure!
  "Records in one commit that row ROW failed with E, for a retry or for good,
  and the trouble it is in. Returns :retried or :dead."
  [ctx {:keys [id thread payload attempts]} e]
  (let [now (now-ms ctx)
        attempts (inc (long attempts))
        retry? (and (transient-error? e) (< attempts (long (or (:outbox-max-attempts ctx) 5))))
        mark (fn [db] (if retry?
                        (store/mark-outbox-retry! db id attempts (+ now (outbox-backoff-ms ctx attempts)) (ex-message e) (model/iso now))
                        (store/mark-outbox-dead! db id attempts (ex-message e) (model/iso now))))]
    (binding [*out* *err*]
      (println "utkik: dispatching" (:action payload) "on" thread "failed:" (ex-message e)))
    ;; A ticket's executor thread clears its own trouble, so the owner is told on the ticket.
    (if (superseded-assign? ctx payload)
      (locking (:lock ctx) (mark (:db ctx)))
      (try (run-commands! ctx (str id "/failed-" attempts)
                          (constantly [{:command :upsert-thread!
                                        :args {:id (if-let [t (:ticket payload)] (str "ticket:" t) thread)
                                               :trouble (str (name (:action payload)) " failed: " (ex-message e))}}])
                          mark)
           (catch Exception e
             (when (storage-error? e) (throw e))
             (locking (:lock ctx) (mark (:db ctx))))))
    (if retry? :retried :dead)))

(defn- deliver-row!
  "Carries ROW out and settles it: its reply and its :done are one commit, so a
  crash leaves the row due with nothing of the reply. The next attempt sends
  the same :request-id. Returns :done, :retried or :dead. A storage failure is
  thrown and leaves the row due, and what the connector answered is kept in
  :delivered so that this process settles it later without sending again."
  [ctx {:keys [id source payload attempts] :as row}]
  (let [done (fn [db] (store/mark-outbox-done! db id (model/iso (now-ms ctx))))
        sent? (contains? @(:delivered ctx) id)]
    (if (and (not sent?) (or (not (:dispatch (connector/connector source)))
                             ;; A start that may have gone out is repeated, to name its Worker and cancel it.
                             (and (withdrawn-assign? ctx payload) (not (and (= :varv source) (pos? (long attempts)))))))
      (do (locking (:lock ctx) (done (:db ctx))) :done)
      (let [error (when-not sent?
                    (try (let [cmds (connector/dispatch! source (:conn-ctx ctx)
                                                         (cond-> (assoc payload :request-id id)
                                                           (withdrawn-assign? ctx payload) (assoc :withdrawn true)
                                                           (pos? (long attempts)) (assoc :repeat true)))]
                           (swap! (:delivered ctx) assoc id cmds)
                           nil)
                         (catch Exception e e)))
            error (or error
                      (try (if-let [cmds (seq (get @(:delivered ctx) id))]
                             (run-commands! ctx (str id "/reply") (constantly cmds) done)
                             (locking (:lock ctx) (done (:db ctx))))
                           nil
                           (catch Exception e
                             (when (storage-error? e) (throw e))
                             e)))
            outcome (if error (settle-failure! ctx row error) :done)]
        (swap! (:delivered ctx) dissoc id)
        outcome))))

(defn- drain-pass!
  "Delivers the outbox rows due now, counting into atom STATS."
  [ctx stats]
  (let [rows (locking (:lock ctx) (store/due-outbox (:db ctx) (now-ms ctx) 64))
        rows (filter #(or (nil? (:enabled ctx)) (contains? (:enabled ctx) (:source %))) rows)
        ;; A reply that drained here would deliver the rest of ROWS, and then this pass would again.
        reply-ctx (assoc ctx :drain-on-commit false)]
    (doseq [row rows]
      (swap! stats update (deliver-row! reply-ctx row) inc))
    (boolean (seq rows))))

(defn drain-outbox!
  "Drains due outbox rows through their connectors, and the rows their replies
  enqueue, marking each :done on success, :pending with backoff on transient
  failure, or :dead on permanent failure / exhausted attempts. Returns
  {:done n :retried n :dead n}. Throws when SQLite fails, and the rows left
  stay due."
  [ctx]
  (locking (:outbox-lock ctx)
    (let [stats (atom {:done 0 :retried 0 :dead 0})]
      (while (drain-pass! ctx stats))
      @stats)))

(defn- drain-or-log!
  "drain-outbox!, reporting a failure: the rows stay due for a later pass."
  [ctx]
  (try (drain-outbox! ctx)
       (catch Exception e
         (binding [*out* *err*] (println "utkik: outbox pass failed:" (ex-message e))))))

(defn run-commands!
  "Commits the commands (COMMANDS-OF state) return as one transaction under
  command id ID, with SETTLE (fn [db]) in it when given, then wakes views and
  drains due outbox rows. Returns the first command's result."
  [ctx id commands-of & [settle]]
  (let [r (locking (:lock ctx)
            (let [now (now-ms ctx)
                  r (store/commit! (:db ctx) @(:state ctx) id (model/iso now)
                                   #(model/decide-all % now (commands-of %))
                                   settle)]
              (reset! (:state ctx) (:state r))
              r))]
    (when (seq (:events r)) (changed! ctx))
    (when (seq (:outbox r))
      (wake-outbox! ctx)
      (when (:drain-on-commit ctx true)
        ;; The command is committed, so its caller must not hear that it failed.
        (drain-or-log! ctx)))
    (:result r)))

;; ---------------------------------------------------------------- reads

(defn- views
  "{:views model/views :sections atom}, the reads of state ST at NOW, kept
  until an event is written or a snooze or deferral runs out. The lock makes
  concurrent readers of a new state wait for one computation instead of each
  making their own."
  [ctx st now]
  (locking (:views ctx)
    (let [{:keys [seq from until] :as kept} @(:views ctx)]
      (if (and (= seq (:last-seq st)) (<= from now) (or (nil? until) (< now until)))
        kept
        (reset! (:views ctx) {:seq (:last-seq st) :from now :until (model/views-until st now)
                              :views (model/views st now) :sections (atom {})})))))

(defn- sections
  "model/sections over the kept views, itself kept with them. Printing it
  takes longer than making it, so its text is kept too, as metadata that
  `response-text` finds."
  [ctx st now {:keys [source include-archived full]}]
  (let [args {:source (some-> source keyword) :include-archived (boolean include-archived) :full (boolean full)}
        {:keys [views sections]} (views ctx st now)]
    (or (get @sections args)
        (let [r (model/sections views args)
              r (with-meta r {::text (delay (pr-str r))})]
          (swap! sections assoc args r)
          r))))

(defn- response-text [response]
  (if-let [text (::text (meta (:ok response)))]
    (str "{:ok " @text "}")
    (pr-str response)))

(defn- events-after [ctx {:keys [after thread limit]}]
  (locking (:lock ctx)
    (let [tid (when thread (model/resolve-thread @(:state ctx) thread))]
      {:last (:last-seq @(:state ctx))
       :events (store/events (:db ctx) {:after (or after 0) :thread tid :limit (or limit 100)})})))

(defn- wait!
  "Events after AFTER (now when nil), only THREAD's when given, as soon as
  there are any or TIMEOUT-S has passed."
  [ctx {:keys [after timeout-s thread limit]}]
  (let [after (or after (:last-seq @(:state ctx)))
        deadline (+ (System/currentTimeMillis) (* 1000 (or timeout-s 30)))]
    (loop []
      (let [p @(:changed ctx)
            {:keys [events last]} (events-after ctx {:after after :thread thread :limit limit})
            left (- deadline (System/currentTimeMillis))]
        (cond
          (seq events) {:events events :cursor (:seq (peek events)) :timeout false}
          (pos? left) (do (deref p left nil) (recur))
          :else {:events [] :cursor (max after last) :timeout true})))))

(defn- policy-of
  "The policy in force: the loaded one, with the accept-mode the owner last set."
  [ctx]
  (let [mode (:accept-mode @(:state ctx))]
    (cond-> (:policy ctx) mode (policy/with-accept-mode mode))))

(defn- governed-policy
  "policy-of with the :live-quota the budget governor weighs."
  [ctx]
  (let [quota (connector/quota (:conn-ctx ctx))]
    (cond-> (policy-of ctx) quota (assoc :live-quota quota))))

(defn- read-command [ctx command args]
  (let [st @(:state ctx)
        now (now-ms ctx)]
    (case command
      :ping {:pong true :seq (:last-seq st) :threads (count (:threads st)) :sources (vec (connector/sources))
             :badge (model/badge (:views (views ctx st now)))}
      :sections (sections ctx st now args)
      :thread (model/full-view st now (model/resolve-thread st (or (:id args) (:thread args))))
      :events (:events (events-after ctx {:after (:after args 0) :thread (:thread args) :limit (:limit args 20)}))
      :outbox (locking (:lock ctx) (store/outbox-rows (:db ctx) args))
      :policy (policy-of ctx)
      :budget (model/budget-status st (governed-policy ctx) now)
      :tickets (vec (sort-by :id (vals (:tickets st))))
      :ticket (model/resolve-ticket st (or (:id args) (:ticket args)))
      :assignments (vec (sort-by :seq (vals (:assignments st))))
      :triggers (vec (sort-by :seq (vals (:triggers st))))
      :wait (wait! ctx args)
      ::none)))

;; ---------------------------------------------------------------- requests

(defn- prepare-ingest
  "Runs Jev tier classification outside the store lock when an explicit
  trigger has no inline override tag, and attaches the current policy."
  [ctx args]
  (let [pol (governed-policy ctx)
        text (str (or (:text args) (:title args) ""))
        tags (jev/parse-inline-tags text)
        explicit? (not= :inferred (some-> (:kind args) keyword))
        need-jev? (and explicit?
                       (nil? (:jev args))
                       (nil? (:tier args))
                       (not (:explicit-design tags))
                       (not (:explicit-small tags))
                       (not (str/blank? text)))
        jev-res (when need-jev?
                  ((:jev-classify ctx) text
                   :project (:project args)
                   :threshold (get-in pol [:jev :threshold] jev/default-threshold)))]
    (cond-> (assoc args :policy pol)
      jev-res (assoc :jev jev-res))))

(defn handle
  "The response to one request map {:command :args :token :id}."
  [ctx {:keys [token id command args]}]
  (try
    (if-not (and (string? token) (= token (:token ctx)))
      {:error :unauthorized :message "bad or missing token"}
      (let [command (keyword command)
            args (or args {})
            read (read-command ctx command args)
            id (or id ((:new-id ctx)))]
        (if (not= ::none read)
          {:ok read}
          {:ok (case command
                 :register-view! (register-view! (:dir ctx) (:port args))
                 :set-accept-mode!
                 (let [pol' (policy/with-accept-mode (policy-of ctx) (:mode args))]
                   (run-commands! ctx id (constantly [{:command :policy-changed!
                                                       :args {:policy-ver (:policy-ver pol')
                                                              :accept-mode (:accept-mode pol')}}])))
                 :ingest!
                 (let [args' (prepare-ingest ctx args)]
                   (run-commands! ctx id (constantly [{:command :ingest! :args args'}])))
                 (:propose-plan! :approve-design! :dispatch-assignment! :escalate-design! :approve! :triage!)
                 (let [args' (assoc args :policy (governed-policy ctx))]
                   (run-commands! ctx id (constantly [{:command command :args args'}])))
                 :new-thread!
                 (let [source (keyword (or (:source args) :local))
                       args (connector/prepare-thread source (:conn-ctx ctx) args)]
                   (run-commands! ctx id #(connector/new-thread source % args)))
                 :fork-thread!
                 (let [t (read-command ctx :thread args)
                       args (connector/fork-thread (:conn-ctx ctx) t (dissoc args :id :thread))]
                   (run-commands! ctx id #(connector/new-thread (:source t) % args)))
                 (run-commands! ctx id (constantly [{:command command :args args}])))})))
    (catch clojure.lang.ExceptionInfo e
      {:error (or (:error (ex-data e)) :failed) :message (ex-message e)})
    (catch Exception e
      {:error :failed :message (str (ex-message e))})))

(defn- serve-client [ctx ^Socket sock]
  (with-open [sock sock
              in (io/reader (.getInputStream sock))
              out (io/writer (.getOutputStream sock))]
    (let [line (.readLine in)
          response (try (let [req (edn/read-string line)]
                          (if (map? req) (handle ctx req) {:error :bad-request :message "a request is one EDN map"}))
                        (catch Exception e {:error :bad-request :message (ex-message e)}))]
      (.write out ^String (response-text response))
      (.write out "\n")
      (.flush out))))

(defn- daemon-thread [name f]
  (doto (Thread. ^Runnable f ^String name) (.setDaemon true) (.start)))

(defn- write-private! [f s]
  (fs/delete-if-exists f)
  (fs/create-file f {:posix-file-permissions "rw-------"})
  (spit (str f) s))

(defn- running-elsewhere? [dir]
  (try (contains? (client/call! dir {:command :ping :timeout-ms 2000}) :ok)
       (catch Exception _ false)))

(defn start!
  "Starts the daemon on DIR (default the data dir) and returns its ctx; stop!
  stops it. Options: :port (default UTKIK_PORT, else 0), :now (a 0-arg fn
  returning epoch ms), :notify (fn [dir], default notify-views!), :connectors
  (the sources whose connectors start and dispatch: a collection or a
  comma-separated string; default UTKIK_CONNECTORS, else every registered
  one), :connector-opts ({source options}, handed to connectors as ctx
  :options), :connectors? (default true; false starts none), :sqlite-opts (for
  utkik.sqlite/open), :new-id (fn [] id) for requests that carry none."
  ([] (start! {}))
  ([{:keys [dir port now notify connectors? connectors connector-opts
            policy policy-path jev-classify
            outbox-worker? drain-on-commit outbox-tick-ms outbox-backoff-ms outbox-max-attempts sqlite-opts new-id]
     :or {connectors? true drain-on-commit true outbox-tick-ms 2000 outbox-backoff-ms 1000 outbox-max-attempts 5}}]
   (let [dir (str (or dir (client/data-dir)))
         _ (fs/create-dirs dir)
         _ (when (running-elsewhere? dir) (throw (ex-info (str "utkik is already serving " dir) {:error :running})))
         db (store/open (str (fs/path dir "utkik.db")) sqlite-opts)
         tf (fs/path dir "token")
         known (when (fs/exists? tf) (str/trim (slurp (str tf))))
         token (if (and known (re-matches #"[0-9a-f]{64}" known)) known (new-token))
         port (or port (some-> (System/getenv "UTKIK_PORT") parse-long) 0)
         server (ServerSocket. (int port) 50 (InetAddress/getByName "127.0.0.1"))
         outbox-worker? (if (some? outbox-worker?) outbox-worker? connectors?)
         ctx {:dir dir :db db :token token :server server
              :state (atom (store/replay db))
              :views (atom nil)
              :policy (policy/load-policy {:policy policy :policy-path policy-path})
              :jev-classify (or jev-classify jev/classify)
              :lock (Object.)
              :outbox-lock (Object.)
              :outbox-wake (atom (promise))
              :delivered (atom {})
              :new-id (or new-id client/new-id)
              :drain-on-commit drain-on-commit
              :outbox-backoff-ms outbox-backoff-ms
              :outbox-max-attempts outbox-max-attempts
              :changed (atom (promise))
              :stopped (atom false)
              :now (or now #(System/currentTimeMillis))
              :notify (or notify notify-views!)
              :enabled (connector/parse-sources (or connectors (System/getenv "UTKIK_CONNECTORS")))}
         ctx (assoc ctx :conn-ctx {:call (fn [command args] (handle ctx {:token token :command command :args args}))
                                   :options (or connector-opts {})
                                   :handles (atom {})})]
     (when-not (= token known) (write-private! tf token))
     (fs/set-posix-file-permissions tf "rw-------")
     (spit (str (fs/path dir "port")) (str (.getLocalPort server)))
     (daemon-thread "utkik-accept"
                    #(while (not @(:stopped ctx))
                       (try (let [sock (.accept server)]
                              (daemon-thread "utkik-client" (fn [] (try (serve-client ctx sock) (catch Exception _ nil)))))
                            (catch SocketException _ nil))))
     (let [handles (when connectors? (connector/start-connectors! (:conn-ctx ctx) (:enabled ctx)))
           _ (reset! (get-in ctx [:conn-ctx :handles]) (or handles {}))
           pass-thread (when outbox-worker?
                         (daemon-thread "utkik-outbox"
                                        #(while (not @(:stopped ctx))
                                           (drain-or-log! ctx)
                                           (when-not @(:stopped ctx)
                                             (deref @(:outbox-wake ctx) (long outbox-tick-ms) nil)))))]
       (assoc ctx :port (.getLocalPort server) :connectors handles :outbox-thread pass-thread)))))

(defn stop!
  "Stops the daemon CTX: connectors, outbox worker, socket, port file, database."
  [ctx]
  (reset! (:stopped ctx) true)
  (wake-outbox! ctx)
  (when-let [^Thread t (:outbox-thread ctx)] (.join t 3000))
  (connector/stop-connectors! (:connectors ctx))
  (.close ^ServerSocket (:server ctx))
  (let [pf (fs/path (:dir ctx) "port")]
    (when (and (fs/exists? pf) (= (str (:port ctx)) (str/trim (slurp (str pf)))))
      (fs/delete-if-exists pf)))
  (locking (:lock ctx) (store/close! (:db ctx)))
  nil)

(defn serve!
  "`utkik serve`: start! and block until the process ends."
  [opts]
  (let [ctx (start! opts)]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(try (stop! ctx) (catch Exception _ nil))))
    (println (str "utkik: serving " (:dir ctx) " on 127.0.0.1:" (:port ctx)))
    (flush)
    @(promise)))
