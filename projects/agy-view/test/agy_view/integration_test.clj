(ns agy-view.integration-test
  "Real-boundary integration tests for agy-view:
  real fake-ACP subprocess over stdio + real http-kit HTTP/SSE server + real HTTP client."
  (:require [agy-view.server :as srv]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private owner "alice@example.com")

(defn- start-test-server! []
  (let [fake-script (.getAbsolutePath (io/file "test/fake_acp.clj"))]
    (srv/start! {:port 0
                 :allow-localhost? false
                 :owner owner
                 :cmd ["snabb" fake-script]})))

(defn- base-url [port] (str "http://127.0.0.1:" port))

(defn- owner-headers [port]
  {"Tailscale-User-Login" owner
   "Origin" (str "https://127.0.0.1:" port)})

(defn- api-get [port path]
  (http/get (str (base-url port) path)
            {:headers {"Tailscale-User-Login" owner}
             :throw false}))

(defn- api-post [port path body]
  (http/post (str (base-url port) path)
             {:headers (assoc (owner-headers port) "Content-Type" "application/json")
              :body (json/generate-string body)
              :throw false}))

(deftest auth-and-origin-boundaries
  (let [{:keys [port stop!]} (start-test-server!)]
    (try
      (testing "rejects missing or wrong Tailscale-User-Login header"
        (is (= 403 (:status (http/get (str (base-url port) "/api/status") {:throw false}))))
        (is (= 403 (:status (http/get (str (base-url port) "/api/status")
                                      {:headers {"Tailscale-User-Login" "mallory@example.com"}
                                       :throw false})))))

      (testing "rejects cross-origin POST"
        (let [r (http/post (str (base-url port) "/api/sessions")
                           {:headers {"Tailscale-User-Login" owner
                                      "Origin" "https://evil.example"
                                      "Content-Type" "application/json"}
                            :body "{}"
                            :throw false})]
          (is (= 403 (:status r)))))

      (testing "serves static PWA assets with strict CSP to owner"
        (let [r (api-get port "/")]
          (is (= 200 (:status r)))
          (is (str/includes? (:body r) "agy — ACP"))
          (is (str/includes? (get-in r [:headers "content-security-policy"]) "default-src 'none'"))))
      (finally
        (stop!)))))

(deftest acp-sessions-replay-and-config
  (let [{:keys [port stop!]} (start-test-server!)]
    (try
      (let [st (json/parse-string (:body (api-get port "/api/status")) true)]
        (is (:connected st))
        (is (= "Fake ACP" (get-in st [:agentInfo :name]))))

      (let [ls (json/parse-string (:body (api-get port "/api/sessions")) true)]
        (is (= 1 (count (:sessions ls))))
        (is (= "s-1" (get-in ls [:sessions 0 :sessionId]))))

      (testing "session/load replays user, thought, tool_call+update, plan, and agent chunks"
        (let [s (json/parse-string (:body (api-get port "/api/sessions/s-1?cwd=/tmp/proj")) true)
              kinds (mapv :kind (:items s))]
          (is (= ["user" "thought" "tool" "agent"] kinds))
          (is (= "completed" (get-in s [:items 2 :status])))
          (is (= "Working copy clean" (get-in s [:items 2 :output])))
          (is (= "Everything is clean." (get-in s [:items 3 :text])))
          (is (= 1 (count (:plan s))))))

      (testing "session/set_config_option updates session config"
        (let [r (api-post port "/api/sessions/s-1/config" {:configId "model" :value "gemini-helium"})
              body (json/parse-string (:body r) true)
              model-opt (first (filter #(= "model" (:id %)) (:configOptions body)))]
          (is (= 200 (:status r)))
          (is (= "gemini-helium" (:currentValue model-opt)))))

      (testing "session/new creates a fresh session"
        (let [r (api-post port "/api/sessions" {:cwd "/tmp/new-proj"})
              body (json/parse-string (:body r) true)]
          (is (= 201 (:status r)))
          (is (= "/tmp/new-proj" (:cwd body)))
          (is (string? (:sessionId body)))))
      (finally
        (stop!)))))

(deftest interactive-permission-and-cancel-over-sse
  (let [{:keys [port stop!]} (start-test-server!)]
    (try
      ;; Connect to real SSE stream over loopback TCP
      (let [events (atom [])
            sse-proc (p/process ["curl" "-sS" "-N"
                                 "-H" (str "Tailscale-User-Login: " owner)
                                 (str (base-url port) "/api/events")]
                                {:err :string})
            reader (io/reader (:out sse-proc))
            reader-fut (future
                         (try
                           (loop [ev-name nil]
                             (when-let [line (.readLine reader)]
                               (cond
                                 (str/starts-with? line "event: ")
                                 (recur (subs line 7))

                                 (str/starts-with? line "data: ")
                                 (do
                                   (swap! events conj {:event ev-name
                                                       :data (json/parse-string (subs line 6) true)})
                                   (recur nil))

                                 :else (recur ev-name))))
                           (catch Throwable _)))
            wait-for (fn [pred]
                       (let [deadline (+ (System/currentTimeMillis) 5000)]
                         (loop []
                           (if-let [hit (first (filter pred @events))]
                             hit
                             (if (< (System/currentTimeMillis) deadline)
                               (do (Thread/sleep 25) (recur))
                               nil)))))]
        (try
          (is (some? (wait-for #(= "hello" (:event %)))))

          ;; Load session s-1 and send a prompt that triggers session/request_permission
          (api-get port "/api/sessions/s-1?cwd=/tmp/proj")
          (let [p-resp (api-post port "/api/sessions/s-1/prompt" {:text "Please run NEED_PERM"})]
            (is (= 202 (:status p-resp))))

          ;; Wait for permission_request over SSE
          (let [perm-ev (wait-for #(= "permission_request" (:event %)))
                perm-id (get-in perm-ev [:data :permission :id])]
            (is (some? perm-ev) "expected permission_request SSE event")
            (is (= "Delete temp file" (get-in perm-ev [:data :permission :toolCall :title])))

            ;; Approve the permission from the phone endpoint
            (let [r (api-post port (str "/api/permissions/" perm-id) {:optionId "allow_once"})]
              (is (= 200 (:status r))))

            ;; Expect permission_resolved and turn_finished
            (is (some? (wait-for #(= "permission_resolved" (:event %)))))
            (let [done-ev (wait-for #(= "turn_finished" (:event %)))]
              (is (some? done-ev))
              (is (= "end_turn" (get-in done-ev [:data :stopReason]))))

            ;; Verify session state captured the permission outcome
            (let [s (json/parse-string (:body (api-get port "/api/sessions/s-1")) true)
                  last-agent (last (filter #(= "agent" (:kind %)) (:items s)))]
              (is (str/includes? (:text last-agent) "Permission result: allow_once"))))

          ;; Verify session/cancel interrupts an in-flight turn
          (reset! events [])
          (is (= 202 (:status (api-post port "/api/sessions/s-1/prompt" {:text "SLOW"}))))
          (Thread/sleep 100)
          (is (= 200 (:status (api-post port "/api/sessions/s-1/cancel" {}))))
          (let [done-ev (wait-for #(= "turn_finished" (:event %)))]
            (is (= "cancelled" (get-in done-ev [:data :stopReason]))))
          (finally
            (p/destroy-tree sse-proc)
            (future-cancel reader-fut))))
      (finally
        (stop!)))))
