(ns agy-view.acp
  "Persistent Agent Client Protocol (ACP) stdio JSON-RPC 2.0 client for `agy acp`.

  Manages a single `agy acp --process-per-session` subprocess, multiplexes
  requests/responses, accumulates `session/update` notifications into per-session
  view state, tracks interactive `session/request_permission` prompts from the
  agent, and broadcasts live events to registered listeners (SSE clients)."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io BufferedReader BufferedWriter]))

(def ^:private default-cmd ["agy" "acp" "--process-per-session"])
(def ^:private rpc-timeout-ms 45000)

;; --- Pure session state reducer ---

(defn empty-session
  [session-id cwd]
  {:sessionId session-id
   :cwd cwd
   :title nil
   :items []
   :plan []
   :models nil
   :modes nil
   :configOptions []
   :availableCommands []
   :running false
   :stopReason nil
   :usage nil
   :loaded false})

(defn- content-text [c]
  (cond
    (string? c) c
    (map? c) (case (:type c)
               "text" (or (:text c) "")
               "content" (content-text (:content c))
               "resource" (or (get-in c [:resource :text]) (get-in c [:resource :uri]) "")
               "image" "[image]"
               "audio" "[audio]"
               (or (:text c) ""))
    (sequential? c) (str/join "\n" (keep content-text c))
    :else ""))

(defn- content-item [c]
  (cond
    (map? c)
    (case (:type c)
      "text" {:type "text" :text (or (:text c) "")}
      "image" {:type "image" :mimeType (:mimeType c) :data (:data c)}
      {:type (or (:type c) "text") :text (content-text c)})
    (string? c) {:type "text" :text c}
    :else nil))

(defn- append-chunk
  "Append a streaming text/media chunk to the last item in ITEMS if it has the
  same :kind (and matching :messageId when present), else start a new item."
  [items kind update]
  (let [msg-id (:messageId update)
        chunk (content-item (:content update))
        text (if (= "text" (:type chunk)) (:text chunk) nil)
        last-item (peek items)
        mergeable? (and last-item
                        (= kind (:kind last-item))
                        (= msg-id (:messageId last-item))
                        (some? text))]
    (if mergeable?
      (conj (pop items) (clojure.core/update last-item :text str text))
      (conj items (cond-> {:id (str kind "-" (count items))
                           :kind kind
                           :text (or text "")}
                    msg-id (assoc :messageId msg-id)
                    (and chunk (not= "text" (:type chunk))) (assoc :attachments [chunk]))))))

(defn- extract-tool-output [content raw-output]
  (let [from-content (when (seq content) (content-text content))
        from-raw (cond
                   (string? raw-output) raw-output
                   (map? raw-output) (or (:output raw-output)
                                         (:stdout raw-output)
                                         (json/generate-string raw-output {:pretty true}))
                   :else nil)]
    (cond
      (and (not (str/blank? from-content)) from-content) from-content
      (and (not (str/blank? from-raw)) from-raw) from-raw
      :else nil)))

(defn- upsert-tool-call
  [items update]
  (let [tc-id (or (:toolCallId update) (str "tc-" (count items)))
        idx (first (keep-indexed (fn [i it]
                                   (when (and (= "tool" (:kind it))
                                              (= tc-id (:toolCallId it)))
                                     i))
                                 items))
        raw-in (or (:rawInput update) (:args update))
        output (extract-tool-output (:content update) (:rawOutput update))
        title (or (:title update)
                  (when (map? raw-in) (or (:toolSummary raw-in) (:CommandLine raw-in) (:Path raw-in)))
                  (:kind update)
                  "Tool call")]
    (if (some? idx)
      (clojure.core/update items idx
                           (fn [prev]
                             (cond-> prev
                               (:title update) (assoc :title (:title update))
                               (:kind update) (assoc :toolKind (:kind update))
                               (:status update) (assoc :status (:status update))
                               raw-in (assoc :input raw-in)
                               output (assoc :output output)
                               (:locations update) (assoc :locations (:locations update)))))
      (conj items
            (cond-> {:id (str "tool-" tc-id)
                     :kind "tool"
                     :toolCallId tc-id
                     :title title
                     :toolKind (or (:kind update) "other")
                     :status (or (:status update) "in_progress")}
              raw-in (assoc :input raw-in)
              output (assoc :output output)
              (:locations update) (assoc :locations (:locations update)))))))

(defn apply-update
  "Pure reducer applying an ACP `session/update` payload to a session state map."
  [session update]
  (let [kind (:sessionUpdate update)]
    (case kind
      "user_message_chunk"
      (clojure.core/update session :items append-chunk "user" update)

      "agent_thought_chunk"
      (clojure.core/update session :items append-chunk "thought" update)

      "agent_message_chunk"
      (clojure.core/update session :items append-chunk "agent" update)

      ("tool_call" "tool_call_update")
      (clojure.core/update session :items upsert-tool-call update)

      "plan"
      (assoc session :plan (vec (or (:entries update) [])))

      "current_mode_update"
      (let [mode-id (or (:currentModeId update) (:modeId update))]
        (-> session
            (assoc-in [:modes :currentModeId] mode-id)
            (clojure.core/update :configOptions
                                 (fn [opts]
                                   (mapv (fn [o]
                                           (if (= "mode" (:id o))
                                             (assoc o :currentValue mode-id)
                                             o))
                                         (or opts []))))))

      "config_option_update"
      (assoc session :configOptions (vec (or (:configOptions update) [])))

      "available_commands_update"
      (assoc session :availableCommands (vec (or (:availableCommands update) [])))

      "session_info_update"
      (cond-> session
        (:title update) (assoc :title (:title update))
        (:updatedAt update) (assoc :updatedAt (:updatedAt update)))

      ;; Unknown/future update types are preserved harmlessly
      session)))

;; --- ACP Client runtime ---

(defn create-client
  "Create a new ACP client state atom (does not start the subprocess until `ensure-started!`).
  Options:
    :cmd - vector of command args (default [\"agy\" \"acp\" \"--process-per-session\"])
    :env - optional extra env map for subprocess
    :timeout-ms - RPC timeout in ms (default 45000)"
  ([] (create-client {}))
  ([opts]
   (atom {:cmd (or (:cmd opts) default-cmd)
          :env (:env opts)
          :timeout-ms (or (:timeout-ms opts) rpc-timeout-ms)
          :proc nil
          :writer nil
          :next-id 0
          :pending {}          ;; rpc-id -> promise
          :permissions {}      ;; perm-id -> {:id :rpcId :sessionId :toolCall :options :createdAt}
          :sessions {}         ;; sessionId -> session-state
          :listeners {}        ;; listener-id -> (fn [event])
          :agent-info nil
          :capabilities nil
          :connected false
          :stderr-tail []
          :lock (Object.)})))

(defn subscribe!
  "Register a callback `(fn [event])` for all ACP bridge events. Returns listener-id."
  [client f]
  (let [id (str (random-uuid))]
    (swap! client assoc-in [:listeners id] f)
    id))

(defn unsubscribe!
  [client id]
  (swap! client update :listeners dissoc id))

(defn- broadcast!
  [client event]
  (doseq [[_ f] (:listeners @client)]
    (try
      (f event)
      (catch Throwable _))))

(defn- write-rpc!
  [client msg]
  (let [^BufferedWriter w (:writer @client)]
    (when-not w
      (throw (ex-info "ACP process is not running" {:type :not-connected})))
    (locking w
      (.write w (str (json/generate-string (assoc msg :jsonrpc "2.0")) "\n"))
      (.flush w))))

(defn- handle-incoming!
  [client msg]
  (let [id (:id msg)
        method (:method msg)]
    (cond
      ;; Server -> Client JSON-RPC Request (has both id and method)
      (and (some? id) (some? method))
      (case method
        "session/request_permission"
        (let [params (:params msg)
              perm-id (str (random-uuid))
              perm {:id perm-id
                    :rpcId id
                    :sessionId (:sessionId params)
                    :toolCall (:toolCall params)
                    :options (vec (or (:options params) []))
                    :createdAt (str (java.time.Instant/now))}]
          (swap! client assoc-in [:permissions perm-id] perm)
          (broadcast! client {:type "permission_request"
                              :sessionId (:sessionId params)
                              :permission (dissoc perm :rpcId)}))

        ;; Unsupported server->client method: reply immediately with -32601
        (try
          (write-rpc! client {:id id :error {:code -32601 :message (str "Method not supported: " method)}})
          (catch Throwable _)))

      ;; Response to our Client -> Server request
      (some? id)
      (when-let [p (get-in @client [:pending id])]
        (swap! client update :pending dissoc id)
        (deliver p msg))

      ;; Notification (method, no id)
      (= "session/update" method)
      (let [sid (get-in msg [:params :sessionId])
            upd (get-in msg [:params :update])]
        (when (and sid upd)
          (swap! client update-in [:sessions sid]
                 (fn [s] (apply-update (or s (empty-session sid "")) upd)))
          (broadcast! client {:type "session_update"
                              :sessionId sid
                              :update upd})))

      :else nil)))

(defn- fail-all-pending!
  [client reason]
  (let [old-pending (:pending @client)
        old-perms (:permissions @client)]
    (swap! client assoc
           :proc nil :writer nil :connected false
           :pending {} :permissions {})
    (doseq [[_ p] old-pending]
      (deliver p {:error {:code -32000 :message reason}}))
    (doseq [[perm-id perm] old-perms]
      (broadcast! client {:type "permission_resolved"
                          :sessionId (:sessionId perm)
                          :permissionId perm-id
                          :cancelled true}))
    (broadcast! client {:type "disconnected" :reason reason})))

(defn- request-raw!
  [client method params timeout-ms]
  (let [id (get (swap! client update :next-id inc) :next-id)
        p (promise)]
    (swap! client assoc-in [:pending id] p)
    (try
      (write-rpc! client {:id id :method method :params params})
      (catch Throwable e
        (swap! client update :pending dissoc id)
        (throw e)))
    (let [resp (deref p timeout-ms ::timeout)]
      (cond
        (= resp ::timeout)
        (do (swap! client update :pending dissoc id)
            (throw (ex-info (str "ACP timeout waiting for " method) {:method method :timeout-ms timeout-ms})))

        (:error resp)
        (throw (ex-info (or (get-in resp [:error :message]) (str "ACP error in " method))
                        {:method method :error (:error resp)}))

        :else (:result resp)))))

(defn ensure-started!
  "Start and initialize the `agy acp` subprocess if not already connected."
  [client]
  (when-not (:connected @client)
    (locking (:lock @client)
      (when-not (:connected @client)
        (let [{:keys [cmd env timeout-ms]} @client
              proc-opts (cond-> {:err :pipe}
                          env (assoc :extra-env env))
              proc (p/process cmd proc-opts)
              writer (io/writer (:in proc))
              ^BufferedReader reader (io/reader (:out proc))
              ^BufferedReader err-reader (io/reader (:err proc))]
          (swap! client assoc :proc proc :writer writer :stderr-tail [])
          ;; Drain stderr into bounded ring buffer
          (future
            (try
              (loop []
                (when-let [line (.readLine err-reader)]
                  (swap! client update :stderr-tail
                         (fn [v] (let [v (conj v line)] (if (> (count v) 40) (subvec v 1) v))))
                  (recur)))
              (catch Throwable _)))
          ;; Read stdout NDJSON frames
          (future
            (try
              (loop []
                (when-let [line (.readLine reader)]
                  (when-not (str/blank? line)
                    (when-let [msg (try (json/parse-string line true) (catch Throwable _ nil))]
                      (handle-incoming! client msg)))
                  (recur)))
              (catch Throwable _)
              (finally
                (fail-all-pending! client "ACP process exited"))))
          ;; Handshake
          (let [res (request-raw! client "initialize"
                                  {:protocolVersion 1
                                   :clientCapabilities {:fs {:readTextFile false :writeTextFile false}
                                                        :terminal false}
                                   :clientInfo {:name "agy-view" :version "0.1.0"}}
                                  timeout-ms)]
            (swap! client assoc
                   :connected true
                   :agent-info (:agentInfo res)
                   :capabilities (:agentCapabilities res))
            (broadcast! client {:type "connected" :agentInfo (:agentInfo res)})))))))

(defn stop!
  [client]
  (when-let [proc (:proc @client)]
    (try (.close ^BufferedWriter (:writer @client)) (catch Throwable _))
    (try (p/destroy-tree proc) (catch Throwable _))
    (fail-all-pending! client "Stopped")))

(defn request!
  ([client method params]
   (request! client method params (:timeout-ms @client)))
  ([client method params timeout-ms]
   (ensure-started! client)
   (request-raw! client method params timeout-ms)))

(defn notify!
  [client method params]
  (ensure-started! client)
  (write-rpc! client {:method method :params params}))

;; --- High-level ACP operations ---

(defn status
  [client]
  (let [{:keys [connected agent-info permissions sessions]} @client]
    {:connected (boolean connected)
     :agentInfo agent-info
     :pendingPermissions (mapv #(dissoc % :rpcId) (vals permissions))
     :runningSessions (vec (for [[sid s] sessions :when (:running s)] sid))}))

(defn list-sessions
  [client]
  (let [res (request! client "session/list" {})
        state @client
        perms-by-sid (group-by :sessionId (vals (:permissions state)))
        sessions (or (:sessions res) [])]
    (mapv (fn [s]
            (let [sid (:sessionId s)
                  mem (get-in state [:sessions sid])]
              (assoc s
                     :running (boolean (:running mem))
                     :pendingPermissions (count (get perms-by-sid sid)))))
          sessions)))

(defn- apply-session-meta
  [session res]
  (cond-> (assoc session :loaded true)
    (:models res) (assoc :models (:models res))
    (:modes res) (assoc :modes (:modes res))
    (:configOptions res) (assoc :configOptions (vec (:configOptions res)))))

(defn load-session!
  "Load a session via ACP `session/load` (replaying transcript into state).
  Uses cached state when already loaded unless `force?` is true."
  ([client session-id cwd]
   (load-session! client session-id cwd false))
  ([client session-id cwd force?]
   (let [existing (get-in @client [:sessions session-id])]
     (if (and existing (:loaded existing) (not force?))
       (assoc existing
              :pendingPermissions
              (mapv #(dissoc % :rpcId)
                    (filter #(= session-id (:sessionId %)) (vals (:permissions @client)))))
       (do
         (swap! client assoc-in [:sessions session-id]
                (assoc (empty-session session-id (or cwd (:cwd existing) (System/getProperty "user.home")))
                       :title (:title existing)
                       :running (boolean (:running existing))))
         (let [eff-cwd (or cwd (:cwd existing) (System/getProperty "user.home"))
               res (request! client "session/load"
                             {:sessionId session-id
                              :cwd eff-cwd
                              :mcpServers []}
                             60000)]
           (swap! client update-in [:sessions session-id]
                  (fn [s] (apply-session-meta (or s (empty-session session-id eff-cwd)) res)))
           (let [s (get-in @client [:sessions session-id])]
             (assoc s
                    :pendingPermissions
                    (mapv #(dissoc % :rpcId)
                          (filter #(= session-id (:sessionId %)) (vals (:permissions @client))))))))))))

(defn new-session!
  [client cwd]
  (let [eff-cwd (if (str/blank? cwd) (System/getProperty "user.home") cwd)
        res (request! client "session/new" {:cwd eff-cwd :mcpServers []})
        sid (:sessionId res)
        sess (apply-session-meta (empty-session sid eff-cwd) res)]
    (swap! client assoc-in [:sessions sid] sess)
    (broadcast! client {:type "session_created" :sessionId sid :cwd eff-cwd})
    (assoc sess :pendingPermissions [])))

(defn fork-session!
  [client session-id cwd]
  (let [eff-cwd (if (str/blank? cwd) (System/getProperty "user.home") cwd)
        res (request! client "session/fork" {:sessionId session-id :cwd eff-cwd :mcpServers []})
        new-sid (:sessionId res)
        sess (apply-session-meta (empty-session new-sid eff-cwd) res)]
    (swap! client assoc-in [:sessions new-sid] sess)
    (broadcast! client {:type "session_created" :sessionId new-sid :cwd eff-cwd})
    (assoc sess :pendingPermissions [])))

(defn set-config!
  [client session-id config-id value]
  (let [res (cond
              (= config-id "mode")
              (try
                (request! client "session/set_config_option"
                          {:sessionId session-id :configId config-id :value value})
                (catch Throwable _
                  (request! client "session/set_mode"
                            {:sessionId session-id :modeId value})))

              :else
              (request! client "session/set_config_option"
                        {:sessionId session-id :configId config-id :value value}))]
    (when (:configOptions res)
      (swap! client assoc-in [:sessions session-id :configOptions] (vec (:configOptions res))))
    (when (= config-id "mode")
      (swap! client assoc-in [:sessions session-id :modes :currentModeId] value))
    (let [s (get-in @client [:sessions session-id])]
      (broadcast! client {:type "session_config"
                          :sessionId session-id
                          :configOptions (:configOptions s)
                          :modes (:modes s)})
      {:configOptions (:configOptions s) :modes (:modes s)})))

(defn prompt-async!
  "Submit a prompt to SESSION-ID asynchronously. Returns immediately; progress
  arrives via `session_update`, `permission_request`, and `turn_finished` events."
  [client session-id text images]
  (let [blocks (cond-> []
                 (not (str/blank? text)) (conj {:type "text" :text text})
                 (seq images) (into (for [{:keys [mimeType data]} images
                                          :when (and mimeType data)]
                                      {:type "image" :mimeType mimeType :data data})))]
    (when (empty? blocks)
      (throw (ex-info "Prompt cannot be empty" {:status 400})))
    (when (get-in @client [:sessions session-id :running])
      (throw (ex-info "Session already has a running turn" {:status 409})))
    ;; Record user message immediately so the UI feels instant
    (let [user-item {:id (str "user-" (System/currentTimeMillis))
                     :kind "user"
                     :text (or text "")
                     :attachments (vec (for [{:keys [mimeType data]} images
                                             :when (and mimeType data)]
                                         {:type "image" :mimeType mimeType :data data}))}]
      (swap! client update-in [:sessions session-id]
             (fn [s]
               (-> (or s (empty-session session-id (System/getProperty "user.home")))
                   (assoc :running true :stopReason nil)
                   (update :items conj user-item))))
      (broadcast! client {:type "turn_started" :sessionId session-id :item user-item}))
    (future
      (try
        ;; Long timeout for agent turns (30 minutes)
        (let [res (request! client "session/prompt"
                            {:sessionId session-id :prompt blocks}
                            (* 30 60 1000))]
          (swap! client update-in [:sessions session-id]
                 assoc :running false :stopReason (:stopReason res) :usage (:usage res))
          (broadcast! client {:type "turn_finished"
                              :sessionId session-id
                              :stopReason (:stopReason res)
                              :usage (:usage res)}))
        (catch Throwable e
          (swap! client update-in [:sessions session-id]
                 assoc :running false :stopReason "error")
          (broadcast! client {:type "turn_error"
                              :sessionId session-id
                              :error (or (ex-message e) (str e))}))))
    {:accepted true :sessionId session-id}))

(defn cancel!
  [client session-id]
  (notify! client "session/cancel" {:sessionId session-id})
  {:cancelled true :sessionId session-id})

(defn resolve-permission!
  "Respond to a pending `session/request_permission` by PERM-ID."
  [client perm-id {:keys [optionId cancelled]}]
  (let [perm (get-in @client [:permissions perm-id])]
    (when-not perm
      (throw (ex-info "Permission request not found or already resolved" {:status 404})))
    (let [outcome (if (or cancelled (str/blank? optionId))
                    {:outcome "cancelled"}
                    {:outcome "selected" :optionId optionId})]
      (swap! client update :permissions dissoc perm-id)
      (write-rpc! client {:id (:rpcId perm)
                          :result {:outcome outcome}})
      (broadcast! client {:type "permission_resolved"
                          :sessionId (:sessionId perm)
                          :permissionId perm-id
                          :optionId optionId
                          :cancelled (boolean (or cancelled (str/blank? optionId)))})
      {:resolved true :permissionId perm-id :outcome outcome})))
