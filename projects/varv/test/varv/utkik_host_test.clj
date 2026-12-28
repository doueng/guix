(ns varv.utkik-host-test
  "Thin real-boundary tests for varv's utkik Worker-Host mode (:router-enabled
  false) and the loopback HTTP client behind /api/utkik/* (varv.utkik)."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as http]
            [varv.super.client :as super-client]
            [varv.super.model :as model]
            [varv.super.voice :as voice]
            [varv.utkik :as utkik]
            [varv.utkik-client :as utkik-client]))

(defn- start-fake-utkik! [respond]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-utkik-proxy"}))
        token "0123456789abcdef"
        seen (atom [])
        srv (http/run-server
             (fn [req]
               (let [body (when (:body req) (json/parse-string (slurp (:body req)) true))]
                 (swap! seen conj {:uri (:uri req)
                                   :auth (get-in req [:headers "authorization"])
                                   :body body})
                 {:status 200
                  :headers {"Content-Type" "application/json"}
                  :body (json/generate-string (respond (:uri req) body))}))
             {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        port (http/server-port srv)]
    (spit (str (fs/path dir "port")) (str port "\n"))
    (spit (str (fs/path dir "token")) (str token "\n"))
    {:dir dir :stop! #(http/server-stop! srv) :token token :seen seen}))

(deftest utkik-loopback-call-round-trips-and-handles-down
  (let [{:keys [dir stop! token seen]}
        (start-fake-utkik!
         (fn [_uri {:keys [command args]}]
           {:ok {:echo command :args args}}))]
    (try
      (is (= {:ok {:echo "policy" :args {}}} (utkik/call dir :policy {})))
      (is (= (str "Bearer " token) (:auth (first @seen))))
      (is (= {:ok {:echo "set-accept-mode!" :args {:mode "auto"}}}
             (utkik/call dir :set-accept-mode! {:mode :auto})))
      (finally
        (stop!)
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
      (let [{:keys [dir stop! seen]}
            (start-fake-utkik!
             (fn [_uri {:keys [command args]}]
               {:ok {:verdict "admit-explicit" :ticket "M1" :echo command :args args}}))]
        (try
          (with-redefs [super-client/call! (fn [_] {:error :router-disabled :message "disabled"})
                        utkik-client/data-dir (constantly dir)]
            (let [r (voice/typed! :voice "check the build")]
              (is (= :utkik (:to r)))
              (is (= "M1" (:ticket r)))
              (is (= "ingest!" (get-in (first @seen) [:body :command])))))
          (finally
            (stop!)
            (fs/delete-tree dir)))))))
