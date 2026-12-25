#!/usr/bin/env snabb
;; A scripted stand-in for `agy acp` over stdio, for utkik's ACP tests: it
;; never runs a model. FAKE_ACP_DIR holds sessions.json (what session/list
;; answers, read on each call) and log.ndjson (every line it reads, appended
;; before it acts on it). A prompt's text picks its script:
;;   HOLD    the turn runs, silent, until session/cancel; _session/steering
;;           joins it and echoes " steered:TEXT"
;;   PERMIT  asks session/request_permission and says which answer came
;;   FS      calls fs/read_text_file and says which error came back
;;   CRASH   exits 3 at once
;; _session/steering with LATE in its text answers promptRequired, as when
;; the turn ended just before.
;;   else    streams "Hello " "world", names the session, ends the turn
;; FAKE_ACP_AUTH=fail, or a file auth-fail in FAKE_ACP_DIR while it exists,
;; answers session/list with -32000, as agy without a
;; sign-in does; so does any session/* sent before initialize was answered.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def dir (System/getenv "FAKE_ACP_DIR"))
(def in (java.io.BufferedReader. (java.io.InputStreamReader. System/in "UTF-8")))

(defn send! [m] (println (json/generate-string (assoc m :jsonrpc "2.0"))) (flush))
(defn log! [line] (spit (str dir "/log.ndjson") (str line "\n") :append true))

(def state (atom {:initialized false :pipelined false :sessions [] :turns {} :waiting {} :next 1000}))

(defn chunk! [sid text]
  (send! {:method "session/update"
          :params {:sessionId sid :update {:sessionUpdate "agent_message_chunk" :content {:type "text" :text text}}}}))

(defn end-turn! [sid reason]
  (when-let [id (get-in @state [:turns sid])]
    (swap! state update :turns dissoc sid)
    (send! {:id id :result (cond-> {:stopReason reason}
                             (= "end_turn" reason) (assoc :usage {:inputTokens 3 :outputTokens 2 :cachedReadTokens 100 :totalTokens 105}))})))

(defn ask! [method params k]
  (let [n (:next @state)]
    (swap! state #(-> % (update :next inc) (assoc-in [:waiting n] k)))
    (send! {:id n :method method :params params})))

(defn listed []
  (let [f (io/file dir "sessions.json")
        file-sessions (if (.exists f) (json/parse-string (slurp f) true) [])]
    (into (vec file-sessions) (:sessions @state))))

(defn prompt! [id sid text]
  (swap! state assoc-in [:turns sid] id)
  (cond
    (str/includes? text "CRASH") (do (binding [*out* *err*] (println "fake agy: crashing on request")) (System/exit 3))
    (str/includes? text "HOLD") nil
    (str/includes? text "PERMIT")
    (ask! "session/request_permission"
          {:sessionId sid
           :toolCall {:toolCallId "t1" :title "rm -rf build" :kind "execute"}
           :options [{:optionId "ao" :name "Allow once" :kind "allow_once"}
                     {:optionId "aa" :name "Always allow" :kind "allow_always"}
                     {:optionId "ro" :name "Reject" :kind "reject_once"}]}
          (fn [resp]
            (chunk! sid (str "permission:" (or (get-in resp [:result :outcome :optionId])
                                               (get-in resp [:result :outcome :outcome]))))
            (end-turn! sid "end_turn")))
    (str/includes? text "FS")
    (ask! "fs/read_text_file" {:sessionId sid :path "/etc/hostname"}
          (fn [resp] (chunk! sid (str "fs-error:" (get-in resp [:error :code]))) (end-turn! sid "end_turn")))
    :else (do (chunk! sid "Hello ")
              (chunk! sid "world")
              (send! {:method "session/update" :params {:sessionId sid :update {:sessionUpdate "session_info_update" :title "Fake title"}}})
              (end-turn! sid "end_turn"))))

(defn handle! [{:keys [id method params] :as m}]
  (let [sid (:sessionId params)
        auth-fail (or (= "fail" (System/getenv "FAKE_ACP_AUTH")) (.exists (io/file dir "auth-fail")) (:pipelined @state) (not (:initialized @state)))]
    (cond
      (and (nil? method) (contains? (:waiting @state) id))
      (let [k (get-in @state [:waiting id])] (swap! state update :waiting dissoc id) (k m))

      (= "initialize" method)
      (do (when (.ready in) (swap! state assoc :pipelined true))
          (swap! state assoc :initialized true)
          (send! {:id id :result {:protocolVersion 1
                                  :agentCapabilities {:loadSession true
                                                      :promptCapabilities {:image true :audio true :embeddedContext true}
                                                      :sessionCapabilities {:list {} :close {} :load {} :fork {}}}
                                  :agentInfo {:name "fake agy" :version "1.6.1"}}}))

      (and (str/starts-with? (str method) "session/") auth-fail (not= "session/cancel" method))
      (send! {:id id :error {:code -32000 :message "Authentication required"}})

      (= "session/list" method) (send! {:id id :result {:sessions (listed)}})
      (#{"session/new" "session/fork"} method)
      (let [sid (str (random-uuid))]
        (swap! state update :sessions conj {:sessionId sid :cwd (:cwd params) :updatedAt "2026-12-20T12:00:00Z"})
        (send! {:id id :result {:sessionId sid}}))
      (= "session/set_config_option" method) (send! {:id id :result {}})
      (= "session/load" method) (do (chunk! sid "OLD HISTORY") (send! {:id id :result {}}))
      (= "session/close" method) (send! {:id id :result {}})
      (= "session/prompt" method) (prompt! id sid (str/join " " (keep :text (:prompt params))))
      (= "_session/steering" method)
      (if (and (get-in @state [:turns sid]) (not (str/includes? (str/join " " (keep :text (:prompt params))) "LATE")))
        (do (send! {:id id :result {:outcome "steered"}})
            (chunk! sid (str " steered:" (str/join " " (keep :text (:prompt params))))))
        (send! {:id id :result {:outcome "promptRequired"}}))
      (= "session/cancel" method) (end-turn! sid "cancelled")
      id (send! {:id id :error {:code -32601 :message (str "no " method)}}))))

(loop []
  (when-let [line (.readLine in)]
    (log! line)
    (handle! (json/parse-string line true))
    (recur)))
