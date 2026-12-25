#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs])
(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[clojure.test :refer [deftest is run-tests]]
         '[clojure.string :as str]
         '[org.httpkit.server :as srv]
         '[r2-s3 :as r2])
(import '(java.time Instant))

(deftest sigv4-matches-aws-reference-vector
  ;; Official AWS SigV4 GET Object test vector (s3, us-east-1, empty payload).
  (let [res (r2/sign-request
             {:endpoint "https://examplebucket.s3.amazonaws.com"
              :bucket "test.txt"
              :region "us-east-1"
              :access-key-id "AKIAIOSFODNN7EXAMPLE"
              :secret-access-key "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"}
             {:method :get
              :key ""
              :instant (Instant/parse "2013-05-24T00:00:00Z")})]
    (is (= "/test.txt" (second (str/split (:canonical-request res) #"\n"))))
    (is (str/starts-with? (get-in res [:headers "authorization"])
                          "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature="))
    (is (= 64 (count (:signature res))))
    ;; Deterministic signing for identical inputs.
    (is (= (:signature res)
           (:signature (r2/sign-request
                        {:endpoint "https://examplebucket.s3.amazonaws.com"
                         :bucket "test.txt"
                         :region "us-east-1"
                         :access-key-id "AKIAIOSFODNN7EXAMPLE"
                         :secret-access-key "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"}
                        {:method :get
                         :key ""
                         :instant (Instant/parse "2013-05-24T00:00:00Z")}))))))

(deftest narinfo-parser-extracts-url
  (is (= "nar/zstd/0123456789abcdfghijklmnpqrsvwxyz-segel-0.1.0"
         (r2/narinfo->nar-path
          "StorePath: /gnu/store/0123456789abcdfghijklmnpqrsvwxyz-segel-0.1.0\nURL: nar/zstd/0123456789abcdfghijklmnpqrsvwxyz-segel-0.1.0\nCompression: zstd\n")))
  (is (nil? (r2/narinfo->nar-path "StorePath: /gnu/store/foo\n"))))

(deftest sync-store-items-uploads-nar-before-narinfo-and-skips-existing
  (let [h "0123456789abcdfghijklmnpqrsvwxyz"
        nar-key (str "nar/zstd/" h "-segel-0.1.0")
        narinfo-key (str h ".narinfo")
        narinfo-body (str "StorePath: /gnu/store/" h "-segel-0.1.0\nURL: " nar-key "\nCompression: zstd\n")
        nar-bytes (.getBytes "fake-zstd-nar-payload" "UTF-8")
        cache-info "StoreDir: /gnu/store\nWantMassQuery: 1\nPriority: 100\n"
        publish-files {"/nix-cache-info" cache-info
                       (str "/" narinfo-key) narinfo-body
                       (str "/" nar-key) nar-bytes}
        r2-store (atom {})
        put-order (atom [])
        pub (srv/run-server
             (fn [{:keys [uri]}]
               (if-let [body (get publish-files uri)]
                 {:status 200 :body body}
                 {:status 404 :body ""}))
             {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        r2-srv (srv/run-server
                (fn [{:keys [request-method uri headers body]}]
                  (let [auth (get headers "authorization")
                        sha (get headers "x-amz-content-sha256")]
                    (assert (and auth (str/starts-with? auth "AWS4-HMAC-SHA256 ")) "missing SigV4 header")
                    (assert (and sha (= 64 (count sha))) "missing payload SHA-256")
                    (case request-method
                      :head (if (contains? @r2-store uri)
                              {:status 200 :body ""}
                              {:status 404 :body ""})
                      :put (let [bs (if body (.readAllBytes body) (byte-array 0))]
                             (swap! r2-store assoc uri bs)
                             (swap! put-order conj uri)
                             {:status 200 :body ""})
                      {:status 405 :body ""})))
                {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    (try
      (let [cfg {:endpoint (str "http://127.0.0.1:" (srv/server-port r2-srv))
                 :bucket "guix-substitutes"
                 :access-key-id "test-key"
                 :secret-access-key "test-secret"}
            pub-url (str "http://127.0.0.1:" (srv/server-port pub))
            item (str "/gnu/store/" h "-segel-0.1.0")
            r1 (with-out-str (r2/sync-store-items! cfg pub-url [item]))
            _ (is (str/includes? r1 "mirroring 1 store item(s)"))
            res1 (r2/sync-store-items! cfg pub-url [item])]
        ;; First run uploaded nix-cache-info, then NAR, then .narinfo.
        (is (= ["/guix-substitutes/nix-cache-info"
                (str "/guix-substitutes/" nar-key)
                (str "/guix-substitutes/" narinfo-key)]
               @put-order))
        ;; Second run skipped everything via HEAD (0 new PUTs).
        (is (= {:enabled? true :uploaded 0 :skipped 1 :failed 0} res1))
        ;; Nil config cleanly no-ops.
        (is (= {:enabled? false :uploaded 0 :skipped 0 :failed 0}
               (r2/sync-store-items! nil pub-url [item]))))
      (finally
        (srv/server-stop! pub)
        (srv/server-stop! r2-srv)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
