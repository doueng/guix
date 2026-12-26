(ns varv.utkik-host-test
  "Thin real-boundary tests for varv's utkik Worker-Host mode (:router-enabled
  false) and the loopback client behind /api/utkik/* (varv.utkik)."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [varv.super.client :as super-client]
            [varv.super.model :as model]
            [varv.super.voice :as voice]
            [varv.utkik :as utkik]
            [varv.utkik-client :as utkik-client])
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

(deftest say-refuses-router-when-disabled-and-voice-routes-to-utkik
  (let [st (reduce model/fold* model/empty-state
                   [{:kind :router-registered :data {:conversation "router"}}
                    {:kind :thread-created :thread "T1" :data {:id "T1" :title "Demo"}}
                    {:kind :worker-started :thread "T1"
                     :data {:id "W1" :generation 1 :workflow :quick :brief "hi" :repo "/tmp"
                            :state :starting}}
                    {:kind :worker-running :thread "T1"
                     :data {:id "W1" :outbox "o1" :text "go" :conversation "super-W1"}}])]
    (testing "non-handle :say! refuses with :router-disabled when :router-enabled false"
      (let [err (try (model/decide* st {:id "c1" :command :say!
                                        :policy {:router-enabled false}
                                        :args {:origin :popup :text "fix mouse glitch"}})
                     nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :router-disabled (:error err)))))
    (testing "handle :say! still steers the live Worker without emitting a dead router summary"
      (let [{:keys [events result]} (model/decide* st {:id "c2" :command :say!
                                                       :policy {:router-enabled false}
                                                       :args {:origin :tern :text "T1 use plan B"}})]
        (is (= {:thread "T1" :to "W1"} result))
        (is (= 1 (count events)))
        (is (nil? (get-in (first events) [:data :summary])))))
    (testing "voice/typed! routes to utkik :ingest! when varv refuses with :router-disabled"
      (let [{:keys [dir ss seen]} (start-fake-utkik!
                                   (fn [{:keys [command args]}]
                                     {:ok {:verdict :admit-explicit :ticket "U99" :echo command :args args}}))]
        (try
          (with-redefs [super-client/call! (fn [_] {:error :router-disabled :message "disabled"})
                        utkik-client/data-dir (constantly dir)]
            (let [r (voice/typed! :voice "check the build")]
              (is (= {:to :utkik :verdict :admit-explicit :ticket "U99"} r))
              (is (= :ingest! (:command (first @seen))))
              (is (= {:source :voice :actor :owner :kind :explicit :text "check the build" :async true}
                     (:args (first @seen))))))
          (finally
            (.close ss)
            (fs/delete-tree dir)))))))
