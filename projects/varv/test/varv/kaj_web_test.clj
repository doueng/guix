(ns varv.kaj-web-test
  (:require [babashka.fs :as fs]
            [babashka.http-client.websocket :as ws]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [org.httpkit.server :as server]
            [varv.kaj :as kaj]
            [varv.props :as props]
            [varv.web :as web])
  (:import [java.nio ByteBuffer]
           [java.util Base64]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(defn- body-str [res]
  (let [b (:body res)]
    (cond (string? b) b
          (bytes? b) (String. ^bytes b "UTF-8")
          :else (slurp b))))

(defn- b64 ^String [^bytes b]
  (.encodeToString (Base64/getEncoder) b))

(defn- poll-q [^LinkedBlockingQueue q ms]
  (.poll q ms TimeUnit/MILLISECONDS))

(deftest kaj-web-auth-csrf-csp-and-lazy-term-asset
  ;; Stub the forwards: the real ones type into the live Kaj's pane 1 (T589).
  (let [sent (atom [])
        h (web/handler "/tmp/nonexistent-varv-conv" (constantly "alice@tailnet") "/tmp/nonexistent-varv-super")]
   (with-redefs [kaj/send-input! (fn [pid text] (swap! sent conj [:input pid text]) {:ok true})
                 kaj/paste! (fn [pid text] (swap! sent conj [:paste pid text]) {:ok true})]
    (testing "Tailscale owner header required for /api/kaj/status and /api/kaj/ws"
      (is (= 403 (:status (h {:uri "/api/kaj/status" :request-method :get :headers {}}))))
      (is (= 403 (:status (h {:uri "/api/kaj/ws" :request-method :get :headers {}}))))
      (let [res (h {:uri "/api/kaj/status" :request-method :get
                    :headers {"tailscale-user-login" "alice@tailnet"}})]
        (is (= 200 (:status res)))
        (is (map? (json/parse-string (body-str res) true)))))

    (testing "Cross-origin /api/kaj/ws is rejected with 403"
      (let [res (h {:uri "/api/kaj/ws" :request-method :get
                    :headers {"tailscale-user-login" "alice@tailnet"
                              "host" "box.tail.ts.net"
                              "origin" "https://evil.example"}})]
        (is (= 403 (:status res)))))

    (testing "POST /api/kaj/ctl, /api/kaj/input, and /api/kaj/paste enforce same-origin CSRF gate"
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
      (let [res (h {:uri "/api/kaj/paste" :request-method :post
                    :headers {"tailscale-user-login" "alice@tailnet"
                              "host" "box.tail.ts.net"
                              "origin" "https://evil.example"
                              "content-type" "application/json"}
                    :body (java.io.ByteArrayInputStream. (.getBytes "{\"pane_id\":1,\"text\":\"hello\"}" "UTF-8"))})]
        (is (= 403 (:status res))))
      (let [res (h {:uri "/api/kaj/input" :request-method :post
                    :headers {"tailscale-user-login" "alice@tailnet"
                              "host" "box.tail.ts.net"
                              "origin" "https://box.tail.ts.net"
                              "content-type" "application/json"}
                    :body (java.io.ByteArrayInputStream. (.getBytes "{\"pane_id\":1,\"text\":\"ls\\r\"}" "UTF-8"))})]
        (is (= 200 (:status res)))
        (is (map? (json/parse-string (body-str res) true))))
      (let [res (h {:uri "/api/kaj/paste" :request-method :post
                    :headers {"tailscale-user-login" "alice@tailnet"
                              "host" "box.tail.ts.net"
                              "origin" "https://box.tail.ts.net"
                              "content-type" "application/json"}
                    :body (java.io.ByteArrayInputStream. (.getBytes "{\"pane_id\":1,\"text\":\"hello\"}" "UTF-8"))})]
        (is (= 200 (:status res)))
        (is (map? (json/parse-string (body-str res) true))))
      (is (= [[:input 1 "ls\r"] [:paste 1 "hello"]] @sent)
          "only the same-origin requests are forwarded"))

    (testing "CSP allows wss: alongside 'self' in connect-src for iOS Safari / WebKit"
      (let [idx (h {:uri "/" :request-method :get :headers {"tailscale-user-login" "alice@tailnet"}})
            csp (get-in idx [:headers "Content-Security-Policy"])]
        (is (= 200 (:status idx)))
        (is (str/includes? csp "connect-src 'self' wss:;"))
        (is (str/includes? (body-str idx) "data-name=\"term\"")))))))

(def ^:private gen-delta-header
  "A header with some of the later fields left out, as older callers do."
  (gen/let [base (gen/hash-map :pane-id (gen/one-of [(gen/elements [0 1 32767 32768 65535]) (gen/choose 0 65535)])
                               :gen (gen/one-of [(gen/elements [1 4294967295 4294967296 Long/MAX_VALUE]) gen/nat])
                               :cols (gen/choose 1 1024) :rows (gen/choose 1 512)
                               :cursor-x (gen/choose -32768 32767) :cursor-y (gen/choose -32768 32767))
            later (gen/hash-map :keyframe? gen/boolean :cursor-vis? gen/boolean :has-structured-val? gen/boolean
                                :alt-screen? gen/boolean :predict-echo-ok? gen/boolean
                                :app-kind (gen/one-of [(gen/choose 0 10) (gen/elements [127 128 255])]))
            omitted (gen/set (gen/elements (keys later)))]
    (apply dissoc (merge base later) omitted)))

(deftest kaj-delta-header-property
  (props/check
   "every header field survives the wire, an omitted one as 0 or false, at the bytes sgtg2.zig puts it" 200
   (prop/for-all [m gen-delta-header]
     (let [raw (kaj/encode-delta-frame m)
           hdr (kaj/parse-delta-header raw)
           want (merge {:keyframe? false :cursor-vis? false :has-structured-val? false
                        :alt-screen? false :predict-echo-ok? false :app-kind 0} m)
           bit (fn [n] (bit-test (aget ^bytes raw 18) n))]
       (props/reached! (if (contains? m :app-kind) (if (> (:app-kind m) 126) :high-kind :kind) :no-kind))
       (and (= want (select-keys hdr (keys want)))
            (= 22 (alength ^bytes raw))
            (= (:app-kind want) (bit-and 0xFF (aget ^bytes raw 19)))
            (= [(:alt-screen? want) (:predict-echo-ok? want)] [(bit 4) (bit 5)]))))
   :reach #{:high-kind :kind :no-kind}))

(deftest kaj-binary-delta-encode-decode-roundtrip
  (let [raw (kaj/encode-delta-frame
             {:pane-id 7
              :gen 4294967299
              :cols 100
              :rows 36
              :cursor-x 12
              :cursor-y 4
              :keyframe? true
              :cursor-vis? true
              :has-structured-val? true
              :rows-map {0 [{:fg 0xFFF4D6CD :bg 0xFF2E1E1E :attrs 0x0001 :text "hello "}
                            {:fg 0xFF89B4FA :bg 0xFF313244 :attrs 0x0122 :text "λ─world"}]
                         4 [{:fg 0xFFA6E3A1 :bg 0xFF2E1E1E :attrs 0 :text "skal> "}]}})
        hdr (kaj/parse-delta-header raw)
        dec (kaj/decode-delta-frame raw)]
    (is (bytes? raw))
    (is (= 7 (:pane-id hdr)))
    (is (= 4294967299 (:gen hdr)))
    (is (= 100 (:cols hdr)))
    (is (= 36 (:rows hdr)))
    (is (= 12 (:cursor-x hdr)))
    (is (= 4 (:cursor-y hdr)))
    (is (true? (:keyframe? hdr)))
    (is (true? (:cursor-vis? hdr)))
    (is (false? (:deflate? hdr)))
    (is (true? (:has-structured-val? hdr)))
    (is (= 2 (:changed-rows hdr)))
    (is (= [{:fg 0xFFF4D6CD :bg 0xFF2E1E1E :attrs 0x0001 :text "hello "}
            {:fg 0xFF89B4FA :bg 0xFF313244 :attrs 0x0122 :text "λ─world"}]
           (get-in dec [:rows-map 0])))
    (is (= [{:fg 0xFFA6E3A1 :bg 0xFF2E1E1E :attrs 0 :text "skal> "}]
           (get-in dec [:rows-map 4])))
    (is (nil? (kaj/parse-delta-header (byte-array 21)))))
  (testing "u16 changed-rows supports tall panes (>255 rows up to MAX_ROWS=512)"
    (let [rows-map (into {} (for [r (range 300)] [r [{:text (str "row-" r)}]]))
          raw (kaj/encode-delta-frame {:pane-id 2 :gen 9 :cols 80 :rows 300
                                       :keyframe? true :rows-map rows-map})
          dec (kaj/decode-delta-frame raw)]
      (is (= 300 (:changed-rows dec)))
      (is (= 300 (count (:rows-map dec))))
      (is (= "row-299" (-> dec :rows-map (get 299) first :text))))))

(deftest kaj-ws-backpressure-coalescing-and-sub-reset
  (let [mk (fn [pid gen txt]
             (let [b (kaj/encode-delta-frame {:pane-id pid :gen gen :keyframe? (= gen 1)
                                              :cursor-vis? true
                                              :rows-map {0 [{:text txt}]}})]
               {:bytes b :header (kaj/parse-delta-header b)}))
        s0 (web/kaj-ws-init "1")
        [s1 b1] (web/kaj-ws-on-frame s0 (mk 1 1 "g1"))
        [s2 b2] (web/kaj-ws-on-frame s1 (mk 1 2 "g2"))
        [s3 b3] (web/kaj-ws-on-frame s2 (mk 1 3 "g3"))
        [s4 b4] (web/kaj-ws-on-frame s3 (mk 1 4 "g4"))
        [s4-dup b4-dup] (web/kaj-ws-on-frame s4 (mk 1 4 "g4"))]
    (testing "First two generations send immediately (<= 2 in-flight window)"
      (is (= 1 (:gen (kaj/parse-delta-header b1))))
      (is (= 1 (:in-flight s1)))
      (is (= 2 (:gen (kaj/parse-delta-header b2))))
      (is (= 2 (:in-flight s2))))

    (testing "Further frames while 2 are unacked coalesce to latest pending frame"
      (is (nil? b3))
      (is (= 3 (get-in s3 [:pending-frame :gen])))
      (is (nil? b4))
      (is (= 4 (get-in s4 [:pending-frame :gen])))
      (is (= 2 (:in-flight s4)))
      (is (nil? b4-dup)))

    (testing "ACK immediately flushes coalesced gen 4 (skipping dropped gen 3)"
      (let [[s5 b5] (web/kaj-ws-on-ack s4 1)
            [s6 b6] (web/kaj-ws-on-ack s5 4)]
        (is (= 4 (:gen (kaj/parse-delta-header b5))))
        (is (= 4 (:last-gen s5)))
        (is (= 2 (:in-flight s5)))
        (is (nil? (:pending-frame s5)))
        (is (nil? b6))
        (is (= 0 (:in-flight s6)))))

    (testing "sub resets gen, in-flight window, and table hash for new pane"
      (let [s-sub (web/kaj-ws-on-sub (assoc s4 :last-table-hash 123) 2)
            [s-next b-next] (web/kaj-ws-on-frame s-sub (mk 2 1 "pane2"))]
        (is (= "2" (:pane-id s-sub)))
        (is (= 0 (:in-flight s-sub)))
        (is (true? (:need-keyframe s-sub)))
        (is (= 2 (:pane-id (kaj/parse-delta-header b-next))))
        (is (= 1 (:gen (kaj/parse-delta-header b-next))))
        (is (= 1 (:in-flight s-next)))))))

(deftest kaj-ws-live-binary-streaming-ack-table-and-ctl
  (let [tmp (str (fs/create-temp-dir {:prefix "kaj-ws-test"}))
        vals-dir (str (fs/create-dirs (fs/path tmp "values")))
        pane-frames (atom {1 (kaj/encode-delta-frame
                              {:pane-id 1 :gen 1 :cols 80 :rows 24 :cursor-x 2 :cursor-y 0
                               :keyframe? true :cursor-vis? true :has-structured-val? true
                               :rows-map {0 [{:fg 0xFFF4D6CD :bg 0xFF2E1E1E :attrs 1 :text "pane1-g1"}]}})
                           2 (kaj/encode-delta-frame
                              {:pane-id 2 :gen 1 :cols 90 :rows 30 :cursor-x 0 :cursor-y 1
                               :keyframe? true :cursor-vis? true :has-structured-val? true
                               :rows-map {0 [{:fg 0xFFA6E3A1 :bg 0xFF2E1E1E :attrs 0 :text "pane2-kf"}]}})})
        status-atom (atom {:ok true :active 0
                           :tabs [{:id 1 :title "skal"} {:id 2 :title "shell"}]})
        inputs (atom [])
        pastes (atom [])
        ctls (atom [])
        bin-q (LinkedBlockingQueue.)
        txt-q (LinkedBlockingQueue.)]
    (spit (str (fs/path vals-dir "1.edn"))
          (pr-str {:table {:cols ["name" "size"] :total 2 :rows [["a.clj" "120"] ["b.clj" "40"]]}}))
    (spit (str (fs/path vals-dir "2.edn"))
          (pr-str {:table {:cols ["host" "up"] :total 1 :rows [["asahi" "true"]]}}))
    (try
      (with-redefs [kaj/values-dir (constantly vals-dir)
                    kaj/status (fn ([] @status-atom) ([_] @status-atom))
                    kaj/pane-frame (fn
                                     ([pid] (kaj/pane-frame nil pid))
                                     ([_ pid]
                                      (let [id (parse-long (str pid))
                                            raw (get @pane-frames id)
                                            tbl (kaj/read-pane-table pid)]
                                        (if raw
                                          (cond-> {:ok true :pane_id id :delta_b64 (b64 raw)}
                                            tbl (assoc :table tbl))
                                          {:ok false :error "no-pane"}))))
                    kaj/send-input! (fn
                                      ([pid txt] (kaj/send-input! nil pid txt))
                                      ([_ pid txt]
                                       (swap! inputs conj [(str pid) txt])
                                       {:ok true}))
                    kaj/paste! (fn
                                 ([pid txt] (kaj/paste! nil pid txt))
                                 ([_ pid txt]
                                  (swap! pastes conj [(str pid) txt])
                                  {:ok true :bracketed true}))
                    kaj/ctl! (fn
                               ([req] (kaj/ctl! nil req))
                               ([_ req]
                                (swap! ctls conj req)
                                (swap! status-atom update :tabs conj {:id 3 :title "new"})
                                {:ok true :pane_id 3}))]
        (let [app (web/handler "/tmp/nonexistent-varv-conv" (constantly "alice@tailnet") "/tmp/nonexistent-varv-super")
              srv (server/run-server app {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
              port (server/server-port srv)
              client (ws/websocket
                      {:uri (str "ws://127.0.0.1:" port "/api/kaj/ws?pane=1")
                       :headers {"tailscale-user-login" "alice@tailnet"
                                 "origin" (str "https://127.0.0.1:" port)}
                       :on-message (fn [_ data _]
                                     (if (instance? ByteBuffer data)
                                       (let [arr (byte-array (.remaining ^ByteBuffer data))]
                                         (.get ^ByteBuffer data arr)
                                         (.offer bin-q arr))
                                       (.offer txt-q (json/parse-string (str data) true))))})]
          (try
            (testing "Initial connect pushes raw binary keyframe + status + structured skal table"
              (let [b1 (poll-q bin-q 2000)
                    d1 (kaj/decode-delta-frame b1)
                    t1 (poll-q txt-q 2000)
                    t2 (poll-q txt-q 2000)
                    by-type (into {} (map (juxt :type identity) [t1 t2]))]
                (is (bytes? b1))
                (is (= 1 (:pane-id d1)))
                (is (= 1 (:gen d1)))
                (is (= "pane1-g1" (-> d1 :rows-map (get 0) first :text)))
                (is (= "status" (get-in by-type ["status" :type])))
                (is (= 2 (count (get-in by-type ["status" :tabs]))))
                (is (= ["name" "size"] (get-in by-type ["table" :table :cols])))))

            (testing "Backpressure window holds gen 3/4 when 2 frames are unacked, flushes coalesced gen 4 on ACK"
              (swap! pane-frames assoc 1
                     (kaj/encode-delta-frame {:pane-id 1 :gen 2 :cursor-vis? true
                                              :rows-map {0 [{:text "pane1-g2"}]}}))
              (let [b2 (poll-q bin-q 2000)]
                (is (= 2 (:gen (kaj/parse-delta-header b2)))))
              ;; Now in-flight == 2 (gen 1 and gen 2 unacked). Push gen 3 then gen 4.
              (swap! pane-frames assoc 1
                     (kaj/encode-delta-frame {:pane-id 1 :gen 3 :cursor-vis? true
                                              :rows-map {0 [{:text "pane1-g3"}]}}))
              (Thread/sleep 120)
              (swap! pane-frames assoc 1
                     (kaj/encode-delta-frame {:pane-id 1 :gen 4 :cursor-vis? true
                                              :rows-map {0 [{:text "pane1-g4"}]}}))
              (Thread/sleep 120)
              (is (nil? (poll-q bin-q 150)) "no frame sent while 2 frames remain unacked")
              ;; Send ACK for gen 1 -> coalesced gen 4 flushes immediately
              (ws/send! client (json/generate-string {:type "ack" :gen 1}))
              (let [b4 (poll-q bin-q 2000)
                    d4 (kaj/decode-delta-frame b4)]
                (is (= 4 (:gen d4)))
                (is (= "pane1-g4" (-> d4 :rows-map (get 0) first :text))))
              ;; Ack gen 4 to clear window
              (ws/send! client (json/generate-string {:type "ack" :gen 4})))

            (testing "WS input, paste, and ctl commands forward to kaj and push updated status"
              (ws/send! client (json/generate-string {:type "input" :pane_id 1 :text "ls\r"}))
              (ws/send! client (json/generate-string {:type "paste" :pane_id 1 :text "multi\nline"}))
              (ws/send! client (json/generate-string {:type "ctl" :cmd "tab.new"}))
              (let [st (poll-q txt-q 2000)]
                (is (= "status" (:type st)))
                (is (= 3 (count (:tabs st))))
                (is (= [["1" "ls\r"]] @inputs))
                (is (= [["1" "multi\nline"]] @pastes))
                (is (= "tab.new" (:cmd (first @ctls))))))

            (testing "Updated ~/.local/state/kaj/values/<id>.edn triggers structured table push"
              (spit (str (fs/path vals-dir "1.edn"))
                    (pr-str {:table {:cols ["name" "size"] :total 1 :rows [["c.clj" "999"]]}}))
              (let [tbl-msg (poll-q txt-q 2000)]
                (is (= "table" (:type tbl-msg)))
                (is (= [["c.clj" "999"]] (get-in tbl-msg [:table :rows])))))

            (testing "WS sub switches pane, resets gen, and immediately sends keyframe + pane table"
              (ws/send! client (json/generate-string {:type "sub" :pane_id 2}))
              (let [bp2 (poll-q bin-q 2000)
                    dp2 (kaj/decode-delta-frame bp2)
                    tp2 (poll-q txt-q 2000)]
                (is (= 2 (:pane-id dp2)))
                (is (= 1 (:gen dp2)))
                (is (true? (:keyframe? dp2)))
                (is (= "pane2-kf" (-> dp2 :rows-map (get 0) first :text)))
                (is (= "table" (:type tp2)))
                (is (= 2 (:pane_id tp2)))
                (is (= ["host" "up"] (get-in tp2 [:table :cols])))))

            (finally
              (try (ws/close! client) (catch Throwable _ nil))
              (server/server-stop! srv)))))
      (finally
        (fs/delete-tree tmp)))))
