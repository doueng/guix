(ns brain.x-api
  "The official X API v2, for the person's own bookmarks: signing in (OAuth 2.0
  with PKCE), keeping the token fresh, and reading only the pages that hold
  something new, because every post read is billed. brain.x turns the result
  into saves."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server])
  (:import (java.net URI URLDecoder URLEncoder)
           (java.security MessageDigest SecureRandom)
           (java.util Base64)))

(def scopes "bookmark.read tweet.read users.read offline.access")

(defn parse-env
  "KEY=value lines as a map. Allows comments, export and quoted values."
  [text]
  (into {} (for [line (str/split-lines (str text))
                 :let [[_ k v] (re-matches #"\s*(?:export\s+)?([A-Za-z_]\w*)\s*=\s*(.*?)\s*" line)]
                 :when k]
             [k (str/replace v #"^([\"'])(.*)\1$" "$2")])))

(defn config
  "Settings from the environment, then ~/.env/x_api."
  []
  (let [home (System/getProperty "user.home")
        file (str home "/.env/x_api")
        saved (when (fs/exists? file) (parse-env (slurp file)))
        setting #(or (not-empty (System/getenv %)) (not-empty (get saved %)))]
    {:client-id (setting "X_CLIENT_ID")
     :client-secret (setting "X_CLIENT_SECRET")
     :redirect-uri (or (setting "X_REDIRECT_URI") "http://127.0.0.1:8799/callback")
     :state-dir (str home "/.local/state/second-brain-x")
     :authorize-url "https://x.com/i/oauth2/authorize"
     :api "https://api.x.com/2"}))

(defn- encode [s] (URLEncoder/encode (str s) "UTF-8"))

(defn- query-string [params]
  (str/join "&" (for [[k v] params] (str (encode k) "=" (encode v)))))

(defn- parse-query [s]
  (into {} (for [pair (str/split (str s) #"&") :when (seq pair)
                 :let [[k v] (str/split pair #"=" 2)]]
             [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (str v) "UTF-8")])))

;; State files

(defn- state-file [{:keys [state-dir]} file] (str state-dir "/" file))

(defn- write-private!
  "Replace FILE with DATA as JSON. The temporary file is private from its
  creation, so a token is never readable by others, and a crash leaves the old
  file whole: X accepts each refresh token once, so a torn file means signing
  in again."
  [{:keys [state-dir] :as cfg} file data]
  (fs/create-dirs state-dir {:posix-file-permissions "rwx------"})
  (let [tmp (fs/create-file (state-file cfg (str file "." (random-uuid)))
                            ;; Not create-temp-file until the deployed snabb has the 0600 fix.
                            {:posix-file-permissions "rw-------"})]
    (spit (str tmp) (json/generate-string data))
    (fs/move tmp (state-file cfg file) {:replace-existing true :atomic-move true})))

(defn- read-state [cfg file]
  (let [path (state-file cfg file)]
    (when (fs/exists? path) (json/parse-string (slurp path) true))))

(defn load-tokens [cfg] (read-state cfg "tokens.json"))
(defn seen-ids [cfg] (set (read-state cfg "seen-ids.json")))
(defn mark-seen! [cfg ids]
  (write-private! cfg "seen-ids.json" (sort (into (seen-ids cfg) ids))))

;; Requests

(defn- answer [what {:keys [status body]}]
  (if (= 200 status)
    (json/parse-string body true)
    (throw (ex-info (str "X refused " what ": HTTP " status " "
                         (subs (str body) 0 (min 300 (count (str body)))))
                    {:status status}))))

(defn- api-get [{:keys [api]} token path params]
  (answer path (http/get (str api path (when (seq params) (str "?" (query-string params))))
                         {:headers {"Authorization" (str "Bearer " token)}
                          :timeout 30000 :throw false})))

(defn- now [] (quot (System/currentTimeMillis) 1000))

(defn- request-tokens!
  "POST FORM to the token endpoint. An app with a secret proves itself with
  it; one without only names itself."
  [{:keys [api client-id client-secret]} form]
  (when-not client-id
    (throw (ex-info "no X client id: set X_CLIENT_ID or write X_CLIENT_ID=... to ~/.env/x_api" {})))
  (let [basic (when client-secret
                (.encodeToString (Base64/getEncoder)
                                 (.getBytes (str (encode client-id) ":" (encode client-secret)) "UTF-8")))
        r (answer "the token request"
                  (http/post (str api "/oauth2/token")
                             {:headers (cond-> {"Content-Type" "application/x-www-form-urlencoded"}
                                         basic (assoc "Authorization" (str "Basic " basic)))
                              :body (query-string (cond-> form (not basic) (assoc "client_id" client-id)))
                              :timeout 30000 :throw false}))]
    (-> (select-keys r [:access_token :refresh_token])
        (assoc :expires_at (+ (now) (or (:expires_in r) 7200))))))

(defn stale?
  "True when TOKENS have run out at epoch second AT, or will within a minute."
  [{:keys [expires_at]} at]
  (<= (or expires_at 0) (+ at 60)))

(defn- fresh-tokens! [cfg tokens]
  (if-not (stale? tokens (now))
    tokens
    (let [renewed (merge tokens (request-tokens! cfg {"grant_type" "refresh_token"
                                                      "refresh_token" (:refresh_token tokens)}))]
      (write-private! cfg "tokens.json" renewed)
      renewed)))

;; Signing in

(defn- url64 [bytes] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes))
(defn- random-text [] (url64 (let [b (byte-array 32)] (.nextBytes (SecureRandom.) b) b)))

(defn challenge
  "The PKCE S256 challenge for VERIFIER."
  [verifier]
  (url64 (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String verifier "US-ASCII"))))

(defn- callback-handler
  "Deliver the query of the one callback that carries STATE to RESULT. Any
  other request is refused and the wait goes on, so a stray page cannot end it."
  [path state result]
  (fn [{:keys [uri query-string]}]
    (let [params (parse-query query-string)]
      (if (and (= uri path) (= state (get params "state")))
        (do (deliver result params)
            {:status 200 :headers {"Content-Type" "text/plain"}
             :body "Received. You can close this tab and go back to the terminal."})
        {:status 400 :headers {"Content-Type" "text/plain"} :body "Not the expected callback."}))))

(defn sign-in!
  "Run the authorization code flow: call (show! url) with the address to open,
  wait for the callback, and write tokens.json. Returns the tokens."
  [{:keys [client-id redirect-uri authorize-url] :as cfg} show! timeout-ms]
  (when-not client-id
    (throw (ex-info "no X client id: set X_CLIENT_ID or write X_CLIENT_ID=... to ~/.env/x_api" {})))
  (let [redirect (URI. redirect-uri)
        verifier (random-text)
        state (random-text)
        result (promise)]
    (when-not (and (= "http" (.getScheme redirect)) (#{"127.0.0.1" "localhost"} (.getHost redirect))
                   (pos? (.getPort redirect)))
      (throw (ex-info (str "X_REDIRECT_URI must be http://127.0.0.1:PORT/PATH, not " redirect-uri) {})))
    (let [stop (server/run-server (callback-handler (.getPath redirect) state result)
                                  {:ip "127.0.0.1" :port (.getPort redirect)})]
      (try
        (show! (str authorize-url "?"
                    (query-string [["response_type" "code"] ["client_id" client-id]
                                   ["redirect_uri" redirect-uri] ["scope" scopes] ["state" state]
                                   ["code_challenge" (challenge verifier)]
                                   ["code_challenge_method" "S256"]])))
        (let [{code "code" error "error"} (deref result timeout-ms {"error" "timed out"})]
          (when-not (seq code) (throw (ex-info (str "X sign-in failed: " (or error "no code")) {})))
          (let [tokens (request-tokens! cfg {"grant_type" "authorization_code" "code" code
                                             "redirect_uri" redirect-uri "code_verifier" verifier})
                me (:data (api-get cfg (:access_token tokens) "/users/me" nil))
                tokens (assoc tokens :user_id (:id me) :username (:username me))]
            (write-private! cfg "tokens.json" tokens)
            tokens))
        ;; The grace period lets the browser receive its page.
        (finally (stop :timeout 500))))))

;; Bookmarks

(def ^:private bookmark-params
  {"max_results" 100
   "tweet.fields" "created_at,author_id,conversation_id,entities,note_tweet,referenced_tweets,public_metrics"
   "expansions" "author_id,referenced_tweets.id,referenced_tweets.id.author_id"
   "user.fields" "username,name"})

(defn pull
  "Read bookmark pages, newest first, with (page! pagination-token), and return
  one response that holds the posts not in SEEN. Reading stops after the first
  page with a seen post, since what follows was read before. The exception is
  a seen post that was removed and bookmarked again: it can hide new ones a
  page or more below it. FULL? reads every page and returns every post."
  [page! seen full?]
  (loop [token nil pages []]
    (let [{:keys [data meta] :as page} (page! token)
          pages (conj pages page)]
      (if-let [token (when (or full? (not-any? (comp seen :id) data)) (:next_token meta))]
        (recur token pages)
        {:data (cond->> (distinct (mapcat :data pages)) (not full?) (remove (comp seen :id)))
         :includes {:tweets (distinct (mapcat (comp :tweets :includes) pages))
                    :users (distinct (mapcat (comp :users :includes) pages))}}))))

(defn sync!
  "Read new bookmarks and hand them to (push! json), which returns true when
  they were stored. Posts count as seen only after that, so a failed read or
  push loses nothing. Returns [outcome post-count]."
  [cfg full? push!]
  (if-let [tokens (load-tokens cfg)]
    (let [{:keys [user_id access_token]} (fresh-tokens! cfg tokens)
          page! (fn [token]
                  (api-get cfg access_token (str "/users/" user_id "/bookmarks")
                           (cond-> bookmark-params token (assoc "pagination_token" token))))
          {:keys [data] :as found} (pull page! (seen-ids cfg) full?)]
      (cond
        (empty? data) [:nothing-new 0]
        (push! (json/generate-string found)) (do (mark-seen! cfg (map :id data)) [:pushed (count data)])
        :else [:push-failed (count data)]))
    [:not-set-up 0]))
