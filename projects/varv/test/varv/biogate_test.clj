(ns varv.biogate-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [varv.biogate :as biogate])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels ServerSocketChannel]))

(def sample-policy
  {:capability-gates
   {:biogate-socket "/tmp/unused.sock"
    :phone-origin-port 8444
    :rules
    {:system.switch {:action :root_system_switch :risk :danger :ttl-s 10
                     :phone-allowed false
                     :bind [:store-drv-path]}
     :vcs.push {:action :varv_vcs_push :risk :warn :ttl-s 10
                :phone-allowed true
                :bind [:repo :remote :bookmark :change-id]}}}})

(deftest canonical-args-deterministic-and-fail-closed
  (let [rule (biogate/rule-of sample-policy :vcs.push)]
    (is (= "bookmark=main;change-id=abc123;remote=origin;repo=guix"
           (biogate/canonical-args rule {:repo "guix" :remote "origin"
                                         :bookmark "main" :change-id "abc123"})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing required bound arg"
                          (biogate/canonical-args rule {:repo "guix" :remote "origin"})))))

(deftest phone-approve-url-respects-policy
  (let [push-rule (biogate/rule-of sample-policy :vcs.push)
        switch-rule (biogate/rule-of sample-policy :system.switch)]
    (is (= "https://asahi-guix.tail.ts.net:8444/approve/req-42"
           (biogate/phone-approve-url sample-policy push-rule "asahi-guix.tail.ts.net" "req-42")))
    (is (nil? (biogate/phone-approve-url sample-policy switch-rule "asahi-guix.tail.ts.net" "req-42")))))

(deftest gate-enforces-biogate-approval-and-refusal
  (let [tmp (str (fs/create-temp-dir {:prefix "varv-biogate-test-"}))
        sock (str tmp "/req.sock")
        fake-tok (apply str (repeat 96 "dead"))
        reply-atom (atom (str "OK " fake-tok))
        seen-reqs (atom [])
        srv (ServerSocketChannel/open StandardProtocolFamily/UNIX)
        pol (assoc-in sample-policy [:capability-gates :biogate-socket] sock)]
    (try
      (.bind srv (UnixDomainSocketAddress/of sock))
      (let [loop-fut (future
                       (try
                         (dotimes [_ 2]
                           (let [ch (.accept srv)]
                             (try
                               (let [buf (ByteBuffer/allocate 1024)
                                     n (.read ch buf)
                                     line (str/trim (String. (.array buf) 0 (max n 0) "UTF-8"))]
                                 (swap! seen-reqs conj line)
                                 (.write ch (ByteBuffer/wrap (.getBytes (str @reply-atom "\n") "UTF-8"))))
                               (finally (.close ch)))))
                         (catch Exception _ nil)))]
        (testing "approved request executes thunk with verified 384-hex token"
          (let [ran (atom nil)]
            (is (= :pushed
                   (biogate/gate! pol :vcs.push
                                  {:repo "guix" :remote "origin" :bookmark "main" :change-id "xyz"}
                                  (fn [cap] (reset! ran cap) :pushed))))
            (is (= fake-tok (:token @ran)))
            (is (str/starts-with? (first @seen-reqs) "REQ varv_vcs_push 10 "))))
        (testing "denied request blocks execution and throws :capability-denied"
          (reset! reply-atom "DENIED tap ambush")
          (let [ran (atom false)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"capability denied"
                                  (biogate/gate! pol :vcs.push
                                                 {:repo "guix" :remote "origin" :bookmark "main" :change-id "xyz"}
                                                 (fn [_] (reset! ran true)))))
            (is (false? @ran))))
        @loop-fut)
      (testing "unreachable biogate socket fails closed"
        (let [bad-pol (assoc-in sample-policy [:capability-gates :biogate-socket] (str tmp "/missing.sock"))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"capability denied"
                                (biogate/gate! bad-pol :vcs.push
                                               {:repo "guix" :remote "origin" :bookmark "main" :change-id "xyz"}
                                               (fn [_] :never))))))
      (finally
        (.close srv)
        (fs/delete-tree tmp)))))
