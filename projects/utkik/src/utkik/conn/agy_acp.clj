(ns utkik.conn.agy-acp
  "One `agy acp` process over stdio, and the supervisor that keeps one
  running. The process is agy unmodified, started as `agy acp
  --process-per-session --dangerously-skip-permissions`: the front process
  holds no model context, each session gets its own process, and agy's own
  always-allow default stands, as it does for `agy -p`.

  A client has a reader thread that frames stdout (utkik.acp/feed) and an
  executor that runs everything agy says, responses included, in the order
  agy said it. session/load replays a session's history as session/update
  before it answers, and that order is what tells replayed text from a live
  turn. Requests agy sends that utkik does not offer get method-not-found at
  once; session/request_permission is held until the owner answers it, once.
  The last 40 stderr lines are kept for the trouble a crash shows."
  (:require [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [utkik.acp :as acp])
  (:import [java.io IOException]
           [java.util.concurrent ExecutorService Executors]))

(def default-argv ["agy" "acp" "--process-per-session" "--dangerously-skip-permissions"])

(def version "0.2")

(defn- log! [& xs] (binding [*out* *err*] (apply println "utkik agy acp:" xs)))

(defn alive? [client] (and client @(:alive client)))

(defn stderr-tail
  "The last stderr lines CLIENT's process wrote, joined."
  [client]
  (str/join "\n" @(:stderr client)))

(defn- write!
  "Writes MSG to CLIENT's agy. False when the pipe is gone."
  [client msg]
  (try (locking (:write-lock client)
         (let [^java.io.Writer w (:writer client)]
           (.write w ^String (acp/encode msg))
           (.flush w)
           true))
       (catch IOException _ false)))

(defn- submit! [client f]
  (try (.submit ^ExecutorService (:exec client)
                ^Runnable (fn [] (try (f) (catch Throwable e (log! "handler failed:" (ex-message e))))))
       (catch Exception _ nil)))

(defn- disconnected [] {:error {:code :disconnected :message "agy acp went away"}})

(defn request!
  "Sends request METHOD with PARAMS to CLIENT's agy. Returns a promise of
  the response message ({:result} or {:error}); ON-DONE, when given, gets it
  on the client's executor. A dead client answers {:error {:code
  :disconnected}}."
  ([client method params] (request! client method params nil))
  ([client method params on-done]
   (let [pr (promise)
         entry {:promise pr :on-done on-done}
         out (volatile! nil)
         _ (swap! (:rpc client) (fn [rpc] (let [[rpc' msg] (acp/issue rpc method params entry)] (vreset! out msg) rpc')))
         msg @out]
     (when-not (and (alive? client) (write! client msg))
       (let [[old _] (swap-vals! (:rpc client) #(first (acp/settle % msg)))]
         (when (second (acp/settle old msg))
           (let [r (disconnected)]
             (deliver pr r)
             (when on-done (submit! client #(on-done r)))))))
     pr)))

(defn call!
  "The result of request METHOD with PARAMS, waiting at most TIMEOUT-MS.
  Throws ex-info {:error :acp :code} for an error answer, {:error :timeout}
  when agy does not answer in time."
  [client method params timeout-ms]
  (let [r (deref (request! client method params) timeout-ms ::timeout)]
    (cond (= ::timeout r) (throw (ex-info (str "agy acp: " method " timed out") {:error :timeout :method method}))
          (:error r) (throw (ex-info (str "agy acp: " method ": " (get-in r [:error :message]))
                                     {:error :acp :code (get-in r [:error :code]) :method method}))
          :else (:result r))))

(defn notify!
  "Sends notification METHOD with PARAMS. False when the pipe is gone."
  [client method params]
  (and (alive? client) (write! client (acp/notification-msg method params))))

(defn answer-once!
  "Answers agy's held request ID with RESULT, unless it was answered already.
  Returns the request message when this call answered it, else nil."
  [client id result]
  (let [[old _] (swap-vals! (:inbound client) #(first (acp/answer-once % id)))]
    (when-let [m (get old id)]
      (write! client (acp/result-msg id result))
      m)))

(defn held
  "agy's requests that wait on the owner, for session SID or all."
  ([client] (vec (vals @(:inbound client))))
  ([client sid] (filterv #(= sid (get-in % [:params :sessionId])) (held client))))

(defn- handle-line! [client line]
  (let [{:keys [kind msg]} (acp/decode line)
        {:keys [on-notify on-request]} (:handlers client)]
    (case kind
      :response (let [[old _] (swap-vals! (:rpc client) #(first (acp/settle % msg)))
                      e (second (acp/settle old msg))]
                  (when e
                    (submit! client #(do (deliver (:promise e) msg)
                                         (when-let [f (:on-done e)] (f msg))))))
      :request (case (acp/inbound-route (:method msg))
                 :permission (do (swap! (:inbound client) acp/hold msg)
                                 (submit! client #(on-request client msg)))
                 :unsupported (write! client (acp/error-msg (:id msg) acp/method-not-found
                                                            (str "utkik does not offer " (:method msg)))))
      :notification (submit! client #(on-notify client msg))
      :invalid (log! "ignoring a line that is not JSON-RPC 2.0"))))

(defn- read-loop
  "Reads agy's stdout until it ends: :eof, or :overflow for a line past
  utkik.acp/max-frame."
  [client ^java.io.InputStream in cap]
  (let [buf (byte-array 65536)]
    (loop [fr acp/empty-framer]
      (let [n (try (.read in buf) (catch IOException _ -1))]
        (if (neg? n)
          :eof
          (let [{:keys [framer lines overflow]} (acp/feed fr (java.util.Arrays/copyOf buf n) cap)]
            (doseq [l lines] (handle-line! client l))
            (if overflow :overflow (recur framer))))))))

(defn- finish!
  "After agy's stdout ended: every request utkik awaits hears it went away,
  and agy's held requests are dropped, since no answer can reach them now.
  ON-EXIT runs last on the executor, after everything agy said before."
  [client reason]
  (reset! (:alive client) false)
  (let [proc (:proc client)]
    (when (= :overflow reason) (p/destroy-tree proc))
    (let [exit (try (deref proc 5000 nil) (catch Exception _ nil))
          ;; Wait for the stderr reader to finish draining before settling turns
          ;; so turn-ended! and on-exit see the process's final stderr lines.
          _ (when-let [ed (:err-done client)] (deref ed 1000 nil))
          [old _] (swap-vals! (:rpc client) #(first (acp/settle-all %)))]
      (doseq [e (second (acp/settle-all old))]
        (submit! client #(let [r (disconnected)]
                           (deliver (:promise e) r)
                           (when-let [f (:on-done e)] (f r)))))
      (reset! (:inbound client) {})
      (submit! client #(try ((get-in client [:handlers :on-exit])
                             client {:reason reason :exit (:exit exit) :planned @(:stopping client)
                                     :stderr (stderr-tail client)})
                            (finally (deliver (:exited client) true))))
      (.shutdown ^ExecutorService (:exec client)))))

(defn- daemon-thread [name f] (doto (Thread. ^Runnable f ^String name) (.setDaemon true) (.start)))

(defn stop!
  "Stops CLIENT: answers every request agy holds as cancelled, so no session
  process waits on an owner who is gone, then ends the process."
  [client]
  (when client
    (reset! (:stopping client) true)
    (doseq [m (held client)] (answer-once! client (:id m) {:outcome {:outcome "cancelled"}}))
    (try (.close ^java.io.Writer (:writer client)) (catch IOException _ nil))
    (let [proc (:proc client)]
      (when (nil? (deref proc 2000 nil)) (p/destroy-tree proc)))
    (deref (:exited client) 5000 nil)
    nil))

(defn start!
  "Starts `agy acp` (ARGV) and completes initialize before it returns, since
  agy refuses session/* calls (auth-required) until initialize has settled.
  Options: :argv, :env (extra), :dir, :run-id (this process's name in cards),
  :on-notify (fn [client msg]), :on-request (fn [client msg]) for a held
  permission request, :on-exit (fn [client info]), :init-timeout-ms,
  :max-frame. Throws when agy does not start or initialize fails."
  [{:keys [argv env dir run-id on-notify on-request on-exit init-timeout-ms max-frame]
    :or {init-timeout-ms 30000 max-frame acp/max-frame}}]
  (let [proc (apply p/process (cond-> {:shutdown nil} env (assoc :extra-env env) dir (assoc :dir dir))
                    (or argv default-argv))
        client {:run-id run-id :proc proc :pid (.pid ^Process (:proc proc))
                :writer (io/writer (:in proc) :encoding "UTF-8") :write-lock (Object.)
                :rpc (atom acp/empty-rpc) :inbound (atom {}) :stderr (atom [])
                :alive (atom true) :stopping (atom false) :exited (promise) :err-done (promise)
                :exec (Executors/newSingleThreadExecutor)
                :handlers {:on-notify (or on-notify (fn [_ _]))
                           :on-request (or on-request (fn [c m] (answer-once! c (:id m) {:outcome {:outcome "cancelled"}})))
                           :on-exit (or on-exit (fn [_ _]))}}]
    (daemon-thread "utkik-agy-acp-err"
                   #(try (doseq [l (line-seq (io/reader (:err proc)))]
                           (swap! (:stderr client) (fn [v] (vec (take-last 40 (conj v l))))))
                         (catch IOException _ nil)
                         (finally (deliver (:err-done client) true))))
    (daemon-thread "utkik-agy-acp-out" #(finish! client (read-loop client (:out proc) max-frame)))
    (try (assoc client :init (call! client "initialize" (acp/initialize-params version) init-timeout-ms))
         (catch Exception e
           (stop! client)
           (throw (ex-info (str (ex-message e) (when-let [t (not-empty (stderr-tail client))] (str "\n" t)))
                           (ex-data e)))))))


(defn current
  "SUP's live client, or nil while agy is down or restarting."
  [sup]
  (let [c @(:current sup)] (when (alive? c) c)))

(defn await-client
  "SUP's live client, waiting up to MS for one to come up, or nil."
  [sup ms]
  (or (current sup)
      (let [pr (promise) k (gensym "await")]
        (add-watch (:current sup) k (fn [_ _ _ c] (when (alive? c) (deliver pr c))))
        (try (or (current sup) (deref pr ms nil))
             (finally (remove-watch (:current sup) k))))))

(defn supervise!
  "Keeps one client (start!, with OPTS) running until stop-supervisor!.
  Each process gets run id RUN-BASE:N. After a failed start or an exit it
  waits utkik.acp/backoff-ms (:backoff-base-ms 1000, :backoff-max-ms 30000)
  before the next; a process that stayed up a minute starts the count again.
  ON-UP (fn [client]) runs when one is up."
  [run-base {:keys [backoff-base-ms backoff-max-ms on-up] :as opts}]
  ;; Not :or: a caller passes on options that may be nil, and :or keeps a nil,
  ;; which ended this thread, and with it every restart, at the first wait.
  (let [backoff-base-ms (or backoff-base-ms 1000)
        backoff-max-ms (or backoff-max-ms 30000)
        sup {:current (atom nil) :stop (promise) :status (atom {:starts 0 :error nil})}
        body (fn []
               (loop [gen 0 attempt 0]
                 (when-not (realized? (:stop sup))
                   (let [t0 (System/currentTimeMillis)
                         c (try (start! (assoc opts :run-id (str run-base ":" gen)))
                                (catch Exception e
                                  (swap! (:status sup) assoc :error (ex-message e))
                                  (log! "start failed:" (ex-message e))
                                  nil))]
                     (when c
                       (reset! (:current sup) c)
                       (swap! (:status sup) #(-> % (update :starts inc) (assoc :error nil :pid (:pid c))))
                       (when on-up (try (on-up c) (catch Exception e (log! "on-up failed:" (ex-message e)))))
                       ;; Block until the process ends or the supervisor stops.
                       (loop [] (when-not (or (deref (:exited c) 250 nil) (realized? (:stop sup))) (recur)))
                       (when (realized? (:stop sup)) (stop! c))
                       (reset! (:current sup) nil))
                     (let [attempt (if (and c (> (- (System/currentTimeMillis) t0) 60000)) 0 attempt)]
                       (deref (:stop sup) (acp/backoff-ms attempt backoff-base-ms backoff-max-ms) nil)
                       (recur (inc gen) (inc attempt)))))))]
    (assoc sup :thread (daemon-thread "utkik-agy-acp" body))))

(defn stop-supervisor! [sup]
  (when sup
    (deliver (:stop sup) true)
    (stop! @(:current sup))
    (.join ^Thread (:thread sup) 5000))
  nil)
