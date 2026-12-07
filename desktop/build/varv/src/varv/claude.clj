(ns varv.claude
  "Claude Code as the agent loop. It runs on the user's Claude subscription and
  calls the session's clojure tool over MCP, which this process serves over
  loopback HTTP."
  (:require [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [varv.inbox :as inbox]
            [varv.session :as session]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as server])
  (:import [java.util.concurrent LinkedBlockingQueue]))

(def ^:private tool-name "mcp__varv__clojure")

(def ^:private max-image-bytes
  "The largest picture sent to the model: the API takes 5 MB of base64."
  (* 3750 1024))

(defn- image-block
  "An image content block for the PNG or JPEG at PATH, or nil when it is gone,
  too large or not a picture."
  [path mcp?]
  (let [f (fs/file path)]
    (when (and (fs/regular-file? f) (<= (fs/size f) max-image-bytes))
      (let [bytes (fs/read-all-bytes f)
            head (map #(bit-and % 0xff) (take 4 bytes))
            media (cond (= head [0x89 0x50 0x4e 0x47]) "image/png"
                        (= (take 3 head) [0xff 0xd8 0xff]) "image/jpeg")
            data (when media (.encodeToString (java.util.Base64/getEncoder) bytes))]
        (when media
          (if mcp?
            {:type "image" :data data :mimeType media}
            {:type "image" :source {:type "base64" :media_type media :data data}}))))))

(defn content
  "TEXT as message content: the text alone, or with the pictures its image
  lines name attached after it, so the model sees them. MCP? gives a tool
  result's blocks, else a user message's."
  ([text] (content text false))
  ([text mcp?]
   (let [images (keep #(image-block % mcp?) (inbox/image-paths text))]
     (cond (seq images) (into [{:type "text" :text text}] images)
           mcp? [{:type "text" :text text}]
           :else text))))

(defn- mcp-reply
  "The JSON-RPC response to MCP request MSG for session S."
  [s {:keys [id method params]}]
  (let [result (fn [r] {:jsonrpc "2.0" :id id :result r})]
    (case method
      "initialize" (result {:protocolVersion (:protocolVersion params) :capabilities {:tools {}}
                            :serverInfo {:name "varv" :version "1"}})
      "tools/list" (result {:tools [{:name "clojure" :description (get-in @s [:manifest :tool-description])
                                     :inputSchema session/tool-input-schema}]})
      "tools/call" (let [{:keys [arguments _meta]} params
                         text (try (session/run-code! s (get _meta :claudecode/toolUseId (str (random-uuid))) (:code arguments))
                                   (catch Exception e (str "varv: " (ex-message e))))]
                     (result {:content (content text true) :isError false}))
      "ping" (result {})
      {:jsonrpc "2.0" :id id :error {:code -32601 :message (str "Method not found: " method)}})))

(defn- serve-mcp
  "Serve MCP for session S over loopback HTTP at /mcp/TOKEN, the streamable
  HTTP transport answered with plain JSON. A call is held open until its
  evaluation ends, which a job-wait can make 30 minutes."
  [s token]
  (let [path (str "/mcp/" token)
        handler (fn [req]
                  (cond (not= path (:uri req)) {:status 404}
                        (not= :post (:request-method req)) {:status 405}
                        :else
                        (let [msg (json/parse-string (some-> (:body req) slurp) true)]
                          (if (nil? (:id msg))
                            {:status 202}
                            (server/as-channel req {:on-open (fn [ch]
                                                               (future
                                                                 (server/send! ch {:status 200 :headers {"Content-Type" "application/json"}
                                                                                   :body (json/generate-string (mcp-reply s msg))})))})))))
        srv (server/run-server handler {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    {:server srv :url (str "http://127.0.0.1:" (server/server-port srv) path)}))

(defn- send-line! [^java.io.Writer w msg]
  (locking w
    (.write w (str (json/generate-string msg) "\n"))
    (.flush w)))

(defn- session-file [s] (conversation/file (:dir @s) :claude-session))

(defn- seen-file
  "How many transcript messages the Claude Code session has seen. A resumed
  session that has seen fewer gets the rest as history, such as the turns
  another model took after a /model switch."
  [s]
  (conversation/file (:dir @s) :claude-seen))

(defn- seen [s]
  (let [f (seen-file s)]
    (when (fs/exists? f) (parse-long (str/trim (slurp f))))))

(defn- cost-file
  "The last cumulative total_cost_usd reported for this Claude Code session, so
  restarting claude after an idle stop does not add the whole session's cost
  again on the resumed turn."
  [s]
  (conversation/file (:dir @s) :claude-cost))

(defn- recorded-cost [s]
  (let [f (cost-file s)]
    (when (fs/exists? f)
      (try (Double/parseDouble (str/trim (slurp f))) (catch Exception _ 0.0)))))

(defn- fable? [model]
  (boolean (and model (str/includes? (str model) "fable"))))

(defn- history
  "The transcript so far as text, for a Claude Code session that never saw it."
  [messages]
  (str/join "\n\n"
            (for [{:keys [role content tool_calls]} messages]
              (str role ": " content
                   (str/join (for [c tool_calls] (str "\n[clojure] " (get-in c [:function :arguments]))))))))

(defn- start-claude! [s system effort]
  (let [{:keys [dir cwd engine bridge]} @s
        resume (let [f (session-file s)] (when (fs/exists? f) (str/trim (slurp f))))
        mcp {:mcpServers {:varv {:type "http" :url (:url bridge)}}}
        proc (apply p/process
                    {:dir cwd :err :append :err-file (fs/file (conversation/file dir :claude-log))
                     :extra-env {"DISABLE_AUTOUPDATER" "1" "DISABLE_AUTO_COMPACT" "1"
                                 ;; job-wait may hold one tool call for 10 min past the 120 s deadline.
                                 "MCP_TOOL_TIMEOUT" "1800000"
                                 ;; Claude Code also aborts a call silent for 300 s, which a long job-wait is.
                                 "CLAUDE_CODE_MCP_TOOL_IDLE_TIMEOUT" "1800000"}}
                    (or (sysenv/getenv "VARV_CLAUDE") "claude")
                    "-p" "--input-format" "stream-json" "--output-format" "stream-json"
                    "--verbose" "--include-partial-messages"
                    "--tools" "" "--strict-mcp-config" "--mcp-config" (json/generate-string mcp)
                    "--allowedTools" tool-name "--setting-sources" ""
                    ;; Otherwise a resume keeps the recorded system prompt and drops a changed one.
                    ;; Fable 5.2 enforces prefix checks on every account, so keep its snapshot on.
                    "--system-prompt-snapshot" (if (fable? (:model engine)) "on" "off")
                    "--system-prompt" system "--model" (:model engine)
                    (concat (when effort ["--effort" effort])
                            (when resume ["--resume" resume])))
        queue (LinkedBlockingQueue.)]
    (future
      (let [unparsed (atom [])]
        (try
          (doseq [line (line-seq (io/reader (:out proc)))]
            (.put queue (try (json/parse-string line true)
                             (catch Exception _
                               (swap! unparsed #(vec (take-last 20 (conj % line))))
                               {:type "unparsed" :line line}))))
          (catch Exception _ nil)
          (finally (.put queue {:type ::exit :unparsed @unparsed})))))
    (swap! s assoc :claude {:proc proc :queue queue :in (io/writer (:in proc)) :system system :effort effort
                            :fresh (nil? resume) :cost (if resume (or (recorded-cost s) 0.0) 0.0)})))

(defmethod session/stop-engine! :claude [s]
  (when-let [proc (get-in @s [:claude :proc])]
    (p/destroy-tree proc))
  (when-let [srv (get-in @s [:bridge :server])]
    (server/server-stop! srv))
  (swap! s dissoc :claude :bridge))

(defn- ensure-claude!
  "A running Claude Code for SYSTEM and EFFORT. Changing either restarts it on
  the same session, which also starts its prompt cache over."
  [s system effort]
  (let [{:keys [proc] :as c} (:claude @s)]
    (when (and c (or (not (p/alive? proc)) (not= [system effort] [(:system c) (:effort c)])))
      (session/stop-engine! s)))
  (when-not (:bridge @s)
    (swap! s assoc :bridge (serve-mcp s (str (random-uuid)))))
  (when-not (:claude @s)
    (start-claude! s system effort)))

(defn- stop-when-idle!
  "Stop Claude Code once session S has had no turn for its manifest's
  :claude-idle-ms; the next turn resumes it. An idle session then holds no
  claude, and the prompt cache has gone cold by then anyway."
  [s]
  (let [gen (:turn-gen @s)
        ms (get-in @s [:manifest :claude-idle-ms])]
    (some-> (:idle-stop @s) future-cancel)
    (when ms
      (swap! s assoc :idle-stop
             (future (Thread/sleep (long ms))
                     (locking s
                       (when (and (= gen (:turn-gen @s)) (:claude @s))
                         (session/stop-engine! s))))))))

(defn- request-usage
  "A Messages API usage object as varv's usage record."
  [{:keys [input_tokens cache_read_input_tokens cache_creation_input_tokens output_tokens output_tokens_details]}]
  {:input (+ (or input_tokens 0) (or cache_read_input_tokens 0) (or cache_creation_input_tokens 0))
   :cached (or cache_read_input_tokens 0)
   :written (or cache_creation_input_tokens 0)
   :output (or output_tokens 0)
   :thinking (or (:thinking_tokens output_tokens_details) 0)})

(defn- record-assistant! [s content]
  (let [text (str/join (keep #(when (= "text" (:type %)) (:text %)) content))
        calls (for [{:keys [type id name input]} content :when (= "tool_use" type)]
                {:id id :type "function"
                 :function {:name (if (= tool-name name) "clojure" name) :arguments (json/generate-string input)}})]
    (when (or (seq text) (seq calls))
      (session/record! s (cond-> {:role "assistant" :content text} (seq calls) (assoc :tool_calls (vec calls)))))))

(defn- record-tool-results! [s content]
  (doseq [{:keys [type tool_use_id] :as block} content :when (= "tool_result" type)]
    (session/record! s {:role "tool" :tool_call_id tool_use_id
                        :content (let [c (:content block)]
                                   (if (string? c) c (str/join (keep :text c))))})))

(defn- exited!
  "Record why Claude Code's process ended in claude.log, stop the engine, and return the error for the user.
  Claude Code often says nothing on stderr, so its exit code and stray stdout are the only trace."
  [s unparsed]
  (let [log (fs/file (conversation/file (:dir @s) :claude-log))
        code (:exit (deref (get-in @s [:claude :proc]) 5000 nil))
        stderr (when (fs/exists? log) (->> (fs/read-all-lines log) (remove str/blank?)
                                             (remove #(str/starts-with? % "claude exited with code ")) last))]
    (spit log (str (str/join (map #(str % "\n") unparsed))
                   "claude exited with code " (if (some? code) code "unknown") " at " (java.time.Instant/now) "\n")
          :append true)
    (session/stop-engine! s)
    (ex-info (str "Claude Code exited with code " (if (some? code) code "unknown")
                  (when-let [why (or stderr (last unparsed))] (str ": " why))
                  "; see " log)
             {:exit code})))

(defn- calls-answered?
  "Whether every tool call of the latest assistant message has its result."
  [messages]
  (let [results (take-while #(= "tool" (:role %)) (rseq messages))]
    (= (count results) (count (:tool_calls (nth (rseq messages) (count results) nil))))))

(defmethod session/turn! :claude [s]
  (let [system (session/system-prompt! s)
        prior (pop (:messages @s))
        _ (locking s
            (swap! s update :turn-gen (fnil inc 0))
            (ensure-claude! s system (get-in @s [:manifest :effort])))
        {:keys [in queue fresh]} (:claude @s)
        missed (when-not fresh
                 (subvec prior (min (count prior) (or (seen s) (count prior)))))
        text (:content (peek (:messages @s)))
        text (cond (and fresh (some #(= "assistant" (:role %)) prior))
                   (str "[varv] Earlier in this conversation, before you joined it:\n\n"
                        (history prior) "\n\n" text)
                   (seq missed)
                   (str "[varv] Messages in this conversation since you last took part:\n\n"
                        (history missed) "\n\n" text)
                   :else text)]
    (swap! s assoc-in [:claude :fresh] false)
    (swap! s assoc :cancel #(send-line! in {:type "control_request" :request_id (str (random-uuid))
                                            :request {:subtype "interrupt"}}))
    (send-line! in {:type "user" :message {:role "user" :content (content text)}})
    (try
      (loop [texts 0 request-start (System/currentTimeMillis) calls 0]
        (let [{:keys [type event message] :as ev} (.take ^LinkedBlockingQueue queue)]
          (case type
            "stream_event"
            (let [{etype :type :keys [delta content_block]} event]
              (cond (and (= "content_block_delta" etype) (= "text_delta" (:type delta)) (seq (:text delta)))
                    (do (session/emit! s {:type :text :text (:text delta)}) (recur texts request-start calls))
                    (and (= "content_block_delta" etype) (= "thinking_delta" (:type delta)) (seq (:thinking delta)))
                    (do (session/emit! s {:type :thought :text (:thinking delta)}) (recur texts request-start calls))
                    (and (= "content_block_start" etype) (= "text" (:type content_block)))
                    (do (when (pos? texts) (session/emit! s {:type :text :text "\n\n"}))
                        (recur (inc texts) request-start calls))
                    (and (= "content_block_start" etype) (= "tool_use" (:type content_block)))
                    (recur texts request-start (inc calls))
                    (and (= "message_delta" etype) (:usage event))
                    (let [usage (request-usage (:usage event))]
                      (session/add-usage! s usage)
                      (session/trace-run! s "llm" request-start
                                          (cond-> {:usage usage :tool-calls calls}
                                            (:interrupted @s) (assoc :status "interrupted")
                                            (= "max_tokens" (:stop_reason delta)) (assoc :truncated true)))
                      (recur texts request-start 0))
                    :else (recur texts request-start calls)))
            "assistant" (do (record-assistant! s (:content message)) (recur texts request-start calls))
            "user" (do (record-tool-results! s (:content message))
                       (if (and (session/rollover-due? s) (calls-answered? (:messages @s)))
                         (do (session/continue-mid-turn! s) (session/turn! s))
                         (recur texts
                                (if (some #(= "tool_result" (:type %)) (:content message))
                                  (System/currentTimeMillis)
                                  request-start)
                                calls)))
            "system" (do (when (and (= "init" (:subtype ev)) (:session_id ev))
                           (spit (session-file s) (:session_id ev)))
                         (recur texts request-start calls))
            "rate_limit_event" (do (swap! s assoc :limits (get-in ev [:rate_limit_info :unifiedWindows]))
                                   (recur texts request-start calls))
            "result" (let [total (or (:total_cost_usd ev) 0)
                           ;; Claude Code's total_cost_usd is cumulative across resumes of the same
                           ;; session, except an interrupted turn can report 0.
                           prev (get-in @s [:claude :cost] 0.0)
                           cost (if (pos? total) (max 0.0 (- total prev)) 0.0)
                           next-cost (max prev total)]
                       (swap! s assoc-in [:claude :cost] next-cost)
                       (when (pos? next-cost) (spit (cost-file s) (str next-cost)))
                       (session/add-usage! s {:cost cost
                                              :size (some :contextWindow (vals (:modelUsage ev)))})
                       (when (and (:is_error ev) (not (:interrupted @s)))
                         (let [why (or (not-empty (str/join "\n" (:errors ev))) (:result ev) (:subtype ev))]
                           (if (re-find #"(?i)prompt is too long" (str why))
                             (do (session/continue-mid-turn! s) (session/turn! s))
                             (throw (ex-info (str "Claude Code: " why) {:subtype (:subtype ev)}))))))
            ::exit (throw (exited! s (:unparsed ev)))
            (recur texts request-start calls))))
      (finally
        (swap! s assoc :cancel nil)
        (spit (seen-file s) (str (count (:messages @s))))
        (stop-when-idle! s)))))
