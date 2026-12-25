(ns varv.utkik-host-test
  "Thin real-boundary tests for varv's utkik Worker-Host mode (:router-enabled
  false) and the loopback client behind /api/utkik/* (varv.utkik)."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [varv.utkik :as utkik])
  (:import [java.net InetAddress ServerSocket]))

(defn- start-fake-utkik! [respond]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-utkik-proxy"}))
        ss (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))
        port (.getLocalPort ss)
        token "0123456789abcdef"
        seen (atom [])]
    (spit (str (fs/path dir "port")) (str port "\n"))
    (spit (str (fs/path dir "token")) (str token "\n"))
    (future
      (try
        (loop []
          (when-let [s (try (.accept ss) (catch Exception _ nil))]
            (with-open [s s
                        in (io/reader (.getInputStream s))
                        out (io/writer (.getOutputStream s))]
              (let [req (edn/read-string (.readLine in))]
                (swap! seen conj req)
                (.write out (str (pr-str (respond req)) "\n"))
                (.flush out)))
            (recur)))
        (catch Exception _ nil)))
    {:dir dir :ss ss :token token :seen seen}))

(deftest utkik-loopback-call-round-trips-and-handles-down
  (let [{:keys [dir ss token seen]} (start-fake-utkik!
                                     (fn [{:keys [command args]}]
                                       {:ok {:echo command :args args}}))]
    (try
      (is (= {:ok {:echo :policy :args {}}} (utkik/call dir :policy {})))
      (is (= token (:token (first @seen))))
      (is (= {:ok {:echo :set-accept-mode! :args {:mode :auto}}}
             (utkik/call dir :set-accept-mode! {:mode :auto})))
      (finally
        (.close ss)
        (fs/delete-tree dir))))
  (is (= :down (:error (utkik/call "/nonexistent-utkik-dir-for-test" :policy {})))))