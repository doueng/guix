(ns varv.claude-test
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core]
            [varv.claude]
            [varv.models :as models]
            [varv.repl :as repl]
            [varv.runs :as runs]
            [varv.session :as session]
            [varv.transcript :as transcript]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(defn- harness []
  (let [events (atom [])
        s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-claude-test"}))
                                :model "claude/fake" :make-engine models/engine
                                :emit #(swap! events conj %)})]
    (session/start-repl! s)
    {:s s :events events}))

(defn- with-cli [f]
  (let [process p/process
        fixture (str (fs/absolutize "test/fake-claude.clj"))]
    (with-redefs [p/process (fn [opts cmd & args]
                             (apply process opts (if (= "claude" cmd) fixture cmd) args))]
      (f))))

(defn- await-call [events]
  (loop [n 200]
    (cond (some #(= :tool-call (:type %)) @events) true
          (zero? n) (throw (ex-info "No tool call" {:events @events}))
          :else (do (Thread/sleep 25) (recur (dec n))))))

(deftest claude-adapter-uses-real-mcp-and-recovers-after-cancel
  (with-cli
    (fn []
      (let [{:keys [s events]} (harness)]
        (try
          (let [turn (future (session/prompt! s "sleep"))]
            (await-call events)
            (session/interrupt! s)
            (is (= :cancelled (deref turn 10000 :timed-out))))
          (is (= :end-turn (session/prompt! s "again")))
          (is (= "=> 42" (:text (last (filter #(= :tool-result (:type %)) @events)))))
          (is (= ["tool" "assistant" "user" "assistant" "tool" "assistant"]
                 (mapv :role (take-last 6 (:messages @s)))))
          (let [url (get-in @s [:bridge :url])]
            (session/close! s)
            (is (thrown? java.net.ConnectException
                         (.send (java.net.http.HttpClient/newHttpClient)
                                (-> (java.net.http.HttpRequest/newBuilder (java.net.URI. url)) (.build))
                                (java.net.http.HttpResponse$BodyHandlers/discarding)))))
          (finally (session/close! s)))))))

(defn- with-recorded-cli [f]
  (let [process p/process
        fixture (str (fs/absolutize "test/fake-claude.clj"))
        started (atom [])]
    (with-redefs [p/process (fn [opts cmd & args]
                              (when (= "claude" cmd) (swap! started conj {:env (:extra-env opts) :args (vec args)}))
                              (apply process opts (if (= "claude" cmd) fixture cmd) args))]
      (f started))))

(deftest an-idle-claude-code-ends-and-the-next-turn-resumes-it
  (with-recorded-cli
    (fn [started]
      (let [{:keys [s events]} (harness)]
        (try
          (repl/eval! (:repl @s) "(create-ns 'varv.env) (intern 'varv.env 'manifest {:claude-idle-ms 300})" 5000)
          (is (= :end-turn (session/prompt! s "first")))
          (let [proc (get-in @s [:claude :proc])]
            (Thread/sleep 1500)
            (is (nil? (:claude @s)) "no claude while idle")
            (is (not (p/alive? proc))))
          (is (= :end-turn (session/prompt! s "again")))
          (is (= "=> 42" (:text (last (filter #(= :tool-result (:type %)) @events)))) "the resumed one still calls the tool")
          (is (= [false true] (for [{:keys [args]} @started] (boolean (some #{"--resume"} args))))
              "the second start resumes the session")
          (is (< (abs (- 0.002 (:spent @s))) 1e-9)
              "idle-resuming does not double-count the previous turns' cumulative cost")
          (let [turn-costs (mapv #(get-in % [:usage :cost]) (filter #(= "turn" (:kind %)) (runs/load-runs (:dir @s))))]
            (is (= 2 (count turn-costs)))
            (is (every? #(< (abs (- 0.001 %)) 1e-9) turn-costs)
                "each turn records only its incremental cost"))
          (finally (session/close! s)))))))

(deftest fable-models-keep-prompt-snapshot-on-and-default-to-high-effort
  (with-recorded-cli
    (fn [started]
      (let [s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-fable-test"}))
                                    :model "claude/claude-fable-5-2" :make-engine models/engine
                                    :emit (fn [_])})]
        (session/start-repl! s)
        (try
          (is (= :end-turn (session/prompt! s "one")))
          (let [args (:args (first @started))
                flag (fn [k] (second (drop-while #(not= k %) args)))]
            (is (= "on" (flag "--system-prompt-snapshot")))
            (is (= "high" (flag "--effort"))))
          (finally (session/close! s)))))))

(def ^:private png-bytes
  "A 1x1 PNG."
  (.decode (java.util.Base64/getDecoder) "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="))

(deftest a-picture-named-in-a-prompt-reaches-claude-code-as-an-image-block
  (let [dir (fs/create-temp-dir {:prefix "varv-claude-image"})
        png (str (fs/path dir "shot.png"))
        fake (str (fs/path dir "not-a-picture.png"))
        input (str (fs/path dir "input.jsonl"))
        process p/process]
    (fs/write-bytes png png-bytes)
    (spit fake "secret text, not a picture")
    (with-redefs [p/process (fn [opts cmd & args]
                              (if (= "claude" cmd)
                                (apply process (update opts :extra-env assoc "FAKE_CLAUDE_INPUT" input) (str (fs/absolutize "test/fake-claude.clj")) args)
                                (apply process opts cmd args)))]
      (let [{:keys [s]} (harness)
            prompt (str "[popup] what is this\n\n"
                        "[Image from the popup: " png ". See it with (look \"your question\" \"" png "\").]\n"
                        "[Image from the popup: " fake ". See it with (look \"your question\" \"" fake "\").]")]
        (try
          (is (= :end-turn (session/prompt! s prompt)))
          (let [sent (->> (str/split-lines (slurp input)) (map #(cheshire.core/parse-string % true))
                          (filter #(= "user" (:type %))) last :message :content)]
            (is (vector? sent) "the prompt went as content blocks")
            (is (= prompt (:text (first sent))) "its text is unchanged, so the path stays named")
            (is (= [{:type "image" :source {:type "base64" :media_type "image/png"
                                             :data (.encodeToString (java.util.Base64/getEncoder) png-bytes)}}]
                   (rest sent))
                "the picture is attached; a file that is not a picture is not"))
          (is (= "plain" (varv.claude/content "plain")) "a prompt without pictures stays text")
          (is (= [{:type "text" :text (str "[Image from the phone: " png ". See it")}
                  {:type "image" :data (.encodeToString (java.util.Base64/getEncoder) png-bytes) :mimeType "image/png"}]
                 (varv.claude/content (str "[Image from the phone: " png ". See it") true))
              "a tool result that carries mail with a picture gets it as an MCP image")
          (finally (session/close! s) (fs/delete-tree dir)))))))

(deftest a-full-claude-context-mid-turn-restarts-claude-code-in-a-new-conversation
  (with-recorded-cli
    (fn [started]
      (let [{:keys [s]} (harness)
            old (:dir @s)]
        (try
          (is (= :end-turn (session/prompt! s "full")))
          (let [new-dir (:dir @s)
                messages (transcript/load-messages new-dir)]
            (is (not= old new-dir))
            (is (= ["user" "assistant" "tool"] (mapv :role (take-last 3 (transcript/load-messages old)))))
            (is (= ["user" "assistant" "tool" "assistant"] (mapv :role messages)))
            (is (str/starts-with? (:content (first messages)) "[varv] This is a continuation session."))
            (is (str/includes? (:content (first messages)) (str old "/messages.jsonl")))
            (is (= [["1" false] ["1" false]]
                   (for [{:keys [env args]} @started]
                     [(get env "DISABLE_AUTO_COMPACT") (boolean (some #{"--resume"} args))]))))
          (finally (session/close! s)))))))

(deftest a-changed-system-prompt-restarts-claude-code-without-the-recorded-snapshot
  ;; Claude Code reuses a resumed conversation's recorded system prompt unless the snapshot is off.
  (with-recorded-cli
    (fn [started]
      (let [{:keys [s]} (harness)]
        (try
          (repl/eval! (:repl @s) "(intern (create-ns 'varv.env) 'manifest {:system \"Codeword APPLE.\"})" 10000)
          (is (= :end-turn (session/prompt! s "again")))
          (repl/eval! (:repl @s) "(intern (create-ns 'varv.env) 'manifest {:system \"Codeword BANANA.\"})" 10000)
          (is (= :end-turn (session/prompt! s "again")))
          (is (= [[false false "off"] [true true "off"]]
                 (for [{:keys [args]} @started]
                   [(boolean (some #{"--resume"} args))
                    (boolean (some #(str/includes? % "BANANA") (when (some #{"--resume"} args) args)))
                    (second (drop-while #(not= "--system-prompt-snapshot" %) args))]))
              "the restart resumes with the new prompt, and Claude Code must not swap the recorded one back in")
          (finally (session/close! s)))))))

(deftest a-claude-overflow-continues-in-a-new-conversation
  (with-cli
    (fn []
      (let [{:keys [s]} (harness)
            old (:dir @s)]
        (try
          (is (= :end-turn (session/prompt! s "overflow")))
          (is (= ["overflow"] (mapv :content (transcript/load-messages old))))
          (is (= ["user" "assistant" "tool" "assistant"] (mapv :role (:messages @s))))
          (finally (session/close! s)))))))

(deftest claude-errors-are-not-successful-empty-replies
  (with-cli
    (fn []
      (let [{:keys [s]} (harness)]
        (try
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"synthetic provider failure"
                               (session/prompt! s "fail")))
          (finally (session/close! s)))))))

(deftest a-claude-usage-limit-ends-the-turn-paused-with-its-reset-time
  (with-cli
    (fn []
      (let [{:keys [s events]} (harness)]
        (try
          (is (= :end-turn (session/prompt! s "limit")) "a limit is not a failure")
          (let [{:keys [window until text]} (:limit @s)]
            (is (= "5-hour" window))
            (is (some? until) "the reset time is parsed")
            (is (re-find #"5-hour limit" (str text))))
          (is (some #(re-find #"\[varv\] Paused at the" (str (:text %))) @events)
              "the transcript says the session paused")
          (is (= :end-turn (session/prompt! s "hi")))
          (is (nil? (:limit @s)) "a completed turn clears the limit")
          (finally (session/close! s)))))))

(deftest a-crash-leaves-its-exit-code-and-output-in-claude-log
  (with-cli
    (fn []
      (let [{:keys [s]} (harness)]
        (try
          (let [e (try (session/prompt! s "crash") nil (catch clojure.lang.ExceptionInfo e e))
                log (slurp (str (fs/path (:dir @s) "claude.log")))]
            (is (some? e))
            (is (re-find #"exited with code 3: fatal: synthetic crash; see " (ex-message e)))
            (is (re-find #"panic: stray stdout before dying" log))
            (is (re-find #"fatal: synthetic crash" log))
            (is (re-find #"claude exited with code 3 at " log)))
          (finally (session/close! s)))))))

(deftest usage-is-per-request-and-cost-is-per-turn
  (with-cli
    (fn []
      (let [{:keys [s events]} (harness)]
        (try
          (session/prompt! s "one")
          (session/prompt! s "two")
          (let [requests (keep :request (filter #(= :usage (:type %)) @events))]
            (is (= [{:input 1000 :cached 900 :written 98 :output 7 :thinking 0 :effort "medium" :n 1 :cache :cold :ratio 0.9}
                    {:input 1000 :cached 900 :written 98 :output 7 :thinking 0 :effort "medium" :n 1 :cache :hit :ratio 0.9}]
                   requests)))
          (is (= 200000 (:size (last @events))))
          (is (< (abs (- 0.002 (:spent @s))) 1e-9))
          (finally (session/close! s)))))))

(deftest a-claude-turn-writes-tool-llm-and-turn-runs
  (with-cli
    (fn []
      (let [{:keys [s]} (harness)]
        (try
          (session/prompt! s "one")
          (let [rs (runs/load-runs (:dir @s))
                [tool llm turn] rs]
            (is (= ["tool" "llm" "turn"] (mapv :kind rs)))
            (is (= #{(:id turn)} (set (map :parent [tool llm]))))
            (is (= {:input 1000 :cached 900 :written 98 :output 7 :thinking 0} (:usage llm)))
            (is (= ["ok" "claude/fake"] [(:status tool) (:model turn)]))
            (is (< (abs (- 0.001 (get-in turn [:usage :cost]))) 1e-9)))
          (finally (session/close! s)))))))

(deftest an-interrupted-claude-request-keeps-its-time-and-says-it-was-interrupted
  (with-cli
    (fn []
      (let [{:keys [s events]} (harness)]
        (try
          (let [turn (future (session/prompt! s "stream"))]
            (loop [n 200]
              (when (and (pos? n) (not-any? #(= :text (:type %)) @events))
                (Thread/sleep 25)
                (recur (dec n))))
            (Thread/sleep 200)
            (session/interrupt! s)
            (is (= :cancelled (deref turn 10000 :timed-out))))
          (let [[llm turn] (runs/load-runs (:dir @s))]
            (is (= ["llm" "interrupted"] [(:kind llm) (:status llm)]))
            (is (>= (:ms llm) 200))
            (is (= ["turn" "interrupted"] [(:kind turn) (:status turn)])))
          (finally (session/close! s)))))))

(deftest a-resumed-claude-session-hears-what-another-model-said
  (with-cli
    (fn []
      (let [sent (atom [])
            send-line @#'varv.claude/send-line!
            script (str (fs/create-temp-file {:suffix ".edn"}))]
        (spit script (pr-str ["the script model's reply"]))
        (with-redefs [varv.claude/send-line! (fn [w msg]
                                              (when (= "user" (:type msg)) (swap! sent conj (get-in msg [:message :content])))
                                              (send-line w msg))]
          (let [{:keys [s]} (harness)]
            (try
              (session/prompt! s "first")
              (session/set-model! s (str "script/" script))
              (session/prompt! s "told only to the script model")
              (session/set-model! s "claude/fake")
              (session/prompt! s "back")
              (session/prompt! s "again")
              (is (= ["first"
                      (str "[varv] Messages in this conversation since you last took part:\n\n"
                           "user: told only to the script model\n\nassistant: the script model's reply\n\nback")
                      "again"]
                     @sent))
              (finally (session/close! s)))))))))

(deftest steering-crosses-the-real-mcp-tool-result-boundary
  (with-cli
    (fn []
      (let [{:keys [s events]} (harness)]
        (try
          (let [turn (future (session/prompt! s "steering-test"))]
            (await-call events)
            (varv.inbox/send! (:dir @s) "[Steering] preserve the option" nil {:kind :steer})
            (is (= :end-turn (deref turn 10000 :timeout)))
            (is (re-matches #"\[Steering [^\]]+\] preserve the option\n\n=> 42"
                            (:text (last (filter #(= :tool-result (:type %)) @events)))))
            (is (re-matches #"\[Steering [^\]]+\] preserve the option\n\n=> 42"
                            (:content (last (filter #(= "tool" (:role %)) (:messages @s))))))
            (is (= [] (varv.inbox/pending (:dir @s)))))
          (finally (session/close! s)))))))
