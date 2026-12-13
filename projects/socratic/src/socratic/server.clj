(ns socratic.server
  "HTTP on loopback, published on the tailnet by tailscale serve. Static
  assets are gzipped once and served under content-hashed names; the API is
  JSON, and a tutor turn streams as server-sent events."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as http]
            [socratic.claude :as claude]
            [socratic.db :as db]
            [socratic.optimiser :as optimiser]
            [socratic.sessions :as sessions]
            [socratic.subjects :as subjects])
  (:import [java.security MessageDigest]
           [java.util.zip GZIPOutputStream]
           [java.io ByteArrayOutputStream]))

;; Static files

(defn- gzip ^bytes [^bytes b]
  (let [out (ByteArrayOutputStream.)]
    (with-open [z (GZIPOutputStream. out)] (.write z b))
    (.toByteArray out)))

(defn- sha [^bytes b]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") b)]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 12)))

(def ^:private types
  {"js" "text/javascript; charset=utf-8" "css" "text/css; charset=utf-8" "html" "text/html; charset=utf-8"
   "json" "application/json" "svg" "image/svg+xml" "png" "image/png" "webmanifest" "application/manifest+json"
   "txt" "text/plain; charset=utf-8" "md" "text/plain; charset=utf-8"})

(defn- entry [path ^bytes b]
  (let [ext (last (str/split (str path) #"\."))]
    {:type (get types ext "application/octet-stream") :raw b :gz (gzip b) :etag (str "\"" (sha b) "\"")}))

(defn load-static
  "Every file under DIR: hashed /assets/name.HASH.ext for assets, and the
  index and service worker with the hashed names written into them."
  [dir]
  (let [files (for [f (fs/glob dir "**") :when (fs/regular-file? f)]
                [(str "/" (str/replace (str (fs/relativize dir f)) "\\" "/")) (fs/read-all-bytes f)])
        assets (into {} (for [[p b] files :when (str/starts-with? p "/assets/")]
                          (let [[_ base ext] (re-matches #"(.*)\.([^.]+)" p)]
                            [p (str base "." (sha b) "." ext)])))
        rewrite (fn [^bytes b] (.getBytes ^String (reduce (fn [s [p h]] (str/replace s p h)) (String. b "UTF-8") assets) "UTF-8"))]
    (into {}
          (for [[p b] files]
            (cond
              (assets p) [(assets p) (assoc (entry p b) :immutable true)]
              (re-find #"\.(html|js|webmanifest)$" p) [p (entry p (rewrite b))]
              :else [p (entry p b)])))))

(defn- gz? [req] (some-> (get-in req [:headers "accept-encoding"]) (str/includes? "gzip")))

(defn- serve-entry [req {:keys [type raw gz etag immutable]}]
  (if (= etag (get-in req [:headers "if-none-match"]))
    {:status 304 :headers {"ETag" etag}}
    {:status 200
     :headers (cond-> {"Content-Type" type "ETag" etag "Vary" "Accept-Encoding"
                       "Cache-Control" (if immutable "public, max-age=31536000, immutable" "no-cache")}
                (gz? req) (assoc "Content-Encoding" "gzip"))
     :body (java.io.ByteArrayInputStream. (if (gz? req) gz raw))}))

;; JSON

(defn- json-response
  ([body] (json-response 200 body))
  ([status body]
   {:status status :headers {"Content-Type" "application/json" "Cache-Control" "no-store"}
    :body (json/generate-string body)}))

(defn- cached-json
  "A JSON body that rarely changes, gzipped and with an ETag."
  [req body]
  (serve-entry req (entry "x.json" (.getBytes ^String (json/generate-string body) "UTF-8"))))

(defn- body [req] (some-> (:body req) slurp (json/parse-string true)))

;; State

(def default-settings {:model "FSRS-7" :retention 0.9})

(defn settings [] (merge default-settings (some-> (db/meta-get "settings") (update-keys keyword))))

(defn- fsrs-state []
  (let [{:keys [model] :as s} (settings)]
    {:settings s
     :params (db/current-params model)
     :reviews (db/review-count)
     :min-reviews optimiser/min-reviews
     :optimiser-running @optimiser/running
     :history (vec (take 10 (db/params-history)))}))

;; SSE

(defn- sse [ch event data]
  (http/send! ch (str "event: " event "\ndata: " (json/generate-string data) "\n\n") false))

(defn- turn-stream [req id]
  (let [text (:text (body req))]
    (http/as-channel req
      {:on-open (fn [ch]
                  (http/send! ch {:status 200 :headers {"Content-Type" "text/event-stream" "Cache-Control" "no-store"
                                                        "X-Accel-Buffering" "no"}} false)
                  (future
                    (try
                      (let [last (atom 0) sent (atom 0)
                            r (sessions/turn! id text
                                              (fn [visible]
                                                ;; At most every 50 ms, so a fast stream does not flood the phone.
                                                (let [now (System/currentTimeMillis)]
                                                  (when (and (> (- now @last) 50) (> (count visible) @sent))
                                                    (reset! last now)
                                                    (sse ch "delta" {:append (subs visible @sent)})
                                                    (reset! sent (count visible))))))]
                        (if (:error r) (sse ch "error" r) (sse ch "done" r)))
                      (catch Exception e (sse ch "error" {:error (ex-message e)}))
                      (finally (http/close ch)))))})))

;; Routes

(defn- query-param [req k]
  (some (fn [kv] (let [[a b] (str/split kv #"=" 2)] (when (= a k) (java.net.URLDecoder/decode (str b) "UTF-8"))))
        (str/split (or (:query-string req) "") #"&")))

(defn- owner-ok?
  "When SOCRATIC_OWNER is set, a request that came through tailscale serve
  must be from that login."
  [req]
  (let [owner (System/getenv "SOCRATIC_OWNER")
        login (get-in req [:headers "tailscale-user-login"])]
    (or (str/blank? owner) (nil? login) (= owner login))))

(defn handler [static]
  (fn [{:keys [request-method uri] :as req}]
    (try
      (if-not (owner-ok? req)
        {:status 403 :body "forbidden"}
        (let [parts (vec (rest (str/split uri #"/")))]
          (cond
            (and (= :get request-method) (static (if (= "/" uri) "/index.html" uri)))
            (serve-entry req (static (if (= "/" uri) "/index.html" uri)))

            (= ["api" "subjects"] parts)
            (cached-json req (mapv (comp subjects/summary subjects/subject) (subjects/ids)))

            (and (= "api" (get parts 0)) (= "subjects" (get parts 1)) (= "text" (get parts 3)))
            (if-let [s (subjects/subject (get parts 2))]
              (cached-json req {:id (:id s) :version (:version s) :lines (:lines s)})
              (json-response 404 {:error "no such subject"}))

            (= ["api" "state"] parts) (json-response (fsrs-state))

            (and (= :post request-method) (= ["api" "settings"] parts))
            (let [b (body req)
                  s (merge (settings)
                           (select-keys b [:retention :tzOffsetMin])
                           (when (#{"FSRS-7" "FSRS-6"} (:model b)) {:model (:model b)}))]
              (db/meta-set! "settings" s)
              (json-response (fsrs-state)))

            (and (= :post request-method) (= ["api" "sync"] parts))
            (let [{:keys [cursor cards logs]} (body req)
                  m (db/apply-batch! {:cards (or cards []) :logs (or logs [])})]
              (optimiser/maybe-run! (:model (settings)))
              (json-response (merge (db/changes-since (or cursor 0))
                                    {:accepted {:cards (count (:cards m)) :logs (count (:logs m))}
                                     :rejected (:rejected m)}
                                    (fsrs-state))))

            (and (= :post request-method) (= ["api" "optimise"] parts))
            (let [model (:model (settings))]
              (if (< (db/review-count) 2)
                (json-response 409 {:error "not enough reviews"})
                (json-response (assoc (fsrs-state) :result (optimiser/run! model)))))

            (and (= :get request-method) (= ["api" "sessions"] parts))
            (json-response (db/sessions (query-param req "subject")))

            (and (= :post request-method) (= ["api" "sessions"] parts))
            (json-response (sessions/create! (body req)))

            (and (= :get request-method) (= "sessions" (get parts 1)) (= 3 (count parts)))
            (if-let [v (sessions/view (get parts 2))] (json-response v) (json-response 404 {:error "no such session"}))

            (and (= :post request-method) (= "sessions" (get parts 1)) (= "turn" (get parts 3)))
            (if (db/session (get parts 2)) (turn-stream req (get parts 2)) (json-response 404 {:error "no such session"}))

            (= ["api" "health"] parts) (json-response {:ok true})

            :else {:status 404 :headers {"Content-Type" "text/plain"} :body "not found"})))
      (catch clojure.lang.ExceptionInfo e
        (json-response (or (:status (ex-data e)) 400) {:error (ex-message e)}))
      (catch Exception e
        (json-response 500 {:error (ex-message e)})))))

(defn start!
  "Open the store and serve. Options: :port :static-dir :db."
  [{:keys [port static-dir db-path ip] :or {ip "127.0.0.1"}}]
  (db/open! db-path)
  (let [stop (http/run-server (handler (load-static static-dir)) {:ip ip :port port :legacy-return-value? false})
        reaper (future (loop [] (Thread/sleep 60000) (claude/reap!) (recur)))]
    {:server stop :port (http/server-port stop)
     :stop (fn [] (future-cancel reaper) (claude/stop-all!) (http/server-stop! stop) (db/close!))}))

(defn -main [& _]
  (let [data (sessions/data-dir)
        port (parse-long (or (System/getenv "SOCRATIC_PORT") "8796"))]
    (fs/create-dirs data)
    (let [{:keys [port]} (start! {:port port
                                  :static-dir (or (System/getenv "SOCRATIC_STATIC") "release/public")
                                  :db-path (str (fs/path data "socratic.db"))})]
      (println "socratic on http://127.0.0.1:" port)
      @(promise))))
