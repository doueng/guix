(ns utkik.agy-server-test
  "The agy server client over real loopback HTTP, against a stub that keeps the
  rules agy 1.6.1's own ConversationService showed: proto3 JSON without empty
  values, archived and child conversations hidden by default, a tag filter on
  the creation tags, and an empty tag list that changes nothing. The tables
  below hold bodies agy really answered. No agy runs and ~/.gemini is not read."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [org.httpkit.server :as httpkit]
            [utkik.conn.agy-server :as agy]
            [utkik.props :as props])
  (:import [java.net ServerSocket]))

(def token "tok-1")

(defn with-stub
  "Calls F with the endpoint of a loopback server answering with HANDLER."
  [handler f]
  (let [s (httpkit/run-server handler {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    (try (f {:address (str "127.0.0.1:" (httpkit/server-port s)) :token token})
         (finally @(httpkit/server-stop! s {:timeout 0})))))

;; agy drops the fields it does not know without a word.
(def ^:private annotation-names ["title" "tags" "archived" "pinned" "starred" "conversationGroupId"])

;; The stub agy: STATE is {:n count :convs {id wire-conversation}}, wire maps
;; with string keys.

(defn- prune
  "M as proto3 JSON writes it: no empty values, but for the KEEP fields, which
  have presence."
  [keep m]
  (into {} (remove (fn [[k v]] (and (not (keep k)) (contains? #{nil "" false [] {}} v)))) m))

(defn- wire [c]
  (-> c (update "metadata" #(prune #{} %)) (update "annotations" #(prune #{"title" "archived" "pinned" "starred"} %))))

(defn- answer [status m] {:status status :headers {"Content-Type" "application/json"} :body (json/generate-string m)})
(defn- refuse [status code] (answer status {"code" code "message" (str code ": refused")}))

(defn- listed [state {:strs [tags includeArchived parentConversationId]}]
  (->> (vals (:convs state))
       (filter #(= (or parentConversationId "") (get-in % ["metadata" "parentConversationId"] "")))
       (filter #(or includeArchived (not (get-in % ["annotations" "archived"]))))
       (filter #(every? (set (get-in % ["metadata" "tags"])) tags))
       (sort-by #(get % "n") >)))

(defn- stub-method [state method {:strs [conversationId annotations] :as body}]
  (let [found (get-in @state [:convs conversationId])]
    (case method
      "CreateConversation"
      (let [n (:n (swap! state update :n inc))
            c {"id" (str "c" n) "n" n
               "metadata" {"tags" (body "tags") "createTime" "2026-12-25T11:55:19.989376781Z"}
               "annotations" {"title" (body "title")}
               "state" {"runState" (if (get-in body ["prompt" 0 "text"]) "RUN_STATE_RUNNING" "RUN_STATE_IDLE")}}]
        (swap! state assoc-in [:convs (c "id")] c)
        (answer 200 {"conversation" (wire c)}))

      "ListConversations"
      (let [size (get body "pageSize" 50)
            from (parse-long (get body "pageToken" "0"))
            cs (drop from (listed @state body))]
        (answer 200 (prune #{} {"conversations" (mapv wire (take size cs))
                                "nextPageToken" (when (> (count cs) size) (str (+ from size)))})))

      (cond
        (nil? found) (refuse 404 "not_found")
        (= "GetConversation" method) (answer 200 (wire found))
        (= "DeleteConversation" method) (do (swap! state update :convs dissoc conversationId) (answer 200 {}))
        (= "UpdateConversation" method)
        (answer 200 (wire (get-in (swap! state update-in [:convs conversationId "annotations"] merge
                                         (cond-> (select-keys annotations annotation-names)
                                           (empty? (annotations "tags")) (dissoc "tags")))
                                  [:convs conversationId])))))))

(defn stub-agy
  "The handler of a stub agy whose conversations are STATE."
  [state]
  (fn [{:keys [uri headers body request-method]}]
    (let [method (second (re-matches #"/product\.v1\.ConversationService/(\w+)" uri))]
      (cond
        (not= token (headers "x-antigravity-csrf-token")) (refuse 401 "unauthenticated")
        (not= [:post "application/json" "1"]
              [request-method (headers "content-type") (headers "connect-protocol-version")]) (refuse 415 "unknown")
        :else (stub-method state method (json/parse-string (slurp body)))))))

;; The promise: a sequence of calls leaves agy with what the caller asked for,
;; and the client shows it. The model is a map id -> what a reader should see.

(def ^:private gen-title (gen/one-of [(gen/elements ["" "Åäö 🎁" "a\"b\\c\nd"]) gen/string]))
(def ^:private gen-tags (gen/vector-distinct (gen/elements ["a" "b" "å"]) {:min-elements 1 :max-elements 3}))

(def ^:private gen-annotations
  (gen/let [all (gen/hash-map :title gen-title :tags gen-tags :archived gen/boolean :pinned gen/boolean
                              :starred gen/boolean :group-id (gen/elements ["" "g1"]))
            given (gen/vector gen/boolean (count all))]
    (into {} (keep (fn [[kv given?]] (when given? kv))) (map vector all given))))

;; Mostly the first few, so one conversation gets several updates. An index past
;; the live conversations names a missing one.
(def ^:private gen-target (gen/frequency [[4 (gen/choose 0 1)] [1 (gen/choose 0 6)]]))

(def ^:private command-gens
  {:create (gen/let [title gen-title tags gen-tags prompt (gen/elements [nil "go"])]
             [:create {:title title :tags tags :prompt prompt}])
   :update (gen/tuple (gen/return :update) gen-target
                      (gen/one-of [gen-annotations (gen/hash-map :group-id (gen/elements ["" "g1"]))]))
   :delete (gen/tuple (gen/return :delete) gen-target)
   :list (gen/let [size (gen/choose 1 3) archived gen/boolean tags (gen/one-of [(gen/return nil) gen-tags])]
           [:list {:page-size size :include-archived archived :tags tags}])})

(def ^:private gen-commands
  (gen/let [active (gen/set (gen/elements [:update :delete :list]) {:min-elements 2})
            start (gen/vector (command-gens :create) 0 3)
            weights (gen/vector (gen/choose 1 6) 3)
            n (gen/elements [1 5 30 60])]
    (gen/fmap #(into start %)
              (gen/vector (gen/frequency (cons [1 (command-gens :create)] (map (fn [w k] [w (command-gens k)]) weights active))) n))))

(defn- seen [c] (select-keys c [:run-state :tags :annotations]))

(defn- all-pages [endpoint opts]
  (loop [token nil acc []]
    (let [{:keys [ok] :as r} (agy/list-conversations endpoint (assoc opts :page-token token))
          acc (into acc (map :id) (:conversations ok))]
      (cond (:error r) r
            (:next-page-token ok) (do (props/reached! :second-page) (recur (:next-page-token ok) acc))
            :else acc))))

(defn- step
  "Runs COMMAND, returns [model' agreed?]."
  [endpoint {:keys [ids convs] :as model} [op a b]]
  (let [id (when (int? a) (get ids a "missing"))]
    (case op
      :create
      (let [{:keys [ok]} (agy/create-conversation! endpoint a)
            want {:run-state (if (:prompt a) :running :idle) :tags (:tags a)
                  :annotations {:title (:title a) :tags [] :archived false :pinned false :starred false :group-id nil}}]
        (when (:prompt a) (props/reached! :running))
        [(-> model (update :ids conj (:id ok)) (assoc-in [:convs (:id ok)] want)) (= want (seen ok))])

      :update
      (let [r (agy/update-conversation! endpoint id b)]
        (if-let [old (convs id)]
          (let [want (update old :annotations #(cond-> (merge % b) (= "" (:group-id b)) (assoc :group-id nil)))]
            (when (and (get-in old [:annotations :group-id]) (= "" (:group-id b))) (props/reached! :left-group))
            [(assoc-in model [:convs id] want) (= want (seen (:ok r)))])
          (do (props/reached! :missing) [model (= :not-found (:error r))])))

      :delete
      (let [r (agy/delete-conversation! endpoint id)
            gone (agy/get-conversation endpoint id)]
        [(update model :convs dissoc id)
         (and (= (if (convs id) {:ok {}} :not-found) (if (convs id) r (:error r))) (= :not-found (:error gone)))])

      :list
      (let [shown? (fn [i] (when-let [c (convs i)]
                             (and (or (:include-archived a) (not (get-in c [:annotations :archived])))
                                  (every? (set (:tags c)) (:tags a)))))]
        (when (and (not (:include-archived a)) (some #(get-in % [:annotations :archived]) (vals convs)))
          (props/reached! :archived-hidden))
        [model (= (filterv shown? (rseq ids)) (all-pages endpoint a))]))))

(deftest calls-do-what-they-say
  (let [state (atom nil)]
    (with-stub (stub-agy state)
      (fn [endpoint]
        (props/check "agy ConversationService calls" 100 [:second-page :running :left-group :missing :archived-hidden]
          (prop/for-all [commands gen-commands]
            (reset! state {:n 0 :convs {}})
            (loop [model {:ids [] :convs {}} [c & more] commands]
              (if (nil? c)
                (every? (fn [[id want]] (= want (seen (:ok (agy/get-conversation endpoint id))))) (:convs model))
                (let [[model' agreed?] (step endpoint model c)]
                  (if agreed? (recur model' more) (throw (ex-info "client and model disagree" {:command c :model model}))))))))))))

(deftest lineage-and-run-state
  (let [child {:id "k" :metadata {:parentConversationId "p" :rootConversationId "r"}}]
    (doseq [[wire want] [["RUN_STATE_IDLE" :idle] ["RUN_STATE_RUNNING" :running] ["RUN_STATE_CANCELLING" :cancelling]
                         ["RUN_STATE_UNSPECIFIED" :unknown] [nil :unknown] [7 :unknown]]]
      (with-stub (constantly (answer 200 (assoc child :state {:runState wire :updateTime "2026-12-25T11:55:20Z"})))
        #(is (= {:run-state want :parent-id "p" :root-id "r" :updated-at 1798199720000}
                (select-keys (:ok (agy/get-conversation % "k")) [:run-state :parent-id :root-id :updated-at])))))))

(deftest refusals
  (doseq [[why response code]
          [["a wrong token" {:status 401 :body "{\"code\":\"unauthenticated\",\"message\":\"unauthenticated: invalid CSRF token\"}"} :unauthenticated]
           ["a bad request" {:status 400 :body "{\"code\":\"invalid_argument\",\"message\":\"invalid_argument: conversation_id is required\"}"} :invalid-argument]
           ["a path agy lacks" {:status 404 :body "404 page not found\n"} :bad-response]
           ["the hub's web page" {:status 200 :body "<!doctype html>\n<html lang=\"en\">"} :bad-response]
           ["no conversation in the answer" {:status 200 :body "{}"} :bad-response]
           ["an empty body" {:status 200 :body ""} :bad-response]
           ["an error without a code" {:status 500 :body "{\"message\":\"x\"}"} :bad-response]]]
    (testing why
      (with-stub (constantly response)
        #(let [r (agy/get-conversation % "c1")]
           (is (= code (:error r)))
           (is (string? (:message r)))))))
  (testing "what agy would ignore without a word is refused before it is sent"
    (let [nowhere {:address "127.0.0.1:1" :token token}]
      (is (= :invalid-argument (:error (agy/update-conversation! nowhere "c1" {:archive true}))))
      (is (= :invalid-argument (:error (agy/update-conversation! nowhere "c1" {:tags []}))))
      (is (= :invalid-argument (:error (agy/list-conversations nowhere {:archived true})))))))

(deftest a-server-that-goes-away
  (testing "nothing listens"
    (let [port (with-open [s (ServerSocket. 0)] (.getLocalPort s))]
      (is (= :unreachable (:error (agy/get-conversation {:address (str "127.0.0.1:" port) :token token} "c1"))))))
  (testing "it accepts and never answers"
    (with-open [s (ServerSocket. 0)]
      (is (= :timeout (:error (agy/get-conversation {:address (str "127.0.0.1:" (.getLocalPort s)) :token token :timeout-ms 200} "c1"))))))
  (testing "it closes the connection instead of answering"
    (with-open [s (ServerSocket. 0)]
      (let [closer (future (with-open [c (.accept s)] (.read (.getInputStream c))))]
        (is (= :disconnected (:error (agy/create-conversation! {:address (str "127.0.0.1:" (.getLocalPort s)) :token token} {}))))
        @closer))))

(deftest discovery
  (let [dir (str (fs/create-temp-dir {:prefix "utkik-agy-server"}))
        env {"ANTIGRAVITY_LS_ADDRESS" "127.0.0.1:44333" "ANTIGRAVITY_CSRF_TOKEN" "env-tok"}
        advertise! (fn [text] (fs/create-dirs (fs/path dir "daemon")) (spit (str (fs/path dir "daemon" "cli-server.json")) text))
        found (fn [env] (let [r (agy/discover {:env env :dir dir})] (or (:error r) ((juxt :source :address :token) (:ok r)))))
        ad {:schemaVersion 1 :pid (.pid (java.lang.ProcessHandle/current)) :port 5387 :csrfToken "disk-tok" :startedAt "2026-12-25T11:55:19Z"}
        dead (let [proc (p/process ["true"])] @proc (.pid (:proc proc)))]
    (is (= :no-server (found {})) "no file")
    (advertise! (json/generate-string ad))
    (is (= [:shared-server "127.0.0.1:5387" "disk-tok"] (found {})))
    (is (= [:env "127.0.0.1:44333" "env-tok"] (found env)))
    (is (= [:shared-server "127.0.0.1:5387" "disk-tok"] (found (dissoc env "ANTIGRAVITY_CSRF_TOKEN"))) "an address without its token")
    (doseq [[why text] {"a server that died" (json/generate-string (assoc ad :pid dead))
                        "no token" (json/generate-string (dissoc ad :csrfToken))
                        "cut short" (subs (json/generate-string ad) 0 20)
                        "empty" ""}]
      (advertise! text)
      (is (= :no-server (found {})) why))
    (fs/delete-tree dir)))

(def ^:private real-usage
  "What agy 1.6.1 printed on 2026-12-25, descriptions cut."
  "{\"conversation_id\":\"\",\"status\":\"SUCCESS\",\"command\":{\"name\":\"usage\",\"data\":{\"groups\":[{\"name\":\"Gemini Models\",\"buckets\":[{\"id\":\"gemini-weekly\",\"window\":\"weekly\",\"remaining_fraction\":0.75,\"reset_time\":\"2026-12-30T19:25:27Z\"},{\"id\":\"gemini-5h\",\"window\":\"5h\",\"remaining_fraction\":0.5,\"reset_time\":\"2026-12-25T16:16:51Z\"}]},{\"name\":\"Claude and GPT models\",\"buckets\":[{\"id\":\"3p-weekly\",\"window\":\"weekly\",\"remaining_fraction\":0,\"reset_time\":\"2026-12-28T15:58:42Z\"},{\"id\":\"3p-5h\",\"window\":\"5h\",\"disabled\":true,\"remaining_fraction\":1}]}]}}}")

(deftest usage-quota
  (is (= {:gemini {:weekly {:disabled false :remaining-pct 75.0 :resets-at 1798658727000}
                   :five-hour {:disabled false :remaining-pct 50.0 :resets-at 1798215411000}}
          :claude-gpt {:weekly {:disabled false :remaining-pct 0.0 :resets-at 1798473522000}
                       :five-hour {:disabled true}}}
         (:ok (agy/parse-usage real-usage))))
  (testing "a bucket without a fraction is unknown, not spent"
    (is (= [:five-hour] (keys (:gemini (:ok (agy/parse-usage (str/replace real-usage "\"remaining_fraction\":0.75," ""))))))))
  (testing "output with no quota in it"
    (doseq [out [nil "" "Error: Please sign in" "[]" "{}" "{\"command\":{\"data\":{\"groups\":[]}}}" (subs real-usage 0 200)]]
      (is (= :bad-response (:error (agy/parse-usage out))) (pr-str out))))
  (testing "the runner, on real processes"
    (is (= (agy/parse-usage real-usage) (agy/usage! {:argv ["printf" "%s" real-usage]})))
    (is (= {:error :usage-failed :message "Error: Please sign in"}
           (agy/usage! {:argv ["sh" "-c" "echo 'Error: Please sign in' >&2; exit 1"]})))
    (is (= :usage-failed (:error (agy/usage! {:argv ["/nonexistent/agy"]}))))
    (is (= :timeout (:error (agy/usage! {:argv ["sleep" "60"] :timeout-ms 100}))))))
