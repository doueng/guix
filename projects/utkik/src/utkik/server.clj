(ns utkik.server
  "Local HTTP + SSE server for `utkik` (Super-Agent Desk + Missions + Signal Trace).
   Serves JSON/SSE APIs for CLI, varv.web phone UI, and built-in desktop Scittle workspace."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as http]
            [utkik.lanes :as lanes]
            [utkik.model :as model]
            [utkik.signal :as sig]
            [utkik.store :as store])
  (:import [java.security SecureRandom]))

(defn- random-token []
  (let [bs (byte-array 16)]
    (.nextBytes (SecureRandom.) bs)
    (apply str (map #(format "%02x" (bit-and % 0xff)) bs))))

(defn- write-secret! [path content]
  (spit (str path) content)
  (try (fs/set-posix-file-permissions path "rw-------") (catch Throwable _)))

(defn- json-resp [status body]
  {:status status
   :headers {"Content-Type" "application/json; charset=utf-8"
             "Cache-Control" "no-store"}
   :body (json/generate-string body)})

(defn- parse-body [req]
  (when-let [b (:body req)]
    (let [s (if (string? b) b (slurp b))]
      (when-not (str/blank? s)
        (json/parse-string s true)))))

(defn snapshot [engine]
  (let [st @(:state engine)
        ms (model/sorted-missions st {:include-archived true})
        snap (:fleet-snapshot st)
        hook-items (vec (vals (:hooks snap)))]
    {:seq (:seq st)
     :counts (model/fleet-counts st)
     :policy {:accept-mode (get-in st [:policy :accept-mode])
              :frozen (boolean (get-in st [:policy :frozen]))
              :daily-loop-cap (long (get-in st [:policy :daily-loop-cap] 12))
              :loop-modes (get-in st [:policy :loop-modes])
              :default-provider (get-in st [:policy :default-provider])
              :architect-provider (get-in st [:policy :architect-provider])
              :implementer-provider (get-in st [:policy :implementer-provider])}
     :providers (vec (vals (:providers st)))
     :desk (vec (take-last 80 (:desk st)))
     :missions ms
     ;; Compact event-projected loop summaries only; rendered prompts/outputs stay off-snapshot in loop_artifacts.
     :loops (vec (take 40 (model/sorted-loops st)))
     :loop-scorecard (model/loop-scorecard st)
     :fleet-snapshot {:updated-at (:updated-at snap)
                      :agy (vec (concat hook-items (:agy snap)))
                      :varv (vec (:varv snap))}
     :signals (vec (take-last 60 (:signals st)))}))

(defn- find-web-dir []
  (let [candidates [(str (fs/path "projects" "utkik" "web"))
                    (str (fs/path "web"))
                    (str (fs/path (System/getProperty "user.dir") "web"))
                    (str (fs/path (System/getProperty "user.dir") "projects" "utkik" "web"))]]
    (first (filter fs/directory? candidates))))

(defn- find-vendor-file [fname]
  (let [candidates [(str (fs/path "projects" "varv" "src" "varv" "web" fname))
                    (str (fs/path ".." "varv" "src" "varv" "web" fname))
                    (str (fs/path ".." ".." "projects" "varv" "src" "varv" "web" fname))]]
    (first (filter fs/regular-file? candidates))))

(defn- content-type [path]
  (cond
    (str/ends-with? path ".html") "text/html; charset=utf-8"
    (str/ends-with? path ".css") "text/css; charset=utf-8"
    (str/ends-with? path ".js") "application/javascript; charset=utf-8"
    (str/ends-with? path ".cljs") "text/plain; charset=utf-8"
    (str/ends-with? path ".svg") "image/svg+xml"
    :else "application/octet-stream"))

(defn- serve-file [path]
  (if (and path (fs/regular-file? path))
    {:status 200
     :headers {"Content-Type" (content-type path)
               "Cache-Control" "no-cache"}
     :body (slurp path)}
    {:status 404 :headers {"Content-Type" "text/plain"} :body "Not found"}))

(defn- sse-handler [engine req]
  (let [sub-id (str "sse-" (System/nanoTime))]
    (http/as-channel
     req
     {:on-open (fn [ch]
                 (http/send! ch {:status 200
                                 :headers {"Content-Type" "text/event-stream; charset=utf-8"
                                           "Cache-Control" "no-cache"
                                           "Connection" "keep-alive"}}
                             false)
                 (http/send! ch (str "event: state\ndata: " (json/generate-string (snapshot engine)) "\n\n") false)
                 (lanes/subscribe! engine sub-id
                                   (fn [_]
                                     (try
                                       (http/send! ch (str "event: state\ndata: "
                                                           (json/generate-string (snapshot engine)) "\n\n")
                                                   false)
                                       (catch Throwable _
                                         (lanes/unsubscribe! engine sub-id))))))
      :on-close (fn [_ _] (lanes/unsubscribe! engine sub-id))})))

(defn- handle-cmd [engine {:keys [command args id]}]
  (let [cmd (keyword command)]
    (case cmd
      :ping {:ok {:seq (:seq @(:state engine))
                  :missions (count (:missions @(:state engine)))
                  :needs-you (:needs-you (model/fleet-counts @(:state engine)))}}
      :policy {:ok {:accept-mode (get-in @(:state engine) [:policy :accept-mode])
                    :default-provider (get-in @(:state engine) [:policy :default-provider])}}
      :state {:ok (snapshot engine)}
      :set-accept-mode!
      (let [res (lanes/dispatch-signal! engine
                                        (sig/make-signal {:type :policy/set-mode :source :cli :actor :owner
                                                          :data {:mode (keyword (:mode args))}})
                                        {:receipt-id id})]
        {:ok res})
      :ingest!
      (let [inferred? (= :inferred (keyword (or (:kind args) :explicit)))
            src (keyword (or (:source args) (if inferred? :obs :cli)))
            act (keyword (or (:actor args) (if inferred? :system :owner)))
            s (if inferred?
                (sig/make-signal {:type :sensor/anomaly :source src :actor act :explicit? false
                                  :data {:title (or (:title args) (:text args))
                                         :details (or (:text args) (:title args))
                                         :severity (keyword (or (:severity args) :medium))}})
                (let [atts (:attachments args)
                      txt (if (seq atts)
                            (str (str/trim (str (:text args))) "\n\nAttached files:\n" (str/join "\n" atts))
                            (str (:text args)))]
                  (sig/make-signal {:type :desk/message :source src :actor act :explicit? true
                                    :data (cond-> {:text txt :project (:project args) :cwd (:cwd args)}
                                            (:provider args) (assoc :provider (:provider args))
                                            (:model args) (assoc :model (:model args))
                                            (some? (:orchestrate args)) (assoc :orchestrate (boolean (:orchestrate args)))
                                            (some? (:fast args)) (assoc :fast (boolean (:fast args)))
                                            (some? (:chat args)) (assoc :chat (boolean (:chat args)))
                                            (:mission args) (assoc :mission (:mission args)))})))
            res (lanes/dispatch-signal! engine s {:receipt-id id})]
        {:ok (assoc res :verdict (or (:verdict res) :admit-explicit) :ticket (:mission-id res))})
      :desk!
      (let [s (sig/make-signal {:type :desk/message :source (keyword (or (:source args) :web))
                                :actor :owner :data {:text (str (:text args)) :project (:project args) :cwd (:cwd args)}})
            res (lanes/dispatch-signal! engine s {:receipt-id id})]
        {:ok (assoc res :state (snapshot engine))})
      :signal!
      (let [s (sig/make-signal {:type (keyword (:type args))
                                :source (keyword (or (:source args) :web))
                                :actor (keyword (or (:actor args) :owner))
                                :explicit? (if (nil? (:explicit args)) true (boolean (:explicit args)))
                                :subject (:subject args)
                                :data (or (:data args) {})})
            res (lanes/dispatch-signal! engine s {:receipt-id id})]
        {:ok (assoc res :state (snapshot engine))})
      {:error :unknown-command :message (str "Unknown command: " cmd)})))

(defn- authorized? [token req]
  (let [hdr (get-in req [:headers "authorization"])
        origin (get-in req [:headers "origin"])]
    (or (nil? token)
        (= hdr (str "Bearer " token))
        ;; Allow direct local browser UI requests from same loopback origin
        (and origin (re-matches #"^http://(127\.0\.0\.1|localhost)(:\d+)?$" origin))
        (= :get (:request-method req)))))

(defn- handle-api [engine token req]
  (let [uri (:uri req)
        meth (:request-method req)]
    (if-not (authorized? token req)
      (json-resp 401 {:error :unauthorized :message "Invalid or missing bearer token"})
      (try
        (cond
          (and (= :get meth) (= "/api/health" uri))
          (json-resp 200 {:ok true :seq (:seq @(:state engine))})

          (and (= :get meth) (= "/api/state" uri))
          (json-resp 200 (snapshot engine))

          (and (= :get meth) (= "/api/policy" uri))
          (json-resp 200 (:policy (snapshot engine)))

          (and (= :get meth) (= "/api/events" uri))
          (sse-handler engine req)

          (and (= :get meth) (= "/api/directives" uri))
          (json-resp 200 {:directives (store/directives-by-state (:db engine))})

          (and (= :get meth) (= "/api/loops" uri))
          (let [st @(:state engine)]
            (json-resp 200 {:loops (model/sorted-loops st)
                            :scorecard (model/loop-scorecard st)
                            :frozen (boolean (get-in st [:policy :frozen]))}))

          (and (= :get meth) (re-matches #"^/api/loops/(L\d+)/step/(\d+)$" uri))
          (let [[_ lid idx-s] (re-matches #"^/api/loops/(L\d+)/step/(\d+)$" uri)
                art (store/get-loop-artifact (:db engine) lid (parse-long idx-s))]
            (if art
              (json-resp 200 art)
              (json-resp 404 {:error :not-found :message (str "Artifact not found for " lid " step " idx-s)})))

          (and (= :post meth) (= "/api/loops/run" uri))
          (let [{:keys [loop_kind title items dedup_key cooldown_ms backend limits source actor explicit receipt_id]} (parse-body req)
                inferred? (= false explicit)
                s (sig/make-signal {:type :loop/trigger
                                    :source (keyword (or source (if inferred? :second-brain :web)))
                                    :actor (keyword (or actor (if inferred? :system :owner)))
                                    :explicit? (not inferred?)
                                    :data (cond-> {:loop-kind (keyword (or loop_kind :idea-forge))}
                                            title (assoc :title title)
                                            items (assoc :items items)
                                            dedup_key (assoc :dedup-key dedup_key)
                                            cooldown_ms (assoc :cooldown-ms (long cooldown_ms))
                                            backend (assoc :backend (keyword backend))
                                            limits (assoc :limits limits))})
                res (lanes/dispatch-signal! engine s {:receipt-id receipt_id})]
            (json-resp 200 (assoc res :state (snapshot engine))))

          (and (= :post meth) (= "/api/desk" uri))
          (let [{:keys [text project cwd source receipt_id]} (parse-body req)
                s (sig/make-signal {:type :desk/message
                                    :source (keyword (or source :web))
                                    :actor :owner
                                    :data {:text (str text) :project project :cwd cwd}})
                res (lanes/dispatch-signal! engine s {:receipt-id receipt_id})]
            (json-resp 200 (assoc res :state (snapshot engine))))

          (and (= :post meth) (= "/api/signal" uri))
          (let [{:keys [type source actor explicit subject data receipt_id]} (parse-body req)
                s (sig/make-signal {:type (keyword type)
                                    :source (keyword (or source :web))
                                    :actor (keyword (or actor :owner))
                                    :explicit? (if (nil? explicit) true (boolean explicit))
                                    :subject subject
                                    :data (or data {})})
                res (lanes/dispatch-signal! engine s {:receipt-id receipt_id})]
            (json-resp 200 (assoc res :state (snapshot engine))))

          (and (= :post meth) (= "/api/cmd" uri))
          (let [res (handle-cmd engine (parse-body req))]
            (if (:error res) (json-resp 400 res) (json-resp 200 res)))

          :else
          (json-resp 404 {:error :not-found :uri uri}))
        (catch clojure.lang.ExceptionInfo e
          (let [err (or (:error (ex-data e)) :bad-request)
                code (case err (:stale-version :not-open) 409 :not-found 404 :policy-rejected 403 400)]
            (json-resp code {:error err :message (ex-message e)})))
        (catch Throwable e
          (json-resp 500 {:error :internal :message (or (ex-message e) (str e))}))))))

(defn make-handler [engine & [token]]
  (let [web-dir (find-web-dir)]
    (fn [req]
      (let [uri (:uri req)]
        (cond
          (str/starts-with? uri "/api/") (handle-api engine token req)
          (= "/" uri) (serve-file (when web-dir (str (fs/path web-dir "index.html"))))
          (contains? #{"/scittle.js" "/scittle.replicant.js"} uri)
          (serve-file (find-vendor-file (subs uri 1)))
          (and web-dir (re-matches #"^/[A-Za-z0-9._-]+$" uri))
          (serve-file (str (fs/path web-dir (subs uri 1))))
          :else {:status 404 :headers {"Content-Type" "text/plain"} :body "Not found"})))))

(defn default-data-dir []
  (or (System/getenv "UTKIK_DATA_DIR")
      (str (fs/path (or (System/getenv "XDG_DATA_HOME")
                        (fs/path (System/getProperty "user.home") ".local" "share"))
                    "utkik"))))

(defn start!
  [{:keys [data-dir port initial-provider]
    :or {port 0}}]
  (let [dir (or data-dir (default-data-dir))
        _ (fs/create-dirs dir)
        db-path (str (fs/path dir "utkik.db"))
        token-file (fs/path dir "token")
        token (if (fs/regular-file? token-file)
                (str/trim (slurp (str token-file)))
                (let [t (random-token)] (write-secret! token-file (str t "\n")) t))
        engine (lanes/create-engine {:db-path db-path :initial-provider initial-provider})
        _ (lanes/startup-reconcile! engine {:initial-provider initial-provider})
        bind-port (int (or (some-> (System/getenv "UTKIK_PORT") parse-long) port 0))
        srv (http/run-server (make-handler engine token) {:ip "127.0.0.1" :port bind-port :legacy-return-value? false})
        actual-port (http/server-port srv)]
    (spit (str (fs/path dir "port")) (str actual-port "\n"))
    {:engine engine
     :server srv
     :port actual-port
     :token token
     :data-dir dir
     :url (str "http://127.0.0.1:" actual-port)
     :stop! (fn []
              (try (http/server-stop! srv) (catch Throwable _))
              (lanes/shutdown! engine))}))
