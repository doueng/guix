(ns varv.utkik-client
  "Loopback HTTP+JSON client for the local utkik Super-Agent Desk daemon."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn data-dir []
  (or (System/getenv "UTKIK_DATA_DIR")
      (str (fs/path (or (System/getenv "XDG_DATA_HOME")
                        (fs/path (System/getProperty "user.home") ".local" "share"))
                    "utkik"))))

(defn endpoint [dir]
  (let [pf (fs/path dir "port")
        tf (fs/path dir "token")]
    (when (and (fs/exists? pf) (fs/exists? tf))
      (when-let [port (parse-long (str/trim (slurp (str pf))))]
        {:url (str "http://127.0.0.1:" port)
         :port port
         :token (str/trim (slurp (str tf)))}))))

(defn- auth-headers [token]
  {"Content-Type" "application/json"
   "Authorization" (str "Bearer " token)})

(defn- decode-response [r]
  (let [parsed (try (json/parse-string (:body r) true) (catch Throwable _ nil))]
    (if (< (:status r) 400)
      (if (and (map? parsed) (or (contains? parsed :ok) (contains? parsed :error)))
        parsed
        {:ok parsed})
      {:error (keyword (or (:error parsed) :http-error))
       :status (:status r)
       :message (or (:message parsed) (:error parsed) (str "HTTP " (:status r)))})))

(defn get-json [dir path & [{:keys [timeout-ms] :or {timeout-ms 5000}}]]
  (if-let [{:keys [url token]} (endpoint dir)]
    (try
      (decode-response (http/get (str url path)
                                 {:headers (auth-headers token)
                                  :timeout timeout-ms
                                  :throw false}))
      (catch Throwable e
        {:error :down :message (or (ex-message e) (str e))}))
    {:error :down :message "utkik daemon is not running"}))

(defn post-json [dir path body & [{:keys [timeout-ms] :or {timeout-ms 10000}}]]
  (if-let [{:keys [url token]} (endpoint dir)]
    (try
      (decode-response (http/post (str url path)
                                  {:headers (auth-headers token)
                                   :body (json/generate-string (or body {}))
                                   :timeout timeout-ms
                                   :throw false}))
      (catch Throwable e
        {:error :down :message (or (ex-message e) (str e))}))
    {:error :down :message "utkik daemon is not running"}))

(defn call
  "Sends {:command COMMAND :args ARGS :id ID} to the local utkik HTTP daemon
   at /api/cmd using its Bearer owner token. Returns {:ok ...} or {:error kw :message str}."
  ([dir command args]
   (call dir command args (format "varv-web-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE))))
  ([dir command args id]
   (post-json dir "/api/cmd" {:command (name command) :args (or args {}) :id id})))
