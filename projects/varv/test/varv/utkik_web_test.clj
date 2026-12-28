(ns varv.utkik-web-test
  "Real-boundary verification of varv.web's /api/utkik/* Super-Agent Desk proxy
   against a live Z3-verified utkik HTTP+SSE daemon."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [varv.hermetic :as hermetic]
            [varv.utkik :as utkik]
            [varv.web :as web]
            [varv.web.utkik :as view]))

(def ^:private login "owner@example.com")

(def ^:private core-bin
  (delay (first (filter #(some-> % fs/exists?)
                        [(System/getenv "UTKIK_CORE_BIN")
                         (str (fs/absolutize "../utkik/build/utkik-core"))]))))

(def ^:private ^:dynamic *daemon* nil)

(use-fixtures :once
  (fn [run]
    (fs/with-temp-dir [tmp {:prefix "varv-utkik-web"}]
      (let [dir (str (fs/create-dir (fs/path tmp "utkik")))
            daemon (p/process {:out (fs/file tmp "serve.log") :err :out
                               :extra-env {"UTKIK_DATA_DIR" dir
                                           "UTKIK_PORT" "0"
                                           "UTKIK_CORE_BIN" (str @core-bin)}}
                              "snabb" "-cp" (str (fs/absolutize "../utkik/src"))
                              "-m" "utkik.main" "serve" "--provider" "replay")]
        (try
          (when-not (hermetic/wait-for #(:ok (utkik/state dir)))
            (throw (ex-info (str "utkik did not start: " (slurp (fs/file tmp "serve.log"))) {})))
          (binding [*daemon* dir] (run))
          (finally (p/destroy-tree daemon) (deref daemon 5000 nil)))))))

(defn- phone
  [app method uri & [body]]
  (let [{:keys [status body]}
        (app {:uri uri :request-method method
              :headers {"tailscale-user-login" login "host" "varv.test" "origin" "https://varv.test"
                        "content-type" "application/json"}
              :body (when body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8")))})]
    [status (json/parse-string body true)]))

(deftest phone-desk-and-z3-one-move-gate-flow
  (let [app (web/handler "/nonexistent" (constantly login) "/nonexistent" (constantly {}) (constantly {}) *daemon*)]
    (testing "initial state and instant ops do not spawn missions"
      (let [[s0 st0] (phone app :get "/api/utkik/state")]
        (is (= 200 s0))
        (is (= 0 (count (:missions st0)))))
      (let [[s1 r1] (phone app :post "/api/utkik/desk" {:text "status"})]
        (is (= 200 s1))
        (is (= 0 (count (get-in r1 [:state :missions]))))))

    (testing "orchestrated design -> Z3 approval gate -> one-move approve on SAME mission"
      (let [[s2 r2] (phone app :post "/api/utkik/desk" {:text "@replay design then build phone tabs"})]
        (is (= 200 s2))
        (is (= "M1" (:mission-id r2))))
      (is (hermetic/wait-for
           #(let [[_ st] (phone app :get "/api/utkik/state")
                  m (view/mission-by-id (:missions st) "M1")]
              (= "open" (get-in m [:gate :state])))))
      ;; Plain reply on an :approval gate MUST be refused by Z3 core (400/409)
      (let [[s-refused _] (phone app :post "/api/utkik/signal"
                                 {:type "gate/resolve" :subject "M1"
                                  :data {:action "reply" :expected-version 1 :text "looks good"}})]
        (is (>= s-refused 400)))
      ;; Stale version MUST be refused (409)
      (let [[s-stale _] (phone app :post "/api/utkik/signal"
                               {:type "gate/resolve" :subject "M1"
                                :data {:action "approve" :expected-version 99 :text "stale"}})]
        (is (= 409 s-stale)))
      ;; Valid 1-move approve transitions M1 to implementer Run R2 on the SAME mission!
      (let [[s-ok r-ok] (phone app :post "/api/utkik/signal"
                             {:type "gate/resolve" :subject "M1"
                              :data {:action "approve" :expected-version 1 :text "Approved from phone"}})]
        (is (= 200 s-ok))
        (is (= 1 (count (get-in r-ok [:state :missions]))))
        (is (= 2 (count (:runs (view/mission-by-id (get-in r-ok [:state :missions]) "M1")))))))

    (testing "shared view helpers match phone routing"
      (is (= "M1" (view/sub-route "/m/M1")))
      (is (= "M1" (view/sub-route "/t/M1")))
      (is (= [:utkik ""] (view/landing [:inbox] "#" {:router {:enabled false}}))))))
