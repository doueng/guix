(ns varv.acp-test
  (:require [varv.hermetic :as hermetic]
            [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(use-fixtures :once hermetic/fixture)

(defn- client [steps & {:keys [args setup]}]
  (let [dir (fs/create-temp-dir {:prefix "varv-acp-test"})
        _ (when setup (setup dir))
        script (str (fs/path dir "script.edn"))
        init (str (fs/path dir "init.clj"))
        _ (spit script (pr-str steps))
        _ (spit init "")
        proc (apply p/process {:env (merge (sysenv/getenv) {"XDG_DATA_HOME" (str dir) "VARV_INIT" init
                                                            "VARV_MODEL" (str "script/" script)})
                               :err :string}
                        "snabb" "-m" "varv.main" "acp" args)
        queue (LinkedBlockingQueue.)]
    (future
      (try
        (doseq [line (line-seq (io/reader (:out proc)))]
          (.put queue (json/parse-string line true)))
        (finally (.put queue {:eof true}))))
    {:proc proc :in (io/writer (:in proc)) :queue queue :dir (str dir)}))

(defn- send! [{:keys [in]} id method params]
  (.write in (str (json/generate-string {:jsonrpc "2.0" :id id :method method :params params}) "\n"))
  (.flush in))

(defn- until! [{:keys [queue]} pred]
  (loop [seen []]
    (let [msg (.poll queue 15 TimeUnit/SECONDS)]
      (when (or (nil? msg) (:eof msg))
        (throw (ex-info "ACP ended or timed out" {:seen seen :last msg})))
      (let [seen (conj seen msg)]
        (if (pred msg) seen (recur seen))))))

(defn- response! [c id] (last (until! c #(= id (:id %)))))

(defn- start! [c]
  (send! c 1 "initialize" {:protocolVersion 1})
  (is (= 1 (get-in (response! c 1) [:result :protocolVersion])))
  (send! c 2 "session/new" {:cwd (:dir c)})
  (get-in (response! c 2) [:result :sessionId]))

(defn- stop! [{:keys [proc in]}]
  (try (.close in) (catch java.io.IOException _))
  (when (= ::timeout (deref proc 5000 ::timeout)) (p/destroy-tree proc)))

(deftest whitespace-chunks-reach-the-client
  (let [c (client [" "])]
    (try
      (let [sid (start! c)]
        (send! c 3 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "space"}]})
        (let [events (until! c #(= 3 (:id %)))]
          (is (= [" "] (keep #(get-in % [:params :update :content :text]) events)))
          (is (= "end_turn" (get-in (last events) [:result :stopReason])))))
      (finally (stop! c)))))

(deftest agent-json-says-when-the-person-last-typed-a-prompt
  (let [c (client ["a" "b" "c" "d"])
        agent #(some-> (first (fs/glob (:dir c) "**/agent.json")) str slurp (json/parse-string true))]
    (try
      (let [sid (start! c)]
        (send! c 3 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "[mail]"}]})
        (response! c 3)
        (is (nil? (:prompted-at (agent))))
        ;; Durable controller mail deliveries must not look like human chat prompts (v164).
        (send! c 4 "session/prompt" {:sessionId sid :mailbox true
                                     :prompt [{:type "text" :text "[Mail d1] job exited"}]})
        (response! c 4)
        (is (nil? (:prompted-at (agent))))
        (send! c 5 "session/prompt" {:sessionId sid
                                     :prompt [{:type "text" :text "[Mail d2] recovery mail"}]})
        (response! c 5)
        (is (nil? (:prompted-at (agent))))
        (let [before (System/currentTimeMillis)]
          (send! c 6 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "go for it"}]})
          (response! c 6)
          (is (<= before (:prompted-at (agent))))
          (is (false? (:busy (agent))))))
      (finally (stop! c)))))

(deftest resume-continues-a-saved-conversation-under-the-same-session
  (let [c (client ["continued"])
        root (fs/path (:dir c) "varv" "conversations")
        old (fs/create-dirs (fs/path root "20200101-000000-000"))]
    (spit (str (fs/path old "messages.jsonl"))
          (str (json/generate-string {:role "user" :content "hello"}) "\n"
               (json/generate-string {:role "assistant" :content "Hi."}) "\n"))
    (try
      (let [sid (start! c)
            commands (until! c #(= "available_commands_update" (get-in % [:params :update :sessionUpdate])))]
        (is (some #{"resume"} (map :name (get-in (last commands) [:params :update :availableCommands]))))
        (send! c 3 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "/resume last"}]})
        (is (= []
               (keep #(get-in % [:params :update :content :text]) (until! c #(= 3 (:id %))))))
        (send! c 4 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "and?"}]})
        (is (= ["continued"] (keep #(get-in % [:params :update :content :text]) (until! c #(= 4 (:id %))))))
        (is (= 4 (count (fs/read-all-lines (str (fs/path old "messages.jsonl"))))))
        (is (fs/exists? (fs/path root sid "repl.port"))))
      (finally (stop! c)))))

(deftest resume-flag-continues-a-conversation-as-the-first-session
  (let [id "20200101-000000-000"
        c (client ["continued"]
                  :args ["--resume" id]
                  :setup (fn [dir]
                           (let [old (fs/create-dirs (fs/path dir "varv" "conversations" id))]
                             (spit (str (fs/path old "messages.jsonl"))
                                   (str (json/generate-string {:role "user" :content "hello"}) "\n")))))]
    (try
      (let [sid (start! c)]
        (is (= id sid))
        (send! c 3 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "and?"}]})
        (is (= ["continued"] (keep #(get-in % [:params :update :content :text]) (until! c #(= 3 (:id %))))))
        (is (= 3 (count (fs/read-all-lines (str (fs/path (:dir c) "varv" "conversations" id "messages.jsonl"))))))
        (send! c 4 "session/new" {:cwd (:dir c)})
        (is (not= id (get-in (response! c 4) [:result :sessionId]))))
      (finally (stop! c)))))

(deftest bad-requests-do-not-kill-the-agent
  (let [c (client [])]
    (try
      (let [sid (start! c)]
        (send! c 3 "session/set_model" {:sessionId sid :modelId "missing/model"})
        (is (map? (:error (response! c 3))))
        (send! c 4 "session/prompt" {:sessionId "missing" :prompt [{:type "text" :text "/port"}]})
        (is (= -32602 (get-in (response! c 4) [:error :code])))
        (send! c 5 "session/prompt" {:sessionId sid :prompt [{:type "image" :data "not-an-image"}]})
        (is (= -32602 (get-in (response! c 5) [:error :code])))
        (send! c 6 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "/port"}]})
        (is (= "end_turn" (get-in (response! c 6) [:result :stopReason]))))
      (finally (stop! c)))))

(deftest a-session-whose-directory-is-gone-runs-nothing
  (let [c (client ["ran anyway"])]
    (try
      (send! c 1 "initialize" {:protocolVersion 1})
      (response! c 1)
      (let [ws (str (fs/create-dirs (fs/path (:dir c) "workspaces" "T9-1")))
            _ (send! c 2 "session/new" {:cwd ws})
            sid (get-in (response! c 2) [:result :sessionId])]
        (fs/delete-tree ws)
        (send! c 3 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "are you there"}]})
        (let [events (until! c #(= 3 (:id %)))
              message (get-in (last events) [:error :message])]
          (is (not-any? #(= "ran anyway" (get-in % [:params :update :content :text])) events))
          (is (string? message))
          (is (str/includes? (str message) ws))
          (is (str/includes? (str message) "Router"))))
      (finally (stop! c)))))

(deftest the-model-config-option-switches-engines
  (let [c (client ["first engine"])
        other (str (fs/path (:dir c) "other.edn"))]
    (spit other (pr-str ["second engine"]))
    (try
      (send! c 1 "initialize" {:protocolVersion 1})
      (response! c 1)
      (send! c 2 "session/new" {:cwd (:dir c)})
      (let [{:keys [sessionId configOptions]} (:result (response! c 2))]
        (is (= [["model" "model" (str "script/" (fs/path (:dir c) "script.edn"))]]
               (map (juxt :id :category :currentValue) configOptions)))
        (send! c 3 "session/set_config_option" {:sessionId sessionId :configId "model" :value (str "script/" other)})
        (is (= (str "script/" other) (get-in (response! c 3) [:result :configOptions 0 :currentValue])))
        (send! c 4 "session/set_config_option" {:sessionId sessionId :configId "mode" :value "x"})
        (is (= -32602 (get-in (response! c 4) [:error :code])))
        (send! c 5 "session/prompt" {:sessionId sessionId :prompt [{:type "text" :text "hi"}]})
        (is (= ["second engine"] (keep #(get-in % [:params :update :content :text]) (until! c #(= 5 (:id %)))))))
      (finally (stop! c)))))

(deftest the-model-command-tells-the-client-the-new-model
  (let [c (client [])
        other (str "script/" (fs/path (:dir c) "other.edn"))]
    (spit (subs other 7) (pr-str []))
    (try
      (let [sid (start! c)]
        (send! c 3 "session/prompt" {:sessionId sid :prompt [{:type "text" :text (str "/model " other)}]})
        (is (= [other]
               (keep #(when (= "config_option_update" (get-in % [:params :update :sessionUpdate]))
                        (get-in % [:params :update :configOptions 0 :currentValue]))
                     (until! c #(= 3 (:id %)))))))
      (finally (stop! c)))))

(deftest overlapping-turns-are-rejected-and-cancellation-recovers
  (let [c (client [{:code "(Thread/sleep 60000)"} "recovered"])]
    (try
      (let [sid (start! c)
            prompt {:sessionId sid :prompt [{:type "text" :text "sleep"}]}]
        (send! c 3 "session/prompt" prompt)
        (until! c #(= "tool_call" (get-in % [:params :update :sessionUpdate])))
        (send! c 4 "session/prompt" prompt)
        (is (= -32000 (get-in (response! c 4) [:error :code])))
        (send! c 5 "session/set_model" {:sessionId sid :modelId (str "script/" (fs/path (:dir c) "script.edn"))})
        (is (= -32000 (get-in (response! c 5) [:error :code])))
        (send! c nil "session/cancel" {:sessionId sid})
        (is (= "cancelled" (get-in (response! c 3) [:result :stopReason])))
        (send! c 6 "session/prompt" (assoc prompt :prompt [{:type "text" :text "again"}]))
        (let [events (until! c #(= 6 (:id %)))]
          (is (= ["recovered"] (keep #(get-in % [:params :update :content :text]) events)))
          (is (= "end_turn" (get-in (last events) [:result :stopReason])))))
      (finally (stop! c)))))

(deftest new-session-lists-its-current-model-as-available
  (let [c (client ["unused"])]
    (try
      (send! c 1 "initialize" {:protocolVersion 1})
      (response! c 1)
      (send! c 2 "session/new" {:cwd (:dir c)})
      (let [{:keys [currentModelId availableModels]} (get-in (response! c 2) [:result :models])]
        (is (clojure.string/starts-with? currentModelId "script/"))
        (is (some #{currentModelId} (map :modelId availableModels))))
      (finally (stop! c)))))

(deftest a-killed-varv-takes-its-repl-with-it
  (let [c (client ["ok"])]
    (try
      (start! c)
      (let [handle (.toHandle (:proc (:proc c)))
            repls (vec (iterator-seq (.iterator (.children handle))))]
        (is (= 1 (count repls)) "the session started its REPL")
        (.destroyForcibly handle)
        (let [end (+ (System/currentTimeMillis) 5000)]
          (while (and (some #(.isAlive %) repls) (< (System/currentTimeMillis) end)) (Thread/sleep 100)))
        (is (not-any? #(.isAlive %) repls) "the REPL outlived the varv that started it")
        (run! #(.destroyForcibly %) repls))
      (finally (stop! c)))))
