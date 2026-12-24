(ns varv.repl
  "A conversation's bb REPL process, driven over nREPL."
  (:require [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [bencode.core :as b]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def ^:private bootstrap
  "Serve nREPL until the varv process that started this REPL dies, then kill what the REPL started and exit, so a
  crashed, killed or timed-out parent, such as a test run, leaves no orphan behind. The parent holds a connection to
  the lifeline the REPL opens to it, and the kernel closes that when the parent dies, even by SIGKILL: the read below
  ends then, so nothing polls the parent (T467). Every 30 s it looks anyway, in case the lifeline failed."
  "(require '[babashka.nrepl.server :as srv])
(def parent (.get (.parent (java.lang.ProcessHandle/current))))
(def life (some-> (System/getenv \"VARV_LIFELINE_PORT\") parse-long
                  (#(try (doto (java.net.Socket. \"127.0.0.1\" (int %)) (.setSoTimeout 30000)) (catch Exception _ nil)))))
(spit (System/getenv \"VARV_PORT_FILE\")
      (.getLocalPort (:socket (srv/start-server! {:host \"127.0.0.1\" :port 0 :quiet true}))))
(loop [life life]
  (let [r (if life
            (try (.read (.getInputStream life)) (catch java.net.SocketTimeoutException _ :timeout) (catch java.io.IOException _ :broken))
            (do (Thread/sleep 30000) :timeout))]
    (cond (= r -1) nil
          (.isAlive parent) (recur (when-not (= r :broken) life)))))
(run! #(.destroyForcibly %) (iterator-seq (.iterator (.descendants (java.lang.ProcessHandle/current)))))
(System/exit 0)")

(defn- decode [v]
  (cond (bytes? v) (String. ^bytes v "UTF-8")
        (sequential? v) (mapv decode v)
        (map? v) (update-vals v decode)
        :else v))

(defn- wait-for-port [port-file proc]
  (loop [tries 500]
    (let [port (some-> (when (fs/exists? port-file) (slurp port-file)) str/trim parse-long)]
      (cond port port
            (or (zero? tries) (not (p/alive? proc)))
            (throw (ex-info "The REPL process did not start; see repl.log" {:port-file port-file}))
            :else (do (Thread/sleep 10) (recur (dec tries)))))))

(def ^:private quickack
  "Linux's TCP_QUICKACK, or nil where the platform lacks it. The nREPL server leaves Nagle's algorithm on, so its
  second reply to a request waits for our ACK, which Linux delays by 40 ms unless quick ACKs are on. The kernel turns
  them back off, so the read loop sets them again after each message."
  (some #(when (= "TCP_QUICKACK" (str %)) %) (.supportedOptions (java.net.Socket.))))

(defn- ack-quickly! [^java.net.Socket sock]
  (when quickack
    (try (.setOption sock quickack true) (catch Exception _ nil))))

(defn- read-loop [{:keys [in sock queues closed]}]
  (try
    (loop []
      (let [m (decode (b/read-bencode in))]
        (ack-quickly! sock)
        (some-> (get @queues (get m "id")) (.put m))
        (recur)))
    (catch Exception _
      (reset! closed true)
      (doseq [q (vals @queues)] (.put ^LinkedBlockingQueue q {::closed true})))))

(defn- request!
  "Send MSG and collect replies until done, or until DEADLINE-MS passes. EXTENDED-UNTIL, when given, returns an
  epoch-ms instant the deadline may move to, or nil."
  [{:keys [out queues closed]} msg deadline-ms & [extended-until]]
  (let [id (str (random-uuid))
        q (LinkedBlockingQueue.)
        start-end (+ (System/currentTimeMillis) deadline-ms)
        end #(max start-end (or (some-> extended-until (apply [])) 0))]
    (swap! queues assoc id q)
    (try
      (if @closed
        {:died true :messages []}
        (do (locking out (b/write-bencode out (assoc msg "id" id)) (.flush out))
            (loop [acc []]
              (let [m (.poll q (max 0 (min 1000 (- (end) (System/currentTimeMillis)))) TimeUnit/MILLISECONDS)]
                (cond (and (nil? m) (< (System/currentTimeMillis) (end))) (recur acc)
                      (nil? m) {:timeout true :messages acc}
                      (::closed m) {:died true :messages acc}
                      (some #{"done"} (get m "status")) {:messages (conj acc m)}
                      :else (recur (conj acc m)))))))
      (catch java.io.IOException _ {:died true :messages []})
      (finally (swap! queues dissoc id)))))

(defn- clone! [conn]
  (let [{:keys [messages]} (request! conn {"op" "clone"} 5000)]
    (or (some #(get % "new-session") messages)
        (throw (ex-info "nREPL clone failed" {:messages messages})))))

(defn quiet-log
  "LINES of the REPL's stderr as repl.log keeps them. babashka's nREPL server
  reports a connection that does not speak nREPL, such as a local HTTP probe
  (`Wrong first byte: 71` is the G of GET), as an ERROR line and a stack
  trace. The connection just closes and the server goes on, so the report
  becomes one line."
  [lines]
  (let [anchor? #(str/includes? % "nREPL message must be a map")]
    (letfn [(step [lines dropping?]
              (lazy-seq
               (when-let [[line & more] (seq lines)]
                 (cond (anchor? line)
                       (cons "nREPL: closed a connection that did not speak nREPL, such as an HTTP request"
                             (step more true))
                       (and (str/ends-with? line "ERROR: nil") (some anchor? (take 4 more)))
                       (step more dropping?)
                       (and dropping? (re-find #"^(\s+at |\s+\.\.\. |Wrong first byte)" line))
                       (step more true)
                       :else (cons line (step more false))))))]
      (step lines false))))

(defn- log-stderr!
  "Copy PROC's stderr into LOG through quiet-log, on a daemon thread."
  [proc log]
  (doto (Thread. #(try (with-open [r (io/reader (:err proc))
                                   w (io/writer log :append true)]
                         (doseq [line (quiet-log (line-seq r))]
                           (.write w (str line "\n"))
                           (.flush w)))
                       (catch java.io.IOException _ nil)))
    (.setDaemon true)
    (.start)))

(defn repl-env
  "The REPL's environment: BASE with ENV, the port file and, given LIFE-PORT, the lifeline's port."
  ([base env port-file] (repl-env base env port-file nil))
  ([base env port-file life-port]
   (cond-> (merge base env {"VARV_PORT_FILE" port-file})
     life-port (assoc "VARV_LIFELINE_PORT" (str life-port)))))

(defn start!
  "Start a REPL process in CWD that logs to DIR/repl.log, its heap capped at HEAP
  such as \"512m\"."
  [{:keys [dir cwd env heap]}]
  (fs/create-dirs dir)
  (let [port-file (conversation/file dir :repl-port)
        log (fs/file (conversation/file dir :repl-log))
        _ (fs/delete-if-exists port-file)
        config (System/getProperty "babashka.config")
        ;; The REPL connects to it before it writes its port: the lifeline (see bootstrap).
        lifeline (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))
        ;; Nothing writes the REPL's stdin, and an open pipe there would hang any child that reads it.
        proc (apply p/process {:dir cwd :env (repl-env (sysenv/getenv) env port-file (.getLocalPort lifeline))
                               :in (fs/file "/dev/null")
                               :out :append :out-file log}
                    (concat ["bb"] (when heap [(str "-Xmx" heap)]) (when config ["--config" config]) ["-e" bootstrap]))
        _ (log-stderr! proc log)
        port (try (wait-for-port port-file proc) (catch Exception e (.close lifeline) (throw e)))
        sock (doto (java.net.Socket. "127.0.0.1" (int port)) (.setTcpNoDelay true) ack-quickly!)
        ;; Held, never written: the REPL exits when it closes, as this process dies.
        life (try (.setSoTimeout lifeline 1000) (.accept lifeline)
                  (catch Exception _ nil)
                  (finally (.close lifeline)))
        conn {:proc proc :port port :sock sock :life life
              :in (java.io.PushbackInputStream. (.getInputStream sock))
              :out (.getOutputStream sock)
              :queues (atom {}) :closed (atom false)}]
    (future (read-loop conn))
    (assoc conn :user (clone! conn) :control (clone! conn))))

(defn kill-tree!
  "SIGKILL PROC, a babashka.process or java.lang.Process, and every descendant. SIGTERM is not enough: a flatpak
  app's bwrap outlives it, while SIGKILL lets bwrap's die-with-parent take the whole sandbox down."
  [proc]
  (let [handle (.toHandle ^java.lang.Process (if (map? proc) (:proc proc) proc))
        tree (cons handle (iterator-seq (.iterator (.descendants handle))))]
    (run! #(.destroyForcibly ^java.lang.ProcessHandle %) tree)
    proc))

(defn kill! [{:keys [proc sock life]}]
  (kill-tree! proc)
  (.close ^java.net.Socket sock)
  (some-> ^java.net.Socket life .close)
  (deref proc 5000 nil))

(defn- collect [{:keys [messages] :as r}]
  (assoc (select-keys r [:timeout :died])
         :out (apply str (keep #(get % "out") messages))
         :err (apply str (keep #(get % "err") messages))
         :value (last (keep #(get % "value") messages))
         :ns (last (keep #(get % "ns") messages))
         :error? (boolean (some #(get % "ex") messages))))

(defn eval!
  "Evaluate CODE in the conversation's session. Returns {:out :err :value :error?},
  plus :timeout or :died when no complete reply arrived. EXTENDED-UNTIL is as for request!."
  [conn code deadline-ms & [extended-until]]
  (collect (request! conn {"op" "eval" "code" code "session" (:user conn)} deadline-ms extended-until)))

(def defaults
  {:system "You work inside a persistent babashka REPL through the clojure tool. Definitions persist until the REPL process restarts."
   :tool-description "Evaluate Clojure in the persistent babashka REPL. Returns printed output and the last value."
   :effort "medium"
   :deadline-ms 120000
   :max-output-chars 8000
   :rollover-at-tokens 140000
   ;; When idle past :cold-wake-minutes with at least :cold-wake-tokens in context,
   ;; start a continuation instead of rewriting a cold 1-hour prompt cache at 2x.
   :cold-wake-minutes 55
   :cold-wake-tokens 60000
   ;; Read when the REPL (re)starts, so a change applies from the next restart.
   :repl-heap "256m"
   ;; Keep Claude Code alive across the 1-hour prompt cache window (aligned with
   ;; :cold-wake-minutes) so idle waits on job-yield! do not restart mid-TTL.
   :claude-idle-ms 3300000})

(def ^:private checks
  {:system [string? "a string"]
   :tool-description [string? "a string"]
   :effort [#{"none" "minimal" "low" "medium" "high" "xhigh" "max"} "one of none, minimal, low, medium, high, xhigh or max"]
   :max-tokens [pos-int? "a positive integer"]
   :deadline-ms [pos-int? "a positive integer"]
   :max-output-chars [pos-int? "a positive integer"]
   :rollover-at-tokens [pos-int? "a positive integer"]
   :cold-wake-minutes [pos-int? "a positive integer"]
   :cold-wake-tokens [pos-int? "a positive integer"]
   :repl-heap [#(and (string? %) (re-matches #"\d+[kmg]" %)) "a heap size such as \"512m\""]
   :claude-idle-ms [pos-int? "a positive integer"]})

(defn- validate [m]
  (if-not (map? m)
    {:manifest defaults :explicit #{} :problems [(str "varv.env/manifest must be a map, got " (pr-str m))]}
    (reduce-kv (fn [acc k [ok? desc]]
                 (let [v (get m k ::absent)]
                   (cond (= v ::absent) acc
                         (ok? v) (-> acc (assoc-in [:manifest k] v) (update :explicit conj k))
                         :else (update acc :problems conj (str k " must be " desc ", got " (pr-str v))))))
               {:manifest defaults :explicit #{} :problems []}
               checks)))

(defn call
  "Evaluate CODE in the control session, which leaves the model's *1 and *ns*
  alone. Returns {:value data} or {:error description}."
  [conn code deadline-ms]
  (let [r (collect (request! conn {"op" "eval" "session" (:control conn) "code" code} deadline-ms))]
    (cond (:timeout r) {:error (str "took longer than " deadline-ms " ms")}
          (:died r) {:error "the REPL process exited"}
          (:error? r) {:error (str/trim (:err r))}
          :else (try {:value (edn/read-string (:value r))}
                     (catch Exception _ {:error (str "returned unreadable data: " (:value r))})))))

(defn announce-deadline!
  "Tell the REPL when the evaluation about to start dies, so its helpers can return first. Best effort: an env
  without varv.env/eval-deadline just runs without the budget."
  [conn deadline-ms]
  (call conn (str "(some-> (resolve 'varv.env/eval-deadline) deref (reset! "
                  (+ (System/currentTimeMillis) deadline-ms) "))")
        5000))

(defn manifest
  "Read varv.env/manifest, a map or a function returning one, merged onto defaults."
  [conn]
  (let [{:keys [value error]} (call conn "(when-let [v (resolve 'varv.env/manifest)] (let [m @v] (if (fn? m) (m) m)))" 10000)]
    (cond error {:manifest defaults :explicit #{} :problems [(str "varv.env/manifest " error)]}
          (nil? value) {:manifest defaults :explicit #{} :problems []}
          :else (validate value))))
