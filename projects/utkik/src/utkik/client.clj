(ns utkik.client
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net Socket]))

(defn data-dir
  "UTKIK_DATA_DIR, else $XDG_DATA_HOME/utkik, else ~/.local/share/utkik
  (from the user.home property)."
  []
  (or (System/getenv "UTKIK_DATA_DIR")
      (str (fs/path (or (System/getenv "XDG_DATA_HOME")
                        (str (fs/path (System/getProperty "user.home") ".local" "share")))
                    "utkik"))))

(defn listeners-dir [dir] (str (fs/path dir "listeners")))

(defn new-id
  []
  (format "c-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE)))

(defn call!
  "Sends REQUEST {:command :args :id :token} to the daemon under DIR (default
  data-dir) and returns its response, {:ok value} or {:error kw :message str}.
  The token defaults to UTKIK_TOKEN, else <dir>/token, and the id to a new
  one. Throws {:error :down} when no daemon is running."
  ([request] (call! (data-dir) request))
  ([dir {:keys [token id timeout-ms] :as request}]
   (let [port-file (fs/path dir "port")
         _ (when-not (fs/exists? port-file)
             (throw (ex-info (str "utkik is not running (no " port-file "); start it with: utkik serve") {:error :down :dir dir})))
         port (parse-long (str/trim (slurp (str port-file))))
         token (or token (System/getenv "UTKIK_TOKEN")
                   (let [f (fs/path dir "token")] (when (fs/exists? f) (str/trim (slurp (str f))))))]
     (try
       (with-open [sock (doto (Socket. "127.0.0.1" (int port))
                          (.setSoTimeout (int (or timeout-ms 15000))))
                   out (io/writer (.getOutputStream sock))
                   in (io/reader (.getInputStream sock))]
         (.write out (pr-str (-> request (dissoc :timeout-ms) (assoc :token token :id (or id (new-id))))))
         (.write out "\n")
         (.flush out)
         (if-let [line (.readLine in)]
           (edn/read-string line)
           {:error :down :message "utkik closed the connection"}))
       (catch java.net.ConnectException e
         (throw (ex-info (str "utkik is not running on port " port ": " (ex-message e)) {:error :down :dir dir})))
       (catch java.net.SocketTimeoutException e
         (throw (ex-info (str "utkik timed out on port " port ": " (ex-message e)) {:error :timeout :dir dir})))))))

(defn request!
  ([command args] (request! (data-dir) command args nil))
  ([dir command args] (request! dir command args nil))
  ([dir command args opts]
   (let [r (call! dir (merge {:command command :args args
                              :timeout-ms (if (= :wait command)
                                            (* 1000 (+ 10 (:timeout-s args 30)))
                                            (:timeout-ms opts 15000))}
                             (select-keys opts [:id :token])))]
     (if (contains? r :ok)
       (:ok r)
       (throw (ex-info (or (:message r) (name (:error r))) (dissoc r :message)))))))
