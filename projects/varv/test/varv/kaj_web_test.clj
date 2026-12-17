(ns varv.kaj-web-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [varv.web :as web]))

(defn- body-str [res]
  (let [b (:body res)]
    (cond (string? b) b
          (bytes? b) (String. ^bytes b "UTF-8")
          :else (slurp b))))

(deftest kaj-web-auth-csrf-and-lazy-term-asset
  (let [h (web/handler "/tmp/nonexistent-varv-conv" (constantly "alice@tailnet") "/tmp/nonexistent-varv-super")]
    (testing "Tailscale owner header required for /api/kaj/status"
      (let [res (h {:uri "/api/kaj/status" :request-method :get :headers {}})]
        (is (= 403 (:status res))))
      (let [res (h {:uri "/api/kaj/status" :request-method :get
                    :headers {"tailscale-user-login" "alice@tailnet"}})]
        (is (= 200 (:status res)))
        (is (map? (json/parse-string (body-str res) true)))))

    (testing "POST /api/kaj/ctl and /api/kaj/input enforce same-origin CSRF gate"
      (let [res (h {:uri "/api/kaj/ctl" :request-method :post
                    :headers {"tailscale-user-login" "alice@tailnet"
                              "host" "box.tail.ts.net"
                              "origin" "https://evil.example"
                              "content-type" "application/json"}
                    :body (java.io.ByteArrayInputStream. (.getBytes "{\"op\":\"tab.new\"}" "UTF-8"))})]
        (is (= 403 (:status res))))
      (let [res (h {:uri "/api/kaj/input" :request-method :post
                    :headers {"tailscale-user-login" "alice@tailnet"
                              "host" "box.tail.ts.net"
                              "origin" "https://evil.example"
                              "content-type" "application/json"}
                    :body (java.io.ByteArrayInputStream. (.getBytes "{\"pane_id\":1,\"text\":\"ls\\r\"}" "UTF-8"))})]
        (is (= 403 (:status res))))
      (let [res (h {:uri "/api/kaj/input" :request-method :post
                    :headers {"tailscale-user-login" "alice@tailnet"
                              "host" "box.tail.ts.net"
                              "origin" "https://box.tail.ts.net"
                              "content-type" "application/json"}
                    :body (java.io.ByteArrayInputStream. (.getBytes "{\"pane_id\":1,\"text\":\"ls\\r\"}" "UTF-8"))})]
        (is (= 200 (:status res)))
        (is (map? (json/parse-string (body-str res) true)))))

    (testing "Lazy /term.cljs asset is linked in index.html and served cleanly"
      (let [idx (h {:uri "/" :request-method :get :headers {"tailscale-user-login" "alice@tailnet"}})
            term (h {:uri "/term.cljs" :request-method :get :headers {"tailscale-user-login" "alice@tailnet"}})
            term-txt (body-str term)]
        (is (= 200 (:status idx)))
        (is (str/includes? (body-str idx) "data-name=\"term\""))
        (is (= 200 (:status term)))
        (is (str/includes? term-txt "decode-delta"))
        (is (str/includes? term-txt "/api/kaj/input"))))))
