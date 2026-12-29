(ns varv.agy-test
  "Real-boundary ACP subprocess tests for the ToS-compliant `varv.agy` engine."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [varv.agy :as agy]
            [varv.hermetic :as hermetic]
            [varv.models :as models]
            [varv.repl :as repl]
            [varv.session :as session]))

(use-fixtures :once hermetic/fixture)

(defn- fixture-path []
  (let [p (fs/absolutize "test/fake-agy.clj")]
    (try (fs/set-posix-file-permissions p "rwxr-xr-x") (catch Throwable _))
    (str p)))

(defn- with-fake-agy [extra-env f]
  (binding [agy/*agy-cmd* (fixture-path)
            agy/*extra-env* extra-env]
    (f)))

(defn- harness [model]
  (let [events (atom [])
        s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-agy-test"}))
                                :model model
                                :make-engine models/engine
                                :emit #(swap! events conj %)})]
    (session/start-repl! s)
    {:s s :events events}))

(defn- await-tool-call [events]
  (let [seen (promise)
        check #(when (some (comp #{:tool-call} :type) %) (deliver seen true))]
    (add-watch events ::tool-call (fn [_ _ _ now] (check now)))
    (check @events)
    (when-not (deref seen 5000 nil)
      (throw (ex-info "No tool call observed" {:events @events})))))

(deftest agy-acp-runs-additive-mcp-streams-and-tears-down-cleanly
  (let [log (str (fs/create-temp-file {:prefix "fake-agy-log" :suffix ".jsonl"}))]
    (with-fake-agy {"FAKE_AGY_LOG" log}
      (fn []
        (let [{:keys [s events]} (harness "agy/gemini-4-neon-high")]
          (try
            (is (= :end-turn (session/prompt! s "compute")))
            (is (= "=> 42" (:text (last (filter #(= :tool-result (:type %)) @events)))))
            (is (some #(and (= :thought (:type %)) (= "checking repl" (:text %))) @events))
            (is (some #(and (= :text (:type %)) (str/includes? (:text %) "computed => 42")) @events))
            (is (= "computed => 42" (:content (last (:messages @s)))))
            (let [notes (atom [])]
              (binding [agy/*progress-interval-ms* 0
                        agy/*on-progress-note* #(swap! notes conj %)]
                (is (= :end-turn (session/prompt! s "compute again"))))
              (is (= ["agy (1 calls): clojure"] @notes)))
            (let [reqs (mapv #(json/parse-string % true) (str/split-lines (slurp log)))
                  new-req (some #(when (= "session/new" (:method %)) %) reqs)
                  set-m (some #(when (= "session/set_model" (:method %)) %) reqs)]
              (is (= "varv" (get-in new-req [:params :mcpServers 0 :name])))
              (is (= "http" (get-in new-req [:params :mcpServers 0 :type])))
              (is (string? (get-in new-req [:params :_meta :systemPrompt :append])))
              (is (= "gemini-4-neon-high" (get-in set-m [:params :modelId]))))
            (let [url (get-in @s [:bridge :url])]
              (session/close! s)
              (is (thrown? java.net.ConnectException
                           (.send (java.net.http.HttpClient/newHttpClient)
                                  (-> (java.net.http.HttpRequest/newBuilder (java.net.URI. url)) (.build))
                                  (java.net.http.HttpResponse$BodyHandlers/discarding)))))
            (finally
              (session/close! s)
              (fs/delete-if-exists log))))))))

(deftest agy-acp-cancels-and-recovers-on-next-turn
  (with-fake-agy {}
    (fn []
      (let [{:keys [s events]} (harness "agy/gemini-4-neon-medium")]
        (try
          (let [turn (future (session/prompt! s "sleep"))]
            (await-tool-call events)
            (session/interrupt! s)
            (is (= :cancelled (deref turn 10000 :timed-out))))
          (is (= :end-turn (session/prompt! s "again")))
          (is (= "=> 42" (:text (last (filter #(= :tool-result (:type %)) @events)))))
          (finally (session/close! s)))))))

(deftest agy-acp-stops-when-idle-and-resumes-saved-session
  (let [log (str (fs/create-temp-file {:prefix "fake-agy-idle" :suffix ".jsonl"}))]
    (with-fake-agy {"FAKE_AGY_LOG" log}
      (fn []
        (let [{:keys [s]} (harness "agy/gemini-4-neon-low")]
          (try
            (repl/eval! (:repl @s) "(create-ns 'varv.env) (intern 'varv.env 'manifest {:agy-idle-ms 250})" 5000)
            (is (= :end-turn (session/prompt! s "first")))
            (let [proc (get-in @s [:agy :proc])]
              (is (hermetic/wait-for #(nil? (:agy @s))) "agy process stopped while idle")
              (is (hermetic/wait-for #(not (p/alive? proc)))))
            (is (= :end-turn (session/prompt! s "second")))
            (let [reqs (mapv #(json/parse-string % true) (str/split-lines (slurp log)))
                  methods (mapv :method reqs)]
              (is (some #{"session/new"} methods))
              (is (some #{"session/resume"} methods)))
            (finally
              (session/close! s)
              (fs/delete-if-exists log))))))))

(def ^:private png-bytes
  (.decode (java.util.Base64/getDecoder)
           "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="))

(deftest agy-acp-attaches-valid-png-and-reports-crash-and-rpc-errors
  (let [dir (fs/create-temp-dir {:prefix "varv-agy-img"})
        png (str (fs/path dir "shot.png"))
        fake (str (fs/path dir "fake.png"))
        log (str (fs/path dir "req.jsonl"))]
    (fs/write-bytes png png-bytes)
    (spit fake "not a png")
    (with-fake-agy {"FAKE_AGY_LOG" log}
      (fn []
        (let [{:keys [s]} (harness "agy/gemini-4-neon-low")]
          (try
            (is (= :end-turn (session/prompt! s (str "[popup] look\n\n"
                                                     "[Image from the popup: " png ". See it with (look \"q\" \"" png "\").]\n"
                                                     "[Image from the popup: " fake ". See it with (look \"q\" \"" fake "\").]"))))
            (let [reqs (mapv #(json/parse-string % true) (str/split-lines (slurp log)))
                  p-req (some #(when (= "session/prompt" (:method %)) %) reqs)
                  blocks (get-in p-req [:params :prompt])
                  imgs (filter #(= "image" (:type %)) blocks)]
              (is (= 1 (count imgs)))
              (is (= "image/png" (:mimeType (first imgs)))))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"synthetic acp failure"
                                  (session/prompt! s "rpc-error")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"agy acp exited with code 4.*synthetic agy crash"
                                  (session/prompt! s "crash")))
            (finally
              (session/close! s)
              (fs/delete-tree dir))))))))
