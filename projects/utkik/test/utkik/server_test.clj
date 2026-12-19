(ns utkik.server-test
  "The daemon over its real loopback socket: auth, push-reload, :wait,
  restart recovery, and the connector registry with the local connector."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [utkik.client :as client]
            [utkik.connector :as connector]
            [utkik.server :as server])
  (:import [java.net ServerSocket]))

(defn- temp-dir [] (str (fs/create-temp-dir {:prefix "utkik-server"})))

(defmacro with-daemon
  "Runs BODY with CTX bound to a daemon on a fresh temp dir (or DIR)."
  [[ctx & [dir opts]] & body]
  `(let [dir# (or ~dir (temp-dir))
         ;; Never the live varv or agy: only the local and test connectors run here.
         ~ctx (server/start! (merge {:dir dir# :connectors [:local :test]} ~opts))]
     (try ~@body
          (finally (server/stop! ~ctx)))))

(defn- req! [ctx command args] (client/request! (:dir ctx) command args))

(deftest files-and-auth
  (with-daemon [ctx]
    (let [dir (:dir ctx)
          token-file (fs/path dir "token")]
      (is (re-matches #"[0-9a-f]{64}" (str/trim (slurp (str token-file)))))
      (is (= #{"OWNER_READ" "OWNER_WRITE"} (set (map str (fs/posix-file-permissions token-file)))))
      (is (= (str (:port ctx)) (str/trim (slurp (str (fs/path dir "port"))))))
      (is (:pong (req! ctx :ping {}))))
    (testing "a wrong or missing token is refused, and nothing is written"
      (is (= :unauthorized (:error (client/call! (:dir ctx) {:command :ping :token "nope"}))))
      (is (= :unauthorized (:error (client/call! (:dir ctx) {:command :new-thread! :args {:title "x"} :token ""}))))
      (is (= 0 (:threads (req! ctx :ping {})))))
    (testing "a refusal is an :error with a message"
      (let [r (client/call! (:dir ctx) {:command :thread :args {:id "nope"}})]
        (is (= :not-found (:error r)))
        (is (string? (:message r))))
      (is (= :unknown-command (:error (client/call! (:dir ctx) {:command :fly!})))))))

(defn- listen!
  "A one-shot HTTP listener: [port promise-of-request-text]."
  []
  (let [ss (ServerSocket. 0)
        p (promise)]
    (future (with-open [ss ss
                        s (.accept ss)
                        in (io/reader (.getInputStream s))]
              (deliver p (str/join "\n" (take-while some? (repeatedly #(.readLine in)))))))
    [(.getLocalPort ss) p]))

(deftest push-reload
  (with-daemon [ctx]
    (let [[port got] (listen!)
          dead (let [s (ServerSocket. 0) p (.getLocalPort s)] (.close s) p)]
      (req! ctx :register-view! {:port port})
      (req! ctx :register-view! {:port dead})
      (is (= #{(str port) (str dead)} (set (map fs/file-name (fs/list-dir (client/listeners-dir (:dir ctx)))))))
      (req! ctx :new-thread! {:title "reload me"})
      (let [text (deref got 5000 nil)]
        (is (some-> text (str/starts-with? "POST ")))
        (is (some-> text (str/ends-with? "changed"))))
      (is (= #{(str port)} (set (map fs/file-name (fs/list-dir (client/listeners-dir (:dir ctx))))))
          "a port that refuses is forgotten"))))

(deftest wait-for-events
  (with-daemon [ctx]
    (let [cursor (:seq (req! ctx :ping {}))
          waiter (future (req! ctx :wait {:after cursor :timeout-s 10}))]
      (Thread/sleep 200)
      (is (not (realized? waiter)))
      (let [id (req! ctx :new-thread! {:title "wake up"})
            {:keys [events timeout] :as r} (deref waiter 5000 nil)]
        (is (false? timeout))
        (is (= id (:thread (first events))))
        (is (= (:cursor r) (:seq (peek events))))
        (testing "a thread filter and a timeout"
          (let [r (req! ctx :wait {:after (:cursor r) :timeout-s 1 :thread id})]
            (is (:timeout r))
            (is (empty? (:events r)))))
        (testing ":events pages the log"
          (is (= [:thread-upserted] (take 1 (map :kind (req! ctx :events {:thread id :after 0 :limit 1}))))))))))

(deftest restart-replays-the-log
  (let [dir (temp-dir)
        before (with-daemon [ctx dir]
                 (req! ctx :upsert-thread! {:source :obs :external-id "oom" :title "OOM"
                                            :cards [{:kind :choice :text "restart?" :options ["yes" "no"]}]})
                 (req! ctx :pick! {:thread "oom" :option 2})
                 (req! ctx :sections {}))]
    (with-daemon [ctx dir]
      (is (= before (req! ctx :sections {})))
      (is (= {:option 2 :label "no"} (dissoc (get-in (req! ctx :thread {:id "oom"}) [:cards 0 :draft]) :version))))))

(deftest local-connector
  (with-daemon [ctx]
    (is (= "local:L1" (req! ctx :new-thread! {:title "one" :body "first"})))
    (is (= "local:L2" (req! ctx :new-thread! {:title "two"})))
    (let [t (req! ctx :thread {:id "L1"})]
      (is (= ["first"] (map :text (:messages t))))
      (is (false? (:unread t)) "the owner's own thread starts read"))
    (req! ctx :upsert-card! {:thread "L1" :kind :choice :text "tea or coffee" :options ["tea" "coffee"]})
    (is (= :needs-decision (:bucket (req! ctx :thread {:id "L1"}))))
    (req! ctx :pick! {:thread "L1" :option 1})
    (req! ctx :send! {:thread "L1"})
    (let [t (req! ctx :thread {:id "L1"})]
      (is (= :resolved (:state (first (:cards t)))) "the local connector resolves what is sent")
      (is (= "1. tea" (:text (peek (:messages t))))))
    (req! ctx :cancel! {:thread "L2"})
    (is (= :cancelled (:work-state (req! ctx :thread {:id "L2"}))))
    (is (= :unsupported (:error (client/call! (:dir ctx) {:command :new-thread! :args {:source :nowhere :title "x"}}))))))

(deftest generic-source-without-connector
  (with-daemon [ctx]
    (req! ctx :upsert-thread! {:source :cron :external-id "backup" :title "Backup failed" :trouble "exit 3"
                               :cards [{:kind :approval :text "retry now?"}]})
    (let [cursor (:seq (req! ctx :ping {}))]
      (req! ctx :approve! {:thread "backup"})
      (testing "the decision is in the log for the script that follows :wait"
        (let [{:keys [events]} (req! ctx :wait {:after cursor :timeout-s 1 :thread "cron:backup"})]
          (is (some #(and (= :card-stepped (:kind %)) (= :approve (get-in % [:data :action]))) events))))
      (is (= :stuck (:bucket (req! ctx :thread {:id "backup"}))))
      (req! ctx :resolve-card! {:thread "backup" :card "1"})
      (is (= :resolved (:state (first (:cards (req! ctx :thread {:id "backup"})))))))))

(deftest connector-registry
  (let [log (atom [])]
    (connector/register! {:source :test
                          :start (fn [ctx] (swap! log conj [:start (fn? (:call ctx))]) :handle)
                          :stop (fn [h] (swap! log conj [:stop h]))
                          :dispatch (fn [ctx {:keys [action thread card]}]
                                      (swap! log conj [:dispatch action thread])
                                      (when (= :approve action)
                                        [{:command :append-message! :args {:thread thread :text "done upstream"}}]))})
    (try
      (with-daemon [ctx]
        (is (= [[:start true]] @log))
        (req! ctx :upsert-thread! {:source :test :external-id "1" :cards [{:kind :approval :text "ok?"}]})
        (req! ctx :approve! {:thread "test:1"})
        (is (= [:dispatch :approve "test:1"] (peek @log)))
        (is (= "done upstream" (:text (peek (:messages (req! ctx :thread {:id "test:1"}))))))
        (testing "a connector that throws marks the thread's trouble"
          (connector/register! (assoc (connector/connector :test) :dispatch (fn [_ _] (throw (ex-info "upstream down" {})))))
          (req! ctx :note! {:thread "test:1" :text "hello"})
          (is (str/includes? (str (:trouble (req! ctx :thread {:id "test:1"}))) "upstream down"))))
      (is (= [:stop :handle] (peek @log)))
      (finally (connector/unregister! :test)))))
