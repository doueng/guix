#!/usr/bin/env snabb
;; Minimal real-boundary ACP stdio server for integration tests.
;; Speaks ACP JSON-RPC 2.0 over stdin/stdout including server->client
;; `session/request_permission` requests and `session/cancel` notifications.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def out-lock (Object.))
(defn send! [msg]
  (locking out-lock
    (println (json/generate-string (assoc msg :jsonrpc "2.0")))
    (flush)))

(def pending-server-reqs (atom {}))
(def next-srv-id (atom 1000))
(def active-cancels (atom {}))

(def sample-config
  [{:id "model" :name "Model" :category "model" :type "select"
    :currentValue "gemini-4-neon"
    :options [{:value "gemini-4-neon" :name "Gemini Neon"}
              {:value "gemini-helium" :name "Gemini Helium"}]}
   {:id "mode" :name "Mode" :category "mode" :type "select"
    :currentValue "default"
    :options [{:value "default" :name "Default"}
              {:value "auto" :name "Auto"}]}])

(def sessions (atom {"s-1" {:sessionId "s-1" :cwd "/tmp/proj" :title "Existing session"
                            :updatedAt "2027-01-01T12:00:00Z" :config sample-config}}))

(defn ask-client! [method params]
  (let [id (swap! next-srv-id inc)
        p (promise)]
    (swap! pending-server-reqs assoc id p)
    (send! {:id id :method method :params params})
    (deref p 10000 nil)))

(defn emit-update! [sid upd]
  (send! {:method "session/update" :params {:sessionId sid :update upd}}))

(defn handle-request! [{:keys [id method params]}]
  (case method
    "initialize"
    (send! {:id id
            :result {:protocolVersion 1
                     :agentInfo {:name "Fake ACP" :version "0.0.1-test"}
                     :agentCapabilities {:loadSession true
                                         :sessionCapabilities {:list {} :load {} :fork {} :resume {}}}}})

    "session/list"
    (send! {:id id :result {:sessions (mapv #(dissoc % :config) (vals @sessions))}})

    "session/load"
    (let [sid (:sessionId params)]
      (emit-update! sid {:sessionUpdate "user_message_chunk"
                         :content {:type "text" :text "Check status"}})
      (emit-update! sid {:sessionUpdate "agent_thought_chunk"
                         :messageId "m1"
                         :content {:type "text" :text "Checking repo"}})
      (emit-update! sid {:sessionUpdate "tool_call"
                         :toolCallId "tc-1"
                         :title "Run status"
                         :kind "execute"
                         :status "in_progress"
                         :rawInput {:CommandLine "jj status"}})
      (emit-update! sid {:sessionUpdate "tool_call_update"
                         :toolCallId "tc-1"
                         :status "completed"
                         :content [{:type "content" :content {:type "text" :text "Working copy clean"}}]})
      (emit-update! sid {:sessionUpdate "plan"
                         :entries [{:content "Inspect repo" :status "completed"}]})
      (emit-update! sid {:sessionUpdate "agent_message_chunk"
                         :messageId "m2"
                         :content {:type "text" :text "Everything is clean."}})
      (send! {:id id :result {:sessionId sid
                              :configOptions (get-in @sessions [sid :config] sample-config)
                              :modes {:currentModeId "default"
                                      :availableModes [{:id "default" :name "Default"}
                                                       {:id "auto" :name "Auto"}]}}}))

    "session/new"
    (let [sid (str "s-" (inc (count @sessions)))
          cwd (or (:cwd params) "/tmp")]
      (swap! sessions assoc sid {:sessionId sid :cwd cwd :title "New session"
                                 :updatedAt "2027-01-01T12:05:00Z" :config sample-config})
      (send! {:id id :result {:sessionId sid
                              :configOptions sample-config
                              :modes {:currentModeId "default"
                                      :availableModes [{:id "default" :name "Default"}]}}}))

    "session/set_config_option"
    (let [{:keys [sessionId configId value]} params
          updated (mapv #(if (= configId (:id %)) (assoc % :currentValue value) %)
                        (get-in @sessions [sessionId :config] sample-config))]
      (swap! sessions assoc-in [sessionId :config] updated)
      (emit-update! sessionId {:sessionUpdate "config_option_update" :configOptions updated})
      (send! {:id id :result {:configOptions updated}}))

    "session/prompt"
    (future
      (let [sid (:sessionId params)
            text (str/join " " (keep :text (:prompt params)))]
        (cond
          (str/includes? text "NEED_PERM")
          (do
            (emit-update! sid {:sessionUpdate "tool_call"
                               :toolCallId "tc-perm"
                               :title "Delete temp file"
                               :kind "execute"
                               :status "pending"
                               :rawInput {:CommandLine "rm /tmp/foo"}})
            (let [reply (ask-client! "session/request_permission"
                                     {:sessionId sid
                                      :toolCall {:toolCallId "tc-perm"
                                                 :title "Delete temp file"
                                                 :kind "execute"
                                                 :rawInput {:CommandLine "rm /tmp/foo"}}
                                      :options [{:optionId "allow_once" :name "Allow once" :kind "allow_once"}
                                                {:optionId "reject_once" :name "Reject" :kind "reject_once"}]})
                  outcome (get-in reply [:result :outcome])]
              (emit-update! sid {:sessionUpdate "tool_call_update"
                                 :toolCallId "tc-perm"
                                 :status (if (= "allow_once" (:optionId outcome)) "completed" "failed")
                                 :content [{:type "content"
                                            :content {:type "text" :text (str "outcome=" (:optionId outcome))}}]})
              (emit-update! sid {:sessionUpdate "agent_message_chunk"
                                 :messageId "m-perm"
                                 :content {:type "text" :text (str "Permission result: " (:optionId outcome))}})
              (send! {:id id :result {:stopReason "end_turn"}})))

          (str/includes? text "SLOW")
          (let [c (promise)]
            (swap! active-cancels assoc sid c)
            (let [res (deref c 5000 :done)]
              (swap! active-cancels dissoc sid)
              (send! {:id id :result {:stopReason (if (= res :cancelled) "cancelled" "end_turn")}})))

          :else
          (do
            (emit-update! sid {:sessionUpdate "agent_message_chunk"
                               :messageId "m-ok"
                               :content {:type "text" :text (str "Echo: " text)}})
            (send! {:id id :result {:stopReason "end_turn"}})))))

    (send! {:id id :error {:code -32601 :message (str "Unknown method: " method)}})))

(let [r (io/reader *in*)]
  (loop []
    (when-let [line (.readLine r)]
      (when-not (str/blank? line)
        (let [msg (json/parse-string line true)]
          (cond
            (and (some? (:id msg)) (nil? (:method msg)))
            (when-let [p (get @pending-server-reqs (:id msg))]
              (swap! pending-server-reqs dissoc (:id msg))
              (deliver p msg))

            (= "session/cancel" (:method msg))
            (when-let [c (get @active-cancels (get-in msg [:params :sessionId]))]
              (deliver c :cancelled))

            (some? (:method msg))
            (handle-request! msg))))
      (recur))))
