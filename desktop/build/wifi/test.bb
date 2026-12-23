#!/usr/bin/env snabb
;; Pure parse/codec/boundary unit tests for desktop/lib/wifi.clj.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[clojure.test :refer [deftest is run-tests]])

(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[wifi])

(deftest verdict-handles-http-status-boundaries
  (is (= :online (wifi/verdict 204)))
  (doseq [code [200 301 302 303 307 308]]
    (is (= :portal (wifi/verdict code)) (str "portal status " code)))
  (doseq [code [nil 0 400 403 404 500 502 503 504]]
    (is (= :no-answer (wifi/verdict code)) (str "non-portal status " (pr-str code)))))

(deftest connected-state-matches-externally-managed-links
  (is (wifi/connected-state? "connected"))
  (is (wifi/connected-state? "connected (externally)"))
  (is (not (wifi/connected-state? "disconnected")))
  (is (not (wifi/connected-state? "connecting (getting IP configuration)")))
  (is (not (wifi/connected-state? nil))))

(deftest parse-added-uuid-and-key-mgmt
  (is (= "11111111-2222-3333-4444-555555555555"
         (wifi/parse-added-uuid "Connection 'Ho:me (1)' (11111111-2222-3333-4444-555555555555) successfully added.\n")))
  (is (nil? (wifi/parse-added-uuid "Error: invalid setting")))
  (is (= :sae (wifi/key-mgmt "WPA3")))
  (is (= :wpa-psk (wifi/key-mgmt "WPA2 WPA3")))
  (is (= :wpa-psk (wifi/key-mgmt "WPA2"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
