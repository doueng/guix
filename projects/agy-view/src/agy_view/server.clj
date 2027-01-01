(ns agy-view.server
  "HTTP + SSE server for agy-view.

  Listens on 127.0.0.1:8768 (AGY_VIEW_PORT) and is published to the tailnet
  over HTTPS via `tailscale serve --https=8447`. Enforces Tailscale-User-Login
  owner checks and same-origin POST checks."
  (:require [agy-view.acp :as acp]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private default-port 8768)
(def ^:private max-body-bytes (* 16 1024 1024))

(def ^:private csp
  (str "default-src 'none'; "
       "script-src 'self'; "
       "style-src 'self'; "
       "img-src 'self' data: blob:; "
       "connect-src 'self'; "
       "manifest-src 'self'; "
       "base-uri 'none'; "
       "form-action 'none'; "
       "frame-ancestors 'none'"))

(def ^:private mime-types
  {"html"        "text/html; charset=utf-8"
   "js"          "application/javascript; charset=utf-8"
   "css"         "text/css; charset=utf-8"
   "svg"         "image/svg+xml"
   "webmanifest" "application/manifest+json; charset=utf-8"
   "json"        "application/json; charset=utf-8"
   "png"         "image/png"})

(defn- json-resp
  [status body]
  {:status status
   :headers {"Content-Type" "application/json; charset=utf-8"
             "Cache-Control" "private, no-cache"}
   :body (json/generate-string body)})

(defn- parse-query [qs]
  (if (str/blank? qs)
    {}
    (into {}
          (for [pair (str/split qs #"&")
                :let [[k v] (str/split pair #"=" 2)]
                :when (not (str/blank? k))]
            [k (java.net.URLDecoder/decode (or v "") "UTF-8")]))))

(defn- read-json-body [req]
  (let [cl (some-> (get-in req [:headers "content-length"]) parse-long)]
    (when (and cl (> cl max-body-bytes))
      (throw (ex-info "Request body too large" {:status 413})))
    (let [body (some-> (:body req) slurp)]
      (if (str/blank? body)
        {}
        (try
          (json/parse-string body true)
          (catch Throwable _
            (throw (ex-info "Invalid JSON body" {:status 400}))))))))

(defn- resolve-tailscale-owner []
  (try
    (let [{:keys [exit out]} (p/shell {:out :string :err :string :continue true}
                                      "tailscale" "status" "--json")]
      (when (zero? exit)
        (let [st (json/parse-string out true)
              uid (str (get-in st [:Self :UserID]))]
          (get-in st [:User (keyword uid) :LoginName]))))
    (catch Throwable _ nil)))

(defn make-owner-fn
  "Returns a cached 0-arg fn returning the Tailscale owner login name."
  [override]
  (if (not (str/blank? override))
    (constantly override)
    (let [cached (atom nil)]
      (fn []
        (or @cached
            (when-let [o (resolve-tailscale-owner)]
              (reset! cached o)
              o))))))

(defn- authorized?
  [{:keys [allow-localhost? owner-fn]} {:keys [headers]}]
  (if allow-localhost?
    true
    (let [login (headers "tailscale-user-login")
          owner (owner-fn)]
      (boolean (and login owner (= login owner))))))

(defn- same-origin?
  [{:keys [allow-localhost?]} {:keys [headers]}]
  (let [origin (headers "origin")
        host (headers "host")
        ct (str (headers "content-type"))]
    (and (str/starts-with? ct "application/json")
         (or (= origin (str "https://" host))
             (and allow-localhost?
                  (or (= origin (str "http://" host))
                      (nil? origin)))))))

(defn- static-response
  [static-dir uri]
  (let [rel (if (or (= uri "/") (= uri "")) "index.html" (subs uri 1))]
    (when-not (or (str/includes? rel "..") (str/includes? rel "\\"))
      (let [body (or (when static-dir
                       (let [f (fs/file static-dir rel)]
                         (when (fs/regular-file? f) (slurp f))))
                     (let [local (fs/file "resources/public" rel)]
                       (when (fs/regular-file? local) (slurp local)))
                     (when-let [res (io/resource (str "public/" rel))]
                       (slurp res)))]
        (when body
          (let [ext (last (str/split rel #"\."))]
            {:status 200
             :headers {"Content-Type" (get mime-types ext "application/octet-stream")
                       "Content-Security-Policy" csp
                       "Cache-Control" "no-cache"}
             :body body}))))))

(defn- sse-frame [event-name data]
  (str "event: " event-name "\ndata: " (json/generate-string data) "\n\n"))

(defn- handle-sse
  [client req]
  (let [params (parse-query (:query-string req))
        filter-sid (get params "sessionId")
        alive (atom true)
        sub-id (atom nil)]
    (server/as-channel
     req
     {:on-open
      (fn [ch]
        (server/send! ch {:status 200
                          :headers {"Content-Type" "text/event-stream; charset=utf-8"
                                    "Cache-Control" "no-cache, no-transform"
                                    "Connection" "keep-alive"
                                    "X-Accel-Buffering" "no"}
                          :body (sse-frame "hello" (acp/status client))}
                      false)
        (reset! sub-id
                (acp/subscribe!
                 client
                 (fn [ev]
                   (when (and @alive
                              (or (nil? filter-sid)
                                  (nil? (:sessionId ev))
                                  (= filter-sid (:sessionId ev))
                                  (= "permission_request" (:type ev))
                                  (= "permission_resolved" (:type ev))))
                     (try
                       (when-not (server/send! ch (sse-frame (or (:type ev) "message") ev) false)
                         (reset! alive false))
                       (catch Throwable _
                         (reset! alive false)))))))
        ;; Heartbeat thread to keep iOS Safari / Tailscale proxy connections alive
        (future
          (loop []
            (Thread/sleep 20000)
            (when (and @alive (server/open? ch))
              (try
                (when-not (server/send! ch ": ping\n\n" false)
                  (reset! alive false))
                (catch Throwable _
                  (reset! alive false)))
              (recur)))))
      :on-close
      (fn [_ch _status]
        (reset! alive false)
        (when-let [id @sub-id]
          (acp/unsubscribe! client id)))})))

(defn make-handler
  "Build the Ring/http-kit handler for agy-view."
  [client {:keys [static-dir allow-localhost? owner-fn] :as cfg}]
  (fn [{:keys [request-method uri query-string] :as req}]
    (if-not (authorized? cfg req)
      (json-resp 403 {:error "Tailnet owner only"})
      (if (and (= request-method :post)
               (str/starts-with? uri "/api/")
               (not (same-origin? cfg req)))
        (json-resp 403 {:error "Same-origin JSON request required"})
        (try
          (cond
            (and (= request-method :get) (= uri "/api/status"))
            (do
              (try (acp/ensure-started! client) (catch Throwable _))
              (json-resp 200 (acp/status client)))

            (and (= request-method :get) (= uri "/api/events"))
            (handle-sse client req)

            (and (= request-method :get) (= uri "/api/sessions"))
            (let [params (parse-query query-string)
                  q (some-> (get params "q") str/trim str/lower-case)
                  limit (or (some-> (get params "limit") parse-long) 100)
                  sessions (acp/list-sessions client)
                  filtered (if (str/blank? q)
                             sessions
                             (filterv (fn [s]
                                        (or (str/includes? (str/lower-case (str (:title s))) q)
                                            (str/includes? (str/lower-case (str (:cwd s))) q)
                                            (str/includes? (str/lower-case (str (:sessionId s))) q)))
                                      sessions))]
              (json-resp 200 {:sessions (vec (take limit filtered))
                              :total (count filtered)}))

            (and (= request-method :post) (= uri "/api/sessions"))
            (let [{:keys [cwd]} (read-json-body req)]
              (json-resp 201 (acp/new-session! client cwd)))

            :else
            (if-let [[_ sid action] (re-matches #"/api/sessions/([^/]+)(?:/([^/]+))?" uri)]
              (let [sid (java.net.URLDecoder/decode sid "UTF-8")]
                (cond
                  (and (= request-method :get) (nil? action))
                  (let [params (parse-query query-string)
                        cwd (get params "cwd")
                        reload? (= "1" (get params "reload"))]
                    (json-resp 200 (acp/load-session! client sid cwd reload?)))

                  (and (= request-method :post) (= action "prompt"))
                  (let [{:keys [text images]} (read-json-body req)]
                    (json-resp 202 (acp/prompt-async! client sid text images)))

                  (and (= request-method :post) (= action "cancel"))
                  (json-resp 200 (acp/cancel! client sid))

                  (and (= request-method :post) (= action "config"))
                  (let [{:keys [configId value]} (read-json-body req)]
                    (when (or (str/blank? configId) (nil? value))
                      (throw (ex-info "configId and value are required" {:status 400})))
                    (json-resp 200 (acp/set-config! client sid configId value)))

                  (and (= request-method :post) (= action "fork"))
                  (let [{:keys [cwd]} (read-json-body req)]
                    (json-resp 201 (acp/fork-session! client sid cwd)))

                  :else
                  (json-resp 404 {:error "Not found"})))

              (if-let [[_ perm-id] (re-matches #"/api/permissions/([^/]+)" uri)]
                (if (= request-method :post)
                  (let [body (read-json-body req)]
                    (json-resp 200 (acp/resolve-permission! client perm-id body)))
                  (json-resp 405 {:error "Method not allowed"}))

                (if (= request-method :get)
                  (or (static-response static-dir uri)
                      (json-resp 404 {:error "Not found"}))
                  (json-resp 404 {:error "Not found"})))))
          (catch clojure.lang.ExceptionInfo e
            (let [st (or (:status (ex-data e)) 500)]
              (json-resp st {:error (ex-message e)})))
          (catch Throwable e
            (binding [*out* *err*]
              (println "agy-view error:" uri (str e)))
            (json-resp 500 {:error (or (ex-message e) (str e))})))))))

(defn start!
  "Start the agy-view HTTP server. Returns {:server :port :client :stop!}."
  [{:keys [port host static-dir allow-localhost? owner cmd env]
    :or {port default-port host "127.0.0.1"}}]
  (let [client (acp/create-client (cond-> {}
                                    cmd (assoc :cmd cmd)
                                    env (assoc :env env)))
        cfg {:static-dir static-dir
             :allow-localhost? (boolean allow-localhost?)
             :owner-fn (make-owner-fn owner)}
        handler (make-handler client cfg)
        srv (server/run-server handler {:ip host :port port :legacy-return-value? false})
        actual-port (server/server-port srv)]
    {:server srv
     :port actual-port
     :client client
     :stop! (fn []
              (try (server/server-stop! srv {:timeout 200}) (catch Throwable _))
              (acp/stop! client))}))

(defn -main [& _args]
  (let [port (or (some-> (System/getenv "AGY_VIEW_PORT") parse-long) default-port)
        static-dir (System/getenv "AGY_VIEW_STATIC")
        allow-localhost? (= "1" (System/getenv "AGY_VIEW_ALLOW_LOCALHOST"))
        owner (System/getenv "AGY_VIEW_OWNER")
        {:keys [port stop!]} (start! {:port port
                                      :static-dir static-dir
                                      :allow-localhost? allow-localhost?
                                      :owner owner})]
    (println (str "agy-view listening on http://127.0.0.1:" port
                  (when allow-localhost? " (localhost auth bypass enabled)")))
    (flush)
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop!))
    @(promise)))
