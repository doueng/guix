(ns spejare.session
  "The person's line to a running `do` or `guide`. The process that runs the
  loop listens on a private Unix socket for as long as it runs, and
  `spejare steer`, `pause`, `resume`, `abort` and `status` talk to it. The
  socket steers a session the person started; it cannot start one, or change
  what the session may do."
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

(def ^:private resume-wait-ms 300000)
(def ^:private answer-wait-ms 120000)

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
  "Says TEXT through `tala`, scrubbed, without waiting. Nothing happens when
  tala is not there."
  [secrets text]
  (let [clean (some-> text (redact/scrub secrets) (str/replace #"^[\s-]+" "") str/trim not-empty)]
    (when clean
      (future
        (try
          (process/sh ["tala" clean])
          (catch Exception _ nil))))))

(defn make-state
  []
  (atom {:active nil
         :steering []
         :cancelled false
         :pause-requested false
         :resume-promise nil
         :answer-promise nil
         :events []
         :last-result nil}))

(defn- resolve-promise! [st k val]
  (let [[old _] (swap-vals! st assoc k nil)]
    (when-let [p (get old k)]
      (deliver p val))))

(defn- said
  [{:keys [text cursor]}]
  (if (and (= 2 (count cursor)) (every? integer? cursor))
    (str text " [pointing at " (first cursor) "," (second cursor) "]")
    text))

(defn hooks
  "What a loop asks of the session state ST: whether the person paused it or
  called it off, what they said meanwhile, and the waits for them to resume
  or to answer."
  [st]
  {:cancelled? #(true? (:cancelled @st))
   :paused? #(true? (:pause-requested @st))
   :has-steering? #(boolean (seq (:steering @st)))
   :drain-steering! (fn []
                      (let [[old _] (swap-vals! st assoc :steering [])]
                        (mapv said (:steering old))))
   :on-event! (fn [ev]
                (swap! st (fn [s]
                            (cond-> (update s :events #(vec (take-last 64 (conj % ev))))
                              (= :paused (:event ev)) (assoc-in [:active :state] :paused)
                              (= :resumed (:event ev)) (assoc-in [:active :state] :running)
                              (= :ask (:event ev)) (assoc-in [:active :state] :asking)))))
   :wait-resume! (fn [& [why]]
                   (let [p (promise)
                         now (swap! st assoc :resume-promise p)]
                     (cond
                       (:cancelled now) {:op :abort :reason :user-abort}
                       (and (= :pause-requested why) (not (:pause-requested now))) {:op :resume}
                       :else (deref p resume-wait-ms {:op :abort :reason :pause-timeout}))))
   :wait-answer! (fn [_]
                   (let [p (promise)
                         now (swap! st assoc :answer-promise p)]
                     (if (:cancelled now)
                       {:cancelled true}
                       (deref p answer-wait-ms {:cancelled true}))))})

(defn handle-command!
  "One command of the person's, REQ, against the session state ST. Answers a
  map with :ok."
  [st req]
  (let [op (:op req)
        active? (some? (:active @st))]
    (cond
      (= :status op)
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

      (not (#{:steer :pause :resume :abort} op))
      {:ok false :error :unknown-op :op op}

      (not active?)
      {:ok false :error :no-active-session}

      (or (= :abort op) (and (= :steer op) (hush? (:text req))))
      (do
        (swap! st assoc :cancelled true :pause-requested false)
        (resolve-promise! st :resume-promise {:op :abort :reason (if (= :abort op) :user-abort :hush)})
        (resolve-promise! st :answer-promise {:cancelled true})
        (if (= :abort op)
          {:ok true :aborted true}
          {:ok true :interrupt true :reason :hush}))

      (= :steer op)
      (let [text (str/trim (str (:text req)))]
        (if (:answer-promise @st)
          (do (resolve-promise! st :answer-promise {:text text})
              {:ok true :answered true})
          (let [next (swap! st update :steering conj (cond-> {:text text}
                                                        (:cursor req) (assoc :cursor (:cursor req))))]
            {:ok true :queued (count (:steering next)) :interrupt false})))

      (= :pause op)
      (do
        (swap! st #(-> % (assoc :pause-requested true) (assoc-in [:active :state] :paused)))
        {:ok true :state :paused})

      :else
      (do
        (swap! st #(-> % (assoc :pause-requested false) (assoc-in [:active :state] :running)))
        (resolve-promise! st :resume-promise {:op :resume :note (:note req)})
        {:ok true :state :running}))))

(defn- write-line! [^SocketChannel ch ^String s]
  (let [buf (ByteBuffer/wrap (.getBytes (str s "\n") StandardCharsets/UTF_8))]
    (while (.hasRemaining buf) (.write ch buf))))

(defn serve!
  "Listens at PATH for commands against ST until :close! is called."
  [path st]
  (fs/delete-if-exists path)
  (let [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)
        running (atom true)]
    (.bind server (UnixDomainSocketAddress/of (str path)))
    (future
      (try
        (while @running
          (let [client (.accept server)]
            (future
              (try
                (with-open [ch client
                            in (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))]
                  (when-let [line (.readLine in)]
                    (let [req (try (edn/read-string line) (catch Exception _ nil))]
                      (write-line! ch (pr-str (if (map? req)
                                                (handle-command! st req)
                                                {:ok false :error :malformed-edn}))))))
                (catch Exception _ nil)))))
        (catch Exception _ nil)))
    {:close! (fn []
               (reset! running false)
               (try (.close server) (catch Exception _ nil))
               (fs/delete-if-exists path))}))

(defn run!
  "Runs one session here, (RUN-SESSION! req hooks), and listens at PATH for
  the person while it runs. Refused when another session already listens
  there. A socket that cannot be bound costs the steering, not the session."
  [path req run-session!]
  (if (wire/listening? path)
    {:status :refused :refusal :session-running
     :reason (str "another spejare session is running; `spejare abort` ends it")}
    (let [st (make-state)
          server (try (serve! path st) (catch java.io.IOException _ nil))]
      (swap! st assoc :active (assoc (select-keys req [:task :mode :goal]) :state :running))
      (try
        (let [result (run-session! req (if server (hooks st) {}))]
          (swap! st assoc :active nil :last-result result)
          result)
        (finally
          (when server ((:close! server))))))))

(defn request!
  "Sends one command, MSG, to the session that listens at PATH."
  ([path msg] (request! path msg 5000))
  ([path msg timeout-ms]
   (try
     (edn/read-string (wire/ask path (pr-str msg) timeout-ms))
     (catch java.io.IOException _
       (throw (ex-info "no spejare session is running: `spejare do` or `spejare guide` starts one"
                       {:error :unavailable}))))))

(defn active-session?
  [path]
  (and (wire/listening? path)
       (try (true? (:running (request! path {:op :status} 1000)))
            (catch Exception _ false))))
