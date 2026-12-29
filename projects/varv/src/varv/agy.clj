(ns varv.agy
  "Google Antigravity (`agy`) as a ToS-compliant varv Worker engine over its
  official Agent Client Protocol (`agy acp --stdio`).

  Runs the unmodified Antigravity CLI runtime with its own built-in tools and
  authentication, and attaches varv's loopback HTTP MCP server as a supported
  additive extension (plus `_meta.systemPrompt.append` for workflow context)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as server]
            [varv.conversation :as conversation]
            [varv.inbox :as inbox]
            [varv.session :as session]
            [varv.sysenv :as sysenv]
            [varv.transcript :as transcript])
  (:import [java.util.concurrent LinkedBlockingQueue]))

(def ^:private max-image-bytes
  (* 3750 1024))

(defn- image-block
  [path]
  (let [f (fs/file path)]
    (when (and (fs/regular-file? f) (<= (fs/size f) max-image-bytes))
      (let [bytes (fs/read-all-bytes f)
            head (map #(bit-and % 0xff) (take 4 bytes))
            media (cond (= head [0x89 0x50 0x4e 0x47]) "image/png"
                        (= (take 3 head) [0xff 0xd8 0xff]) "image/jpeg")
            data (when media (.encodeToString (java.util.Base64/getEncoder) bytes))]
        (when media
          {:type "image" :data data :mimeType media})))))

(defn prompt-blocks
  "TEXT as an ACP prompt block vector: text plus any valid local PNG/JPEG image
  blocks named in TEXT."
  [text]
  (let [images (keep image-block (inbox/image-paths text))]
    (into [{:type "text" :text (str text)}] images)))

(defn- mcp-content
  [text]
  (let [images (keep image-block (inbox/image-paths text))]
    (into [{:type "text" :text (str text)}] images)))

(defn- mcp-reply
  [s {:keys [id method params]}]
  (let [result (fn [r] {:jsonrpc "2.0" :id id :result r})]
    (case method
      "initialize" (result {:protocolVersion (or (:protocolVersion params) "2024-11-05")
                            :capabilities {:tools {}}
                            :serverInfo {:name "varv" :version "1"}})
      "tools/list" (result {:tools [{:name "clojure"
                                     :description (or (get-in @s [:manifest :tool-description])
                                                      "Evaluate Clojure in the varv session REPL.")
                                     :inputSchema session/tool-input-schema}]})
      "tools/call" (let [{:keys [arguments _meta]} params
                         call-id (or (:callId _meta) (str (random-uuid)))
                         text (try (session/run-code! s call-id (:code arguments))
                                   (catch Exception e (str "varv: " (ex-message e))))]
                     (result {:content (mcp-content text) :isError false}))
      "ping" (result {})
      {:jsonrpc "2.0" :id id :error {:code -32601 :message (str "Method not found: " method)}})))

(defn- serve-mcp
  [s token]
  (let [path (str "/mcp/" token)
        handler (fn [req]
                  (cond (not= path (:uri req)) {:status 404}
                        (not= :post (:request-method req)) {:status 405}
                        :else
                        (let [body (some-> (:body req) slurp)
                              msg (when-not (str/blank? body) (json/parse-string body true))]
                          (if (nil? (:id msg))
                            {:status 202}
                            (server/as-channel
                             req
                             {:on-open (fn [ch]
                                         (future
                                           (server/send! ch {:status 200
                                                             :headers {"Content-Type" "application/json"}
                                                             :body (json/generate-string (mcp-reply s msg))})))})))))
        srv (server/run-server handler {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    {:server srv :url (str "http://127.0.0.1:" (server/server-port srv) path)}))

(defn- send-rpc! [^java.io.Writer w msg]
  (locking w
    (.write w (str (json/generate-string (assoc msg :jsonrpc "2.0")) "\n"))
    (.flush w)))

(defn- session-file [s] (conversation/file (:dir @s) :agy-session))
(defn- seen-file [s] (conversation/file (:dir @s) :agy-seen))

(defn- seen [s]
  (let [f (seen-file s)]
    (when (fs/exists? f) (parse-long (str/trim (slurp f))))))

(defn- history
  [messages]
  (str/join "\n\n"
            (for [{:keys [role content tool_calls]} messages]
              (str role ": " content
                   (str/join (for [c tool_calls] (str "\n[clojure] " (get-in c [:function :arguments]))))))))

(defn- await-response!
  [^LinkedBlockingQueue queue req-id on-update]
  (loop []
    (let [ev (.take queue)]
      (cond
        (= ::exit (:type ev))
        {:exit true :unparsed (:unparsed ev)}

        (= req-id (:id ev))
        ev

        (= "session/update" (:method ev))
        (do (when on-update (on-update (get-in ev [:params :update])))
            (recur))

        :else
        (recur)))))

(defn- exited!
  [s unparsed]
  (let [log (fs/file (conversation/file (:dir @s) :agy-log))
        code (:exit (deref (get-in @s [:agy :proc]) 5000 nil))
        stderr (when (fs/exists? log)
                 (->> (str/split-lines (slurp log)) (remove str/blank?) last))]
    (session/stop-engine! s)
    (ex-info (str "agy acp exited with code " (if (some? code) code "unknown")
                  (when-let [why (or stderr (last unparsed))] (str ": " why))
                  "; see " log)
             {:exit code})))

(defn- rpc-error-msg [err]
  (or (:message err) (pr-str err)))

(defn- rpc-call!
  [s w queue req-id method params & [on-update]]
  (send-rpc! w {:id req-id :method method :params params})
  (let [resp (await-response! queue req-id on-update)]
    (cond
      (:exit resp) (throw (exited! s (:unparsed resp)))
      (:error resp) (throw (ex-info (str "agy acp " method ": " (rpc-error-msg (:error resp)))
                                    {:method method :error (:error resp)}))
      :else (:result resp))))

(def ^:dynamic *agy-cmd*
  "Optional override for the `agy` binary path (used by real-boundary ACP tests)."
  nil)

(def ^:dynamic *extra-env*
  "Optional extra environment variables passed to the `agy acp` child process."
  nil)

(defn- start-agy!
  [s system]
  (let [{:keys [dir cwd engine bridge]} @s
        resume-id (let [f (session-file s)]
                    (when (fs/exists? f) (not-empty (str/trim (slurp f)))))
        bin (or *agy-cmd* (sysenv/getenv "VARV_AGY") "agy")
        log-path (conversation/file dir :agy-log)
        proc (p/process (cond-> {:dir cwd :err :append :err-file (fs/file log-path)}
                          (seq *extra-env*) (assoc :extra-env *extra-env*))
                        bin "acp" "--stdio" "--dangerously-skip-permissions")
        w (io/writer (:in proc))
        queue (LinkedBlockingQueue.)
        next-id (atom 0)
        id! #(swap! next-id inc)]
    (future
      (let [unparsed (atom [])]
        (try
          (doseq [line (line-seq (io/reader (:out proc)))]
            (when-not (str/blank? line)
              (.put queue (try (json/parse-string line true)
                               (catch Exception _
                                 (swap! unparsed #(vec (take-last 20 (conj % line))))
                                 {:type ::unparsed :line line})))))
          (catch Exception _ nil)
          (finally (.put queue {:type ::exit :unparsed @unparsed})))))
    (swap! s assoc :agy {:proc proc :queue queue :in w :next-id next-id :system system :fresh (nil? resume-id)})
    (try
      (rpc-call! s w queue (id!) "initialize"
                 {:protocolVersion 1
                  :clientInfo {:name "varv" :version "0.1"}
                  :clientCapabilities {}})
      (let [mcps (if-let [u (:url bridge)]
                   [{:name "varv" :type "http" :url u :headers []}]
                   [])
            meta-sp (when-not (str/blank? (str system))
                      {:_meta {:systemPrompt {:append system}}})
            sid (or (when resume-id
                      (try
                        (let [r (rpc-call! s w queue (id!) "session/resume"
                                           (merge {:sessionId resume-id :cwd cwd :mcpServers mcps} meta-sp))]
                          (or (:sessionId r) resume-id))
                        (catch Exception _
                          (swap! s assoc-in [:agy :fresh] true)
                          nil)))
                    (let [r (rpc-call! s w queue (id!) "session/new"
                                       (merge {:cwd cwd :mcpServers mcps} meta-sp))]
                      (:sessionId r)))]
        (when-not sid
          (throw (ex-info "agy acp returned no sessionId" {})))
        (spit (session-file s) sid)
        (when-let [m (not-empty (str (:model engine)))]
          (rpc-call! s w queue (id!) "session/set_model" {:sessionId sid :modelId m}))
        (swap! s assoc-in [:agy :session-id] sid))
      (catch Throwable e
        (session/stop-engine! s)
        (throw e)))))

(defmethod session/stop-engine! :agy [s]
  (when-let [proc (get-in @s [:agy :proc])]
    (try (p/destroy-tree proc) (catch Throwable _)))
  (when-let [srv (get-in @s [:bridge :server])]
    (try (server/server-stop! srv) (catch Throwable _)))
  (swap! s dissoc :agy :bridge))

(defn- ensure-agy!
  [s system]
  (let [{:keys [proc] :as a} (:agy @s)]
    (when (and a (or (not (p/alive? proc)) (not= system (:system a))))
      (session/stop-engine! s)))
  (when-not (:bridge @s)
    (swap! s assoc :bridge (serve-mcp s (str (random-uuid)))))
  (when-not (:agy @s)
    (start-agy! s system)))

(defn- stop-when-idle!
  [s]
  (let [gen (:turn-gen @s)
        ms (or (get-in @s [:manifest :agy-idle-ms])
               (get-in @s [:manifest :claude-idle-ms]))]
    (when (pos-int? ms)
      (future
        (Thread/sleep (long ms))
        (locking s
          (when (and (= gen (:turn-gen @s)) (:agy @s))
            (session/stop-engine! s)))))))

(defn- acp-usage [u size]
  (when (or u size)
    (cond-> {:input (or (:inputTokens u) 0)
             :cached (or (:cachedReadTokens u) 0)
             :written (or (:cachedWriteTokens u) 0)
             :output (or (:outputTokens u) 0)
             :thinking (or (:thoughtTokens u) 0)
             :cost 0.0}
      size (assoc :size size))))

(def ^:dynamic *progress-interval-ms*
  "Minimum interval between throttled :note! progress heartbeats from an agy ACP
  turn to the varv super controller (only when VARV_SUPER_TOKEN is set)."
  30000)

(def ^:dynamic *on-progress-note*
  "Optional override (fn [text]) for progress heartbeats (used by ACP tests)."
  nil)

(defn- progress-label
  [upd calls]
  (let [raw (or (:title upd)
                (some-> (:kind upd) name)
                (get-in upd [:content :text]))
        clean (some-> raw str (str/replace #"\s+" " ") str/trim not-empty)
        clipped (when clean
                  (if (> (count clean) 90) (str (subs clean 0 89) "…") clean))]
    (if clipped
      (str "agy (" calls " calls): " clipped)
      (str "agy: working (" calls " tool calls)"))))

(defn- maybe-report-progress!
  [last-note-ms text]
  (when (and (or *on-progress-note* (not-empty (sysenv/getenv "VARV_SUPER_TOKEN")))
             (not (str/blank? text)))
    (let [now (System/currentTimeMillis)
          prev @last-note-ms]
      (when (and (>= (- now prev) (long *progress-interval-ms*))
                 (compare-and-set! last-note-ms prev now))
        (if-let [f *on-progress-note*]
          (try (f text) (catch Throwable _ nil))
          (future
            (try
              (when-let [call! (requiring-resolve 'varv.super.client/call!)]
                (call! {:command :note! :args {:text text}}))
              (catch Throwable _ nil))))))))

(defmethod session/turn! :agy [s]
  (let [system (session/system-prompt! s)
        prior (pop (:messages @s))
        _ (locking s
            (swap! s update :turn-gen (fnil inc 0))
            (ensure-agy! s system))
        {:keys [in queue next-id session-id fresh]} (:agy @s)
        missed (when-not fresh
                 (subvec prior (min (count prior) (or (seen s) (count prior)))))
        raw-text (:content (peek (:messages @s)))
        text (cond (and fresh (some #(= "assistant" (:role %)) prior))
                   (str "[varv] Earlier in this conversation, before you joined it:\n\n"
                        (history prior) "\n\n" raw-text)
                   (seq missed)
                   (str "[varv] Messages in this conversation since you last took part:\n\n"
                        (history missed) "\n\n" raw-text)
                   :else raw-text)
        req-id (swap! next-id inc)
        req-start (System/currentTimeMillis)
        acc (StringBuilder.)
        ctx-size (atom nil)
        tool-calls (atom 0)
        last-note-ms (atom 0)]
    (swap! s assoc-in [:agy :fresh] false)
    (swap! s assoc :cancel #(try (send-rpc! in {:method "session/cancel" :params {:sessionId session-id}})
                                 (catch Throwable _)))
    (try
      (let [res (rpc-call!
                 s in queue req-id "session/prompt"
                 {:sessionId session-id :prompt (prompt-blocks text)}
                 (fn [{:keys [sessionUpdate content size] :as upd}]
                   (case sessionUpdate
                     "agent_message_chunk"
                     (when-let [t (and (= "text" (:type content)) (not-empty (:text content)))]
                       (.append acc t)
                       (session/emit! s {:type :text :text t}))

                     "agent_thought_chunk"
                     (when-let [t (and (= "text" (:type content)) (not-empty (:text content)))]
                       (session/emit! s {:type :thought :text t}))

                     "tool_call"
                     (let [n (swap! tool-calls inc)]
                       (maybe-report-progress! last-note-ms (progress-label upd n)))

                     "usage_update"
                     (when (number? size) (reset! ctx-size size))

                     nil)))
            reply (str acc)
            usage (acp-usage (:usage res) @ctx-size)
            stop-reason (:stopReason res)]
        (when (seq reply)
          (let [msg {:role "assistant" :content reply}]
            (swap! s update :messages conj msg)
            (transcript/append! (:dir @s) msg)))
        (when usage
          (session/add-usage! s usage)
          (session/trace-run! s "llm" req-start
                              (cond-> {:usage usage :tool-calls @tool-calls}
                                (or (:interrupted @s) (= "cancelled" stop-reason)) (assoc :status "interrupted")
                                (= "max_tokens" stop-reason) (assoc :truncated true))))
        (when (= "cancelled" stop-reason)
          (swap! s assoc :interrupted true)))
      (finally
        (swap! s assoc :cancel nil)
        (spit (seen-file s) (str (count (:messages @s))))
        (stop-when-idle! s)))))
