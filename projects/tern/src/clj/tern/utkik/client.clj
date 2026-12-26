(ns tern.utkik.client
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net Socket]))

(def ^:dynamic *data-dir* nil)

(defn data-dir
  ([] (or *data-dir* (data-dir (System/getenv))))
  ([env]
   (or (not-empty (get env "UTKIK_DATA_DIR"))
       (str (or (not-empty (get env "XDG_DATA_HOME"))
                (str (System/getProperty "user.home") "/.local/share"))
            "/utkik"))))

(defn new-id
  []
  (format "c-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE)))

(defn- read-file [dir name]
  (let [f (io/file dir name)] (when (.exists f) (str/trim (slurp f)))))

(defn call!
  ([command args] (call! (data-dir) command args))
  ([dir command args] (call! dir command args {}))
  ([dir command args {:keys [timeout-ms id token]}]
   (let [port (some-> (read-file dir "port") parse-long)
         _ (when-not port
             (throw (ex-info (str "utkik is not running (no " dir "/port); start it with: utkik serve") {:error :down :dir dir})))
         token (or token (System/getenv "UTKIK_TOKEN") (read-file dir "token"))]
     (try
       (with-open [sock (doto (Socket. "127.0.0.1" (int port)) (.setSoTimeout (int (or timeout-ms 15000))))
                   out (io/writer (.getOutputStream sock))
                   in (io/reader (.getInputStream sock))]
         (.write out (pr-str {:command command :args (or args {}) :token token :id (or id (new-id))}))
         (.write out "\n")
         (.flush out)
         (if-let [line (.readLine in)]
           (edn/read-string line)
           {:error :down :message "utkik closed the connection"}))
       (catch java.net.ConnectException e
         (throw (ex-info (str "utkik is not running on port " port ": " (ex-message e)) {:error :down :dir dir})))))))

(defn request!
  ([command args] (request! (data-dir) command args))
  ([dir command args]
   (let [r (call! dir command args)]
     (if (contains? r :ok)
       (:ok r)
       (throw (ex-info (str (some-> (:error r) name) (when (:message r) (str ": " (:message r)))) (dissoc r :message)))))))
