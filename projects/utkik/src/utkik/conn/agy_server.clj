(ns utkik.conn.agy-server
  "A client for the ConversationService of a running agy (Connect HTTP+JSON,
  documented in agy's builtin `conversations` skill), and the quota `agy usage`
  reports. Nothing here holds state or starts a server; the agy-server Shepherd
  service runs the shared one.

  Every call returns {:ok value} or {:error code :message str}. The code is
  Connect's (:not-found, :invalid-argument, :unauthenticated, ...) or one of
  :no-server, :unreachable (nothing was sent), :timeout and :disconnected (the
  server may have acted), and :bad-response."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.io IOException]
           [java.net ConnectException]
           [java.time OffsetDateTime]))

(defn- fail [code & message] {:error code :message (apply str message)})

(defn- parse-json [s] (try (json/parse-string s true) (catch Exception _ nil)))

(defn- epoch-ms [s]
  (try (.toEpochMilli (.toInstant (OffsetDateTime/parse s))) (catch Exception _ nil)))

;; Discovery

(defn app-dir [] (str (fs/path (System/getProperty "user.home") ".gemini" "antigravity-cli")))

(defn- advertised
  "The endpoint in the cli-server.json a shared server writes under DIR, nil
  when there is none or its process is gone."
  [dir]
  (let [f (fs/path dir "daemon" "cli-server.json")
        {:keys [pid port csrfToken]} (try (parse-json (slurp (str f))) (catch IOException _ nil))]
    (when (and (pos-int? pid) (pos-int? port) (string? csrfToken) (fs/exists? (str "/proc/" pid)))
      {:address (str "127.0.0.1:" port) :token csrfToken :source :shared-server})))

(defn discover
  "The agy server to talk to: {:ok {:address \"host:port\" :token :source}}.
  ANTIGRAVITY_LS_ADDRESS with ANTIGRAVITY_CSRF_TOKEN, which agy gives the
  commands it runs, wins over the shared server. Look again after
  :unreachable or :unauthenticated: a restarted server has a new port and
  token."
  ([] (discover {}))
  ([{:keys [env dir] :or {env (System/getenv) dir (app-dir)}}]
   (let [address (get env "ANTIGRAVITY_LS_ADDRESS")
         token (get env "ANTIGRAVITY_CSRF_TOKEN")]
     (if-let [e (if (or (str/blank? address) (str/blank? token))
                  (advertised dir)
                  {:address address :token token :source :env})]
       {:ok e}
       (fail :no-server "no agy server is running (herd status agy-server)")))))

;; Wire

(def ^:private create-fields
  {:project-id :projectId :environment-id :environmentId :title :title
   :tags :tags :model :model :prompt :prompt})

(def ^:private list-fields
  {:page-size :pageSize :page-token :pageToken :project-id :projectId
   :parent-id :parentConversationId :tags :tags :include-archived :includeArchived})

(def ^:private annotation-fields
  {:title :title :tags :tags :archived :archived :pinned :pinned
   :starred :starred :group-id :conversationGroupId})

(defn- encode
  "{:ok M in wire names}, leaving out nils. The server ignores a field it does
  not know, so a misspelt key is refused here."
  [fields m]
  (if-let [unknown (seq (remove fields (keys m)))]
    (fail :invalid-argument "unknown keys " (str/join " " unknown))
    {:ok (into {} (for [[k v] m :when (some? v)] [(fields k) v]))}))

(def ^:private run-states
  {"RUN_STATE_IDLE" :idle "RUN_STATE_RUNNING" :running "RUN_STATE_CANCELLING" :cancelling})

(defn- conversation
  "proto3 JSON leaves out false and empty values, so those are filled in. An
  absent or new run state is :unknown, never :idle. :tags are those given at
  creation, which list-conversations filters on; [:annotations :tags] are the
  user's."
  [{:keys [id metadata annotations state]}]
  {:id id
   :run-state (get run-states (:runState state) :unknown)
   :summary (:summary state)
   :created-at (epoch-ms (:createTime metadata))
   :updated-at (epoch-ms (:updateTime state))
   :project-id (:projectId metadata)
   :environment-id (:environmentId metadata)
   :parent-id (not-empty (:parentConversationId metadata))
   :root-id (:rootConversationId metadata)
   :tags (vec (:tags metadata))
   :annotations (merge {:title nil :tags [] :archived false :pinned false :starred false :group-id nil}
                       (set/rename-keys (select-keys annotations (vals annotation-fields))
                                        (set/map-invert annotation-fields)))})

(defn- decode-response [{:keys [status body]}]
  (let [m (parse-json body)]
    (cond
      (and (= 200 status) (map? m)) {:ok m}
      (and (not= 200 status) (string? (:code m))) (fail (keyword (str/replace (:code m) "_" "-")) (:message m))
      ;; The hub answers an unknown path with its web page and a 200.
      :else (fail :bad-response "HTTP " status " without a Connect JSON body"))))

(defn- call! [{:keys [address token timeout-ms] :or {timeout-ms 10000}} method body]
  ;; snabb's HttpClient accepts a :timeout and ignores it, so the deadline is
  ;; kept here: an agy that hangs must not hang utkik.
  (let [f (future
            (try
              (decode-response
               (http/post (str "http://" address "/product.v1.ConversationService/" method)
                          {:headers {"Content-Type" "application/json"
                                     "Connect-Protocol-Version" "1"
                                     "x-antigravity-csrf-token" token}
                           :body (json/generate-string body)
                           :throw false}))
              (catch ConnectException _ (fail :unreachable "nothing listens on " address))
              (catch IOException e (fail :disconnected method ": " (ex-message e)))))]
    (or (deref f timeout-ms nil)
        (do (future-cancel f)
            (fail :timeout method " had no answer in " timeout-ms " ms")))))

(defn- then [r f] (if (:error r) r (f (:ok r))))

(defn- ->conversation [m]
  (if (string? (:id m)) {:ok (conversation m)} (fail :bad-response "the answer has no conversation id")))

;; ConversationService. ENDPOINT is discover's :ok, with an optional :timeout-ms.

(defn create-conversation!
  "Creates a conversation from {:title :prompt :model :tags :project-id
  :environment-id}, all optional; PROMPT is a string and starts a turn."
  [endpoint opts]
  (-> (encode create-fields opts)
      (then #(call! endpoint "CreateConversation"
                    (cond-> % (:prompt %) (update :prompt (fn [text] [{:text text}])))))
      (then #(->conversation (:conversation %)))))

(defn list-conversations
  "One page, latest first: {:ok {:conversations [...] :next-page-token}}, the
  token nil on the last page. OPTS: :page-size :page-token :project-id :tags
  :include-archived :parent-id. Children are listed only for their :parent-id;
  \"\" asks for those without a parent."
  [endpoint opts]
  (-> (encode list-fields opts)
      (then #(call! endpoint "ListConversations" %))
      (then (fn [{:keys [conversations nextPageToken]}]
              {:ok {:conversations (mapv conversation conversations)
                    :next-page-token (not-empty nextPageToken)}}))))

(defn get-conversation [endpoint id]
  (then (call! endpoint "GetConversation" {:conversationId id}) ->conversation))

(defn update-conversation!
  "Sets ANNOTATIONS, any of :title :tags :archived :pinned :starred :group-id
  (\"\" leaves the group), and keeps the rest. Returns the conversation."
  [endpoint id annotations]
  (if (and (some? (:tags annotations)) (empty? (:tags annotations)))
    (fail :invalid-argument "agy keeps the old tags when given none, so tags cannot be cleared")
    (-> (encode annotation-fields annotations)
        (then #(call! endpoint "UpdateConversation" {:conversationId id :annotations %}))
        (then ->conversation))))

(defn delete-conversation!
  "Deletes the conversation and its contents for good. {:ok {}}."
  [endpoint id]
  (call! endpoint "DeleteConversation" {:conversationId id}))

;; Quota

(def ^:private pools {"gemini" :gemini "3p" :claude-gpt})
(def ^:private windows {"5h" :five-hour "weekly" :weekly})

(defn- bucket
  "A disabled bucket reports a remaining_fraction of 1 that means nothing, so
  it carries no :remaining-pct."
  [{:keys [disabled remaining_fraction reset_time]}]
  (cond
    disabled {:disabled true}
    (number? remaining_fraction) {:disabled false
                                  :remaining-pct (* 100.0 remaining_fraction)
                                  :resets-at (epoch-ms reset_time)}))

(defn parse-usage
  "The quota in what `agy usage --json` printed: {:ok {:gemini {:five-hour B
  :weekly B} :claude-gpt {...}}}, B {:disabled false :remaining-pct 0.0-100.0
  :resets-at epoch-ms-or-nil} or {:disabled true}. A bucket agy did not report
  is absent: its quota is unknown, neither spent nor free."
  [out]
  (let [found (for [g (get-in (parse-json out) [:command :data :groups])
                    b (:buckets g)
                    :let [pool (pools (first (str/split (str (:id b)) #"-")))
                          window (windows (:window b))
                          v (bucket b)]
                    :when (and pool window v)]
                [[pool window] v])]
    (if (seq found)
      {:ok (reduce (fn [m [path v]] (assoc-in m path v)) {} found)}
      (fail :bad-response "agy usage reported no known quota"))))

(defn usage!
  "Runs `agy usage --json` and parses it. It asks Google, so poll it sparingly."
  ([] (usage! {}))
  ([{:keys [argv timeout-ms] :or {argv ["agy" "usage" "--json"] timeout-ms 30000}}]
   (try
     (let [proc (p/process argv {:in "" :out :string :err :string})
           {:keys [exit out err] :as done} (deref proc timeout-ms nil)]
       (cond
         (nil? done) (do (p/destroy-tree proc) (fail :timeout "agy usage had no answer in " timeout-ms " ms"))
         (zero? exit) (parse-usage out)
         :else (fail :usage-failed (str/trim err))))
     (catch IOException e (fail :usage-failed (ex-message e))))))
