#!/usr/bin/env snabb
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def client (java.net.http.HttpClient/newHttpClient))
(def state (atom {:mcp-url nil :session-id nil :pending nil :cancelled false}))

(defn send! [msg]
  (locking *out*
    (println (json/generate-string (assoc msg :jsonrpc "2.0")))
    (flush)))

(defn log-req! [m]
  (when-let [p (System/getenv "FAKE_AGY_LOG")]
    (spit p (str (json/generate-string m) "\n") :append true)))

(defn mcp-rpc [url id method params]
  (let [req (-> (java.net.http.HttpRequest/newBuilder (java.net.URI. url))
                (.header "Content-Type" "application/json")
                (.POST (java.net.http.HttpRequest$BodyPublishers/ofString
                        (json/generate-string {:jsonrpc "2.0" :id id :method method :params params})))
                (.build))]
    (json/parse-string (.body (.send client req (java.net.http.HttpResponse$BodyHandlers/ofString))) true)))

(try
  (doseq [line (line-seq (io/reader System/in))]
    (when-not (str/blank? line)
      (let [{:keys [id method params] :as msg} (json/parse-string line true)]
        (log-req! msg)
        (case method
          "initialize"
          (send! {:id id
                  :result {:protocolVersion 1
                           :agentInfo {:name "Fake Agy ACP" :version "1.0"}
                           :agentCapabilities {:loadSession true
                                               :promptCapabilities {:image true}
                                               :sessionCapabilities {:resume {}}
                                               :mcpCapabilities {:http true}
                                               :_meta {:antigravity {:systemPrompt {:append true}}}}}})

          ("session/new" "session/resume")
          (let [url (some #(when (= "varv" (:name %)) (:url %)) (:mcpServers params))
                sid (or (:sessionId params) "fake-agy-sid-1")]
            (swap! state assoc :mcp-url url :session-id sid)
            (when url
              (mcp-rpc url 1 "initialize" {:protocolVersion "2024-11-05"})
              (mcp-rpc url 2 "tools/list" {}))
            (send! {:id id :result {:sessionId sid}}))

          "session/set_model"
          (send! {:id id :result {}})

          "session/cancel"
          (do (swap! state assoc :cancelled true)
              (when-let [f (:pending @state)]
                (future-cancel f)))

          "session/prompt"
          (let [blocks (:prompt params)
                text (str/join "\n" (keep #(when (= "text" (:type %)) (:text %)) blocks))
                sid (:sessionId params)
                url (:mcp-url @state)]
            (swap! state assoc :cancelled false)
            (cond
              (str/includes? text "crash")
              (do (binding [*out* *err*] (println "fatal: synthetic agy crash") (flush))
                  (System/exit 4))

              (str/includes? text "rpc-error")
              (send! {:id id :error {:code -32001 :message "synthetic acp failure"}})

              (str/includes? text "sleep")
              (swap! state assoc :pending
                     (future
                       (send! {:method "session/update"
                               :params {:sessionId sid
                                        :update {:sessionUpdate "tool_call" :toolCallId "tc-sleep" :title "sleep"}}})
                       (when url
                         (try (mcp-rpc url 10 "tools/call" {:name "clojure" :arguments {:code "(deref (promise) 60000 nil)"}})
                              (catch Throwable _ nil)))
                       (send! {:id id :result {:stopReason "cancelled"
                                               :usage {:inputTokens 10 :outputTokens 2}}})))

              :else
              (swap! state assoc :pending
                     (future
                       (send! {:method "session/update"
                               :params {:sessionId sid
                                        :update {:sessionUpdate "agent_thought_chunk"
                                                 :content {:type "text" :text "checking repl"}}}})
                       (send! {:method "session/update"
                               :params {:sessionId sid
                                        :update {:sessionUpdate "tool_call" :toolCallId "tc-1" :title "clojure"}}})
                       (let [tool-out (when url
                                        (get-in (mcp-rpc url 11 "tools/call"
                                                         {:name "clojure" :arguments {:code "(+ 40 2)"}})
                                                [:result :content 0 :text]))]
                         (send! {:method "session/update"
                                 :params {:sessionId sid
                                          :update {:sessionUpdate "usage_update" :used 120 :size 1048576}}})
                         (send! {:method "session/update"
                                 :params {:sessionId sid
                                          :update {:sessionUpdate "agent_message_chunk"
                                                   :content {:type "text" :text (str "computed " tool-out)}}}})
                         (send! {:id id :result {:stopReason "end_turn"
                                                 :usage {:inputTokens 100 :outputTokens 20
                                                         :cachedReadTokens 10 :thoughtTokens 5}}}))))))

          (when id (send! {:id id :result {}}))))))
  (finally
    (shutdown-agents)))
