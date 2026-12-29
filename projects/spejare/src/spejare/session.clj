(ns spejare.session
  "Persistent session daemon (`spejare-daemon`) listening on a private Unix
  domain socket for mid-flight voice/text steering, pause/resume, abort, and
  status queries."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [spejare.redact :as redact]
            [spejare.wire :as wire])
  (:import [java.io BufferedReader InputStreamReader]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]))

(def hush-phrases
  #{"stop" "quiet" "hush" "silence" "shut up" "be quiet" "never mind" "nevermind"
    "cancel" "cancel that" "stop talking" "abort"})

(defn normalize-utterance [s]
  (-> (str s)
      str/lower-case
      (str/replace #"[^\p{L}\p{N}\s'-]" " ")
      (str/replace #"\s+" " ")
      str/trim))

(defn hush?
  [text]
  (contains? hush-phrases (normalize-utterance text)))

(defn socket-path
  [env]
  (or (not-empty (get env "SPEJARE_SESSION_SOCKET"))
      (when-let [rt (not-empty (get env "XDG_RUNTIME_DIR"))]
        (str (fs/path rt "spejare-session.sock")))
      (str "/tmp/spejare-session-" (System/getProperty "user.name") ".sock")))

(defn speak-via-tala!
  "Best-effort redacted spoken reply via `tala`. Never throws if tala is absent."
  [secrets text]
  (let [clean (some-> text (redact/scrub secrets) str/trim not-empty)]
    (when clean
      (future
        (try
          (process/sh ["tala" clean])
          (catch Exception _ nil))))))

(defn make-state
  "Pure session coordinator state for one daemon instance (testable without sockets)."
  []
  (atom {:active nil
         :steering []
         :cancelled false
         :resume-promise nil
         :answer-promise nil
         :events []
         :last-result nil}))

(defn- resolve-promise! [st k val]
  (when-let [p (get @st k)]
    (deliver p val)
    (swap! st assoc k nil)))

(defn handle-command!
  "Processes one EDN control command against session state atom ST and optional
  RUN-SESSION! callback (fn [req hooks]). Returns EDN reply map."
  [st req & [run-session!]]
  (let [op (:op req)]
    (case op
      :status
      (let [{:keys [active steering cancelled events last-result]} @st]
        {:ok true
         :running (boolean active)
         :task (:task active)
         :mode (:mode active)
         :goal (:goal active)
         :state (if active (:state active) :idle)
         :queued-steering (count steering)
         :cancelled cancelled
         :recent-events (vec (take-last 10 events))
         :last-result last-result})

      :steer
      (let [text (str/trim (str (:text req)))
            is-hush (hush? text)]
        (cond
          (not (:active @st))
          {:ok false :error :no-active-session}

          is-hush
          (do
            (swap! st assoc :cancelled true)
            (resolve-promise! st :resume-promise {:op :abort :reason :hush})
            (resolve-promise! st :answer-promise {:cancelled true})
            {:ok true :interrupt true :reason :hush})

          (:answer-promise @st)
          (do
            (resolve-promise! st :answer-promise {:text text})
            {:ok true :answered true})

          :else
          (let [next (swap! st update :steering conj
                            (cond-> {:text text}
                              (:cursor req) (assoc :cursor (:cursor req))))]
            {:ok true :queued (count (:steering next)) :interrupt false})))

      :pause
      (if-not (:active @st)
        {:ok false :error :no-active-session}
        (do
          (swap! st assoc-in [:active :state] :paused)
          {:ok true :state :paused}))

      :resume
      (if-not (:active @st)
        {:ok false :error :no-active-session}
        (do
          (swap! st assoc-in [:active :state] :running)
          (resolve-promise! st :resume-promise {:op :resume :note (:note req)})
          {:ok true :state :running}))

      :abort
      (if-not (:active @st)
        {:ok false :error :no-active-session}
        (do
          (swap! st assoc :cancelled true)
          (resolve-promise! st :resume-promise {:op :abort :reason :user-abort})
          (resolve-promise! st :answer-promise {:cancelled true})
          {:ok true :aborted true}))

      :start
      (cond
        (:active @st)
        {:ok false :error :session-already-running :task (get-in @st [:active :task])}

        (not run-session!)
        {:ok false :error :no-runner}

        :else
        (let [task (or (:task req) (subs (str (random-uuid)) 0 8))
              hooks {:cancelled? #(true? (:cancelled @st))
                     :has-steering? #(boolean (seq (:steering @st)))
                     :drain-steering! (fn []
                                        (let [items (:steering @st)]
                                          (swap! st assoc :steering [])
                                          (mapv :text items)))
                     :on-event! (fn [ev]
                                  (swap! st (fn [s]
                                              (cond-> (update s :events #(vec (take-last 64 (conj % ev))))
                                                (= :paused (:event ev)) (assoc-in [:active :state] :paused)
                                                (= :resumed (:event ev)) (assoc-in [:active :state] :running)
                                                (= :ask (:event ev)) (assoc-in [:active :state] :asking)))))
                     :wait-resume! (fn []
                                     (let [p (promise)]
                                       (swap! st assoc :resume-promise p)
                                       (deref p 300000 {:op :abort :reason :pause-timeout})))
                     :wait-answer! (fn [_]
                                     (let [p (promise)]
                                       (swap! st assoc :answer-promise p)
                                       (deref p 120000 {:cancelled true})))}]
          (swap! st assoc
                 :active {:task task :mode (:mode req) :goal (:goal req) :state :running}
                 :steering []
                 :cancelled false
                 :events []
                 :last-result nil)
          (future
            (let [res (try (run-session! (assoc req :task task) hooks)
                           (catch Exception e {:status :failed :reason (ex-message e)}))]
              (swap! st assoc :active nil :last-result res :resume-promise nil :answer-promise nil)))
          {:ok true :task task :state :running}))

      {:ok false :error :unknown-op :op op})))

(defn- write-line! [^SocketChannel ch ^String s]
  (let [buf (ByteBuffer/wrap (.getBytes (str s "\n") StandardCharsets/UTF_8))]
    (while (.hasRemaining buf) (.write ch buf))))

(defn serve!
  "Starts the Unix domain socket server at PATH. Returns a map with :close! and
  :state (blocks only when :block? is true)."
  [path run-session! & [{:keys [block?] :or {block? true}}]]
  (let [st (make-state)
        running (atom true)]
    (fs/delete-if-exists path)
    (let [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
      (.bind server (UnixDomainSocketAddress/of (str path)))
      (let [accept-loop
            (fn []
              (try
                (while @running
                  (let [client (.accept server)]
                    (future
                      (try
                        (with-open [ch client
                                    in (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))]
                          (when-let [line (.readLine in)]
                            (let [req (try (edn/read-string line) (catch Exception _ nil))
                                  reply (if (map? req)
                                          (handle-command! st req run-session!)
                                          {:ok false :error :malformed-edn})]
                              (write-line! ch (pr-str reply)))))
                        (catch Exception _ nil)))))
                (catch Exception _ nil)
                (finally
                  (try (.close server) (catch Exception _ nil))
                  (fs/delete-if-exists path))))]
        (if block?
          (do (accept-loop) {:state st})
          (let [f (future (accept-loop))]
            {:state st
             :future f
             :close! (fn []
                       (reset! running false)
                       (try (.close server) (catch Exception _ nil))
                       (fs/delete-if-exists path))}))))))

(defn request!
  "Sends one EDN command map to a running spejare-daemon at PATH."
  ([path msg] (request! path msg 5000))
  ([path msg timeout-ms]
   (edn/read-string (wire/ask path (pr-str msg) timeout-ms))))

(defn active-session?
  [path]
  (and (wire/listening? path)
       (try (true? (:running (request! path {:op :status} 1000)))
            (catch Exception _ false))))
