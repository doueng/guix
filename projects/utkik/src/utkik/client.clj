(ns utkik.client
  "Loopback HTTP+JSON client for the local utkik Super-Agent Desk daemon."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn data-dir [& [override]]
  (or override
      (System/getenv "UTKIK_DATA_DIR")
      (str (fs/path (or (System/getenv "XDG_DATA_HOME")
                        (fs/path (System/getProperty "user.home") ".local" "share"))
                    "utkik"))))

(defn endpoint [& [dir]]
  (let [d (data-dir dir)
        pf (fs/path d "port")
        tf (fs/path d "token")]
    (when (fs/regular-file? pf)
      (when-let [port (parse-long (str/trim (slurp (str pf))))]
        {:url (str "http://127.0.0.1:" port)
         :token (when (fs/regular-file? tf) (str/trim (slurp (str tf))))}))))

(defn- headers [token]
  (cond-> {"Content-Type" "application/json"}
    token (assoc "Authorization" (str "Bearer " token))))

(defn get-json [path & [{:keys [dir url timeout-ms]}]]
  (let [ep (or (when url {:url url}) (endpoint dir))
        _ (when-not ep (throw (ex-info "utkik daemon is not running (run `utkik serve` or `utkik desk`)" {:error :down :exit 1})))
        r (http/get (str (:url ep) path)
                    {:headers (headers (:token ep))
                     :timeout (or timeout-ms 5000)
                     :throw false})]
    (when (>= (:status r) 400)
      (throw (ex-info (str "HTTP " (:status r) ": " (:body r)) {:error :http :status (:status r) :exit 1})))
    (json/parse-string (:body r) true)))

(defn post-json [path body & [{:keys [dir url timeout-ms]}]]
  (let [ep (or (when url {:url url}) (endpoint dir))
        _ (when-not ep (throw (ex-info "utkik daemon is not running (run `utkik serve` or `utkik desk`)" {:error :down :exit 1})))
        r (http/post (str (:url ep) path)
                     {:headers (headers (:token ep))
                      :body (json/generate-string body)
                      :timeout (or timeout-ms 10000)
                      :throw false})
        parsed (try (json/parse-string (:body r) true) (catch Throwable _ {:message (:body r)}))]
    (when (>= (:status r) 400)
      (throw (ex-info (str "utkik: " (or (:message parsed) (:error parsed) (:body r)))
                      {:error (keyword (or (:error parsed) :http)) :status (:status r) :exit 1})))
    parsed))
