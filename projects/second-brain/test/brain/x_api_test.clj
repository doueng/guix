(ns brain.x-api-test
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [brain.x-api :as x-api]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [org.httpkit.server :as server])
  (:import (java.net ServerSocket URLDecoder)))

(deftest pkce-challenge
  ;; RFC 7636, appendix B.
  (is (= "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
         (x-api/challenge "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))))

(deftest env-file
  (is (= {"X_CLIENT_ID" "abc==" "X_CLIENT_SECRET" "s p" "EMPTY" ""}
         (x-api/parse-env "# X app\nX_CLIENT_ID=abc==\n\n export X_CLIENT_SECRET = \"s p\" \nEMPTY=\nnot a line")))
  (is (= {} (x-api/parse-env nil))))

(deftest token-expiry
  (doseq [[expires-at stale] [[1059 true] [1060 true] [1061 false] [nil true]]]
    (is (= stale (x-api/stale? {:expires_at expires-at} 1000)) (pr-str expires-at))))

;; PROPS_N cases (default 300) from PROPS_SEED (default 933).
(def props-n (parse-long (or (System/getenv "PROPS_N") "300")))
(def props-seed (parse-long (or (System/getenv "PROPS_SEED") "933")))

(defn- pager
  "X's side: serves TIMELINE (ids, newest first) SIZE at a time and counts reads."
  [timeline size reads]
  (fn [token]
    (swap! reads inc)
    (let [from (if token (parse-long token) 0)
          ids (take size (drop from timeline))
          more (+ from size)]
      (cond-> {:meta {:result_count (count ids)}}
        (seq ids) (assoc :data (for [id ids] {:id id})
                         :includes {:users [{:id "u"}] :tweets [{:id (str "q" (first ids))}]})
        (< more (count timeline)) (assoc-in [:meta :next_token] (str more))))))

(def gen-step
  (gen/frequency [[5 (gen/tuple (gen/return :bookmark) (gen/choose 1 12))]
                  [2 (gen/tuple (gen/return :remove) (gen/choose 0 20))]
                  [5 (gen/tuple (gen/return :poll) (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]]))]
                  [1 (gen/tuple (gen/return :full) (gen/return true))]]))

(deftest polls-deliver-each-bookmark-once-and-stop-early
  (let [reached (atom {})
        reach! (fn [label hit?] (when hit? (swap! reached update label (fnil inc 0))))
        result
        (tc/quick-check
         props-n
         (prop/for-all [size (gen/choose 1 6)
                        steps (gen/vector gen-step 1 14)]
           (loop [[[op arg] & more :as steps] steps, timeline [], next-id 1, seen #{}]
             (case (if (seq steps) op :end)
               :end true
               :bookmark (let [ids (map str (range next-id (+ next-id arg)))]
                           (recur more (vec (concat (reverse ids) timeline)) (+ next-id arg) seen))
               :remove (recur more (into (subvec timeline 0 (min arg (count timeline)))
                                         (drop (inc arg) timeline)) next-id seen)
               (:poll :full)
               (let [reads (atom 0)
                     full? (= op :full)
                     got (map :id (:data (x-api/pull (pager timeline size reads) seen full?)))
                     fresh (remove seen timeline)
                     pages (max 1 (long (Math/ceil (/ (count timeline) (double size)))))]
                 (reach! :several-new-pages (and (seq seen) (> (count fresh) size)))
                 (reach! :nothing-new (and (seq seen) (empty? fresh) (seq timeline)))
                 (reach! :stopped-early (and (not full?) (< @reads pages)))
                 (reach! :push-failed (and (not arg) (seq fresh)))
                 (if (and (= got (if full? timeline fresh))
                          (if full? (= pages @reads) (<= @reads (inc (quot (count fresh) size)))))
                   (recur more timeline next-id (if arg (into seen got) seen))
                   false)))))
         :seed props-seed)]
    (is (:pass? result) (pr-str (select-keys result [:seed :shrunk :fail])))
    (is (= #{:several-new-pages :nothing-new :stopped-early :push-failed} (set (keys @reached))))))

(defn- form [s]
  (into {} (for [pair (str/split (str s) #"&") :let [[k v] (str/split pair #"=" 2)]]
             [k (URLDecoder/decode (str v) "UTF-8")])))

(defn- fake-x
  "X as the RFCs and its docs describe it: a code works once and only with the
  verifier behind its challenge, and a refresh token works once. STATE holds
  :expires-in, :status (to fail bookmark reads) and the ids in :timeline."
  [state]
  (fn [{:keys [uri query-string headers body]}]
    (let [query (form query-string)
          json-answer (fn [status data] {:status status :headers {"Content-Type" "application/json"}
                                         :body (json/generate-string data)})
          issue! (fn [] (let [n (:issued (swap! state update :issued (fnil inc 0)))]
                          (swap! state assoc :access (str "access-" n) :refresh (str "refresh-" n))
                          (json-answer 200 {:token_type "bearer" :expires_in (:expires-in @state)
                                            :access_token (:access @state) :refresh_token (:refresh @state)})))
          signed-in? (= (str "Bearer " (:access @state)) (get headers "authorization"))]
      (case uri
        "/authorize" (do (swap! state assoc :challenge (query "code_challenge") :scope (query "scope"))
                         {:status 302 :headers {"Location" (str (query "redirect_uri") "?code=c0de&state=" (query "state"))}})
        "/2/oauth2/token"
        (let [{:strs [grant_type code code_verifier refresh_token client_id]} (form (slurp body))]
          (swap! state assoc :client [client_id (get headers "authorization")])
          (cond
            (and (= grant_type "authorization_code") (= code "c0de") (:challenge @state)
                 (= (:challenge @state) (x-api/challenge code_verifier)))
            (do (swap! state dissoc :challenge) (issue!))
            (and (= grant_type "refresh_token") (= refresh_token (:refresh @state))) (issue!)
            :else (json-answer 400 {:error "invalid_grant"})))
        "/2/users/me" (if signed-in? (json-answer 200 {:data {:id "42" :username "me"}}) (json-answer 401 {}))
        "/2/users/42/bookmarks"
        (cond (not signed-in?) (json-answer 401 {})
              (:status @state) (json-answer (:status @state) {:title "no"})
              :else (do (swap! state update :queries (fnil conj []) query)
                        (json-answer 200 ((pager (:timeline @state) 2 (atom 0)) (query "pagination_token")))))
        {:status 404}))))

(defn- free-port [] (with-open [s (ServerSocket. 0)] (.getLocalPort s)))

(defn- with-fake-x [state f]
  (let [stop (server/run-server (fake-x state) {:ip "127.0.0.1" :port 0})
        base (str "http://127.0.0.1:" (:local-port (meta stop)))
        dir (fs/create-temp-dir {:prefix "x-api-test"})]
    (try (f {:client-id "id" :redirect-uri (str "http://127.0.0.1:" (free-port) "/callback")
             :state-dir (str (fs/path dir "state")) :authorize-url (str base "/authorize") :api (str base "/2")})
         (finally (stop) (fs/delete-tree dir)))))

(deftest sign-in-then-poll
  (let [state (atom {:expires-in 7200 :timeline ["5" "4" "3" "2" "1"]})
        pushed (atom [])
        push! (fn [ok?] (fn [text] (swap! pushed conj (map :id (:data (json/parse-string text true)))) ok?))]
    (with-fake-x state
      (fn [{:keys [redirect-uri state-dir] :as cfg}]
        (is (= [:not-set-up 0] (x-api/sync! cfg false (push! true))))
        (x-api/sign-in! cfg
                        (fn [url]
                          (is (= 400 (:status (http/get (str redirect-uri "?code=evil&state=guess") {:throw false})))
                              "a callback with another state is refused and does not end the wait")
                          (is (= 200 (:status (http/get url)))))
                        10000)
        (is (= x-api/scopes (:scope @state)))
        (is (= ["id" nil] (:client @state)) "an app without a secret names itself in the form")
        (is (= {:access_token "access-1" :refresh_token "refresh-1" :user_id "42" :username "me"}
               (dissoc (x-api/load-tokens cfg) :expires_at)))
        (is (= [:push-failed 5] (x-api/sync! cfg false (push! false))))
        (is (= #{} (x-api/seen-ids cfg)) "a failed push marks nothing")
        (is (= [:pushed 5] (x-api/sync! cfg false (push! true))))
        (is (= "100" (get (first (:queries @state)) "max_results")))
        (is (= [:nothing-new 0] (x-api/sync! cfg false (push! true))))
        (is (= 1 (:issued @state)) "a token with time left is not renewed")

        (swap! state assoc :expires-in 30 :timeline ["6" "5" "4" "3" "2" "1"])
        (let [file (str state-dir "/tokens.json")]
          (spit file (json/generate-string (assoc (x-api/load-tokens cfg) :expires_at 0))))
        (is (= [:pushed 1] (x-api/sync! cfg false (push! true))))
        (is (= [:nothing-new 0] (x-api/sync! (assoc cfg :client-secret "s:1") false (push! true)))
            "the renewed refresh token was kept, since X takes each one once")
        (is (= [nil "Basic aWQ6cyUzQTE="] (:client @state)) "an app with a secret proves itself in the header")
        (is (= ["42" "me"] ((juxt :user_id :username) (x-api/load-tokens cfg))))
        (is (= [:pushed 6] (x-api/sync! cfg true (push! true))))
        (is (= [["5" "4" "3" "2" "1"] ["5" "4" "3" "2" "1"] ["6"] ["6" "5" "4" "3" "2" "1"]] @pushed))

        (swap! state assoc :status 429)
        (is (= 429 (try (x-api/sync! cfg false (push! true)) (catch Exception e (:status (ex-data e))))))
        (is (= ["rwx------" "rw-------" "rw-------"]
               (map #(fs/posix->str (fs/posix-file-permissions %))
                    [state-dir (str state-dir "/tokens.json") (str state-dir "/seen-ids.json")])))
        (is (= #{"tokens.json" "seen-ids.json"} (set (map fs/file-name (fs/list-dir state-dir))))
            "no temporary copy of a token is left behind")))))
