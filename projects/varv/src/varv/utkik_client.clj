(ns varv.utkik-client
  "The local utkik daemon's loopback protocol, for the website and the
  super-agent controller."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net InetSocketAddress Socket]))

(defn data-dir []
  (or (System/getenv "UTKIK_DATA_DIR")
      (str (fs/path (or (System/getenv "XDG_DATA_HOME")
                        (fs/path (System/getProperty "user.home") ".local" "share"))
                    "utkik"))))

(defn call
  "Sends {:command COMMAND :args ARGS} to the local utkik daemon over loopback
  EDN using its owner token. Returns {:ok ...} or {:error kw :message str}.
  A write sent again under the same ID is done once."
  ([dir command args]
   (call dir command args (format "varv-web-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE))))
  ([dir command args id]
   (let [pf (fs/path dir "port")
         tf (fs/path dir "token")]
     (if-not (and (fs/exists? pf) (fs/exists? tf))
       {:error :down :message "utkik daemon is not running"}
       (try
         (let [port (parse-long (str/trim (slurp (str pf))))
               token (str/trim (slurp (str tf)))]
           (with-open [sock (doto (Socket.)
                              (.connect (InetSocketAddress. "127.0.0.1" (int port)) 2000)
                              (.setSoTimeout 10000))
                       out (io/writer (.getOutputStream sock))
                       in (io/reader (.getInputStream sock))]
             (.write out (pr-str {:command command :args (or args {}) :token token :id id}))
             (.write out "\n")
             (.flush out)
             (if-let [line (.readLine in)]
               (edn/read-string line)
               {:error :down :message "utkik closed connection"})))
         (catch java.io.IOException e
           {:error :down :message (ex-message e)}))))))
