(ns varv.super-test
  (:require [varv.hermetic :as hermetic :refer [wait-for]]
            [babashka.fs :as fs]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.super.pane :as pane]
            [varv.super.process :as process]
            [varv.super.sandbox :as sandbox]
            [varv.super.voice :as voice]
            [babashka.process]
            [cheshire.core]
            [varv.super.model :as model]
            [varv.super.notify :as notify]
            [varv.super.store :as store]
            [varv.super.workspace :as workspace]
            [varv.tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(def ^:private opened
  "Controller dir to the open! specs its stub launch saw, each with the token."
  (atom {}))

(def ^:private controllers "Controller dir to the controller." (atom {}))

(defn- stub-launch
  "A launch that makes plain directories under WORKSPACES and records each
  open! for DIR, so a Worker runs on a real wf run with no jj or Emacs."
  [dir workspaces]
  {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path workspaces (str (:thread w) "-" (:generation w))))))
   :open! (fn [spec] (swap! opened update dir (fnil conj []) spec) (str "buf-" (:conversation spec)))
   :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)})

(defn- with-controller [f]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-conv"}))
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :launch (stub-launch dir (str (fs/create-temp-dir {:prefix "varv-super-ws"})))})]
    (swap! controllers assoc dir c)
    (try (f c dir conversations)
         (finally (super/stop! c) (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(defn- call [dir request] (client/call! dir request))

(defn- run-worker
  "Start a Worker on THREAD under a controller from with-controller and take
  its brief from the mailbox, as its session would. Returns its token."
  [dir thread]
  (let [c (get @controllers dir)
        w (:id (:ok (call dir {:command :start-worker! :args {:thread thread :workflow :investigation :brief "look" :repo (str (fs/home))}})))
        mailbox (fs/path (:conversations c) (str "super-" w) "mailbox")]
    (wait-for #(seq (fs/glob mailbox "*.json")))
    (doseq [f (fs/glob mailbox "*.json")] (fs/delete f))
    (wait-for #(every? (fn [o] (= :done (:state o))) (vals (:outbox @(:state c)))))
    (:token (last (get @opened dir)))))

(defn- thread-with-ask
  "A thread, a Worker on it and one open ask. Returns the Worker's token and
  the thread's asks-version."
  [dir]
  (call dir {:command :thread! :args {:title "Alt+W closes windows everywhere"}})
  (let [token (run-worker dir "T1")]
    (call dir {:token token :command :ask! :args {:kind :question :text "Keep Ctrl+Alt+W as an alias?"
                                                     :options [{:id "no" :label "No"} {:id "week" :label "Yes, for a week"}]
                                                     :stopped true}})
    {:token token :version (:asks-version (:ok (call dir {:command :thread :args {:id "T1"}})))}))

(deftest reads-show-a-worker-waiting-while-its-stopped-ask-is-open
  (with-controller
    (fn [c dir _]
      (let [{:keys [version]} (thread-with-ask dir)
            read (fn [] [(:state (:ok (call dir {:command :worker :args {:id "W1"}})))
                         (:state (last (:workers (:ok (call dir {:command :thread :args {:id "T1"}})))))
                         (:execution (first (:ok (call dir {:command :threads}))))])]
        (is (= [:waiting :waiting :waiting] (read)) "the Worker, its thread's list and the thread's execution agree")
        (is (= :working (get-in @(:state c) [:workers "W1" :state])) "from the ask, not from a stored state")
        (call dir {:command :reply! :args {:thread "T1" :asks-version version :picks {"a1" "no"}}})
        (is (= [:working :working :working] (read)))))))

(deftest a-command-that-fails-after-its-events-leaves-no-row
  (let [db (store/open nil)
        state (store/replay db)]
    (is (thrown? Exception
                 (with-redefs [model/decide (fn [& _] {:events [{:kind :thread-created :thread "T1" :data {:id "T1" :title "x"}} {:kind nil}]
                                                       :result "T1"})]
                   (store/commit! db state :owner {:id "c1" :command :thread! :args {:title "x"}}))))
    (is (empty? (store/events db)))
    (is (= model/empty-state (store/replay db)))
    (is (= "T1" (:result (store/commit! db state :owner {:id "c1" :command :thread! :args {:title "x"}})))
        "the id is free again, so a retry runs")
    (store/close! db)))

(deftest an-ask-notifies-once-and-its-answer-closes-the-notification
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super"}))
        log (atom [])
        c (super/start! {:dir dir :conversations (str (fs/create-temp-dir {:prefix "varv-super-conv"})) :scan-ms 10
                         :policy {:notify-delay-seconds 0}
                         :notify {:show! (fn [n _] (swap! log conj [:show (:summary n) (:body n) (:urgency n)]) {})
                                  :close! (fn [shown] (swap! log conj [:close (:key shown)]))}
                         :launch (stub-launch dir (str (fs/create-temp-dir {:prefix "varv-super-ws"})))})]
    (swap! controllers assoc dir c)
    (try
      (let [{:keys [version]} (thread-with-ask dir)]
        (is (wait-for #(seq @log)))
        (is (= [[:show "T1 needs you: Alt+W closes windows everywhere" "Keep Ctrl+Alt+W as an alias?  [No | Yes, for a week]" :normal]]
               @log))
        (call dir {:command :reply! :args {:thread "T1" :asks-version version :picks {"a1" "no"}}})
        (is (wait-for #(= [:close "T1"] (last @log))))
        (is (= 2 (count @log)) "the reply's other commits notify nothing"))
      (finally (super/stop! c) (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-retired-event-kind-folds-to-nothing-and-an-unknown-one-throws
  (let [state (model/fold model/empty-state {:seq 1 :at "t" :kind :thread-created :thread "T1" :data {:id "T1" :title "x"}})]
    (is (= state (model/fold state {:seq 2 :at "t" :kind :message-routed :thread nil :data {:outbox "o1"}})))
    (is (= :unknown-event (:error (ex-data (try (model/fold state {:seq 3 :at "t" :kind :no-such-kind :data {}})
                                                (catch Exception e e))))))))

(defn- restartable
  "Options for a controller on a new directory that a test stops and starts again."
  []
  (let [root (fs/create-temp-dir {:prefix "super-signals"})
        dir (str (fs/path root "controller"))]
    {:dir dir :conversations (str (fs/path root "conversations")) :scan-ms 10
     :launch (stub-launch dir (str (fs/path root "workspaces")))}))

(deftest a-restarted-controller-does-not-notify-what-it-replays
  (let [{:keys [dir] :as opts} (restartable)
        log (atom [])
        c (super/start! opts)]
    (swap! controllers assoc dir c)
    (try
      (let [{:keys [token]} (thread-with-ask dir)]
        (Thread/sleep 20)
        (super/stop! c)
        (let [c2 (with-redefs [notify/replay-grace-ms 0]
                   (super/start! (assoc opts :policy {:notify-delay-seconds 0}
                                        :notify {:show! (fn [n _] (swap! log into (filter #(= :ask (first %)) (:keys n))) {}) :close! (fn [_])})))]
          (swap! controllers assoc dir c2)
          (try
            (is (wait-for #(contains? (:notified @(:state c2)) [:ask "a1"])) "the replayed ask is recorded")
            (Thread/sleep 100)
            (is (= [] @log) "but not shown")
            (testing "a live ask is shown once"
              (call dir {:token token :command :ask! :args {:kind :question :text "And Cmd+W?" :options [{:id "y" :label "Yes"}]}})
              (is (wait-for #(seq @log)))
              (Thread/sleep 100)
              (is (= [[:ask "a2"]] @log)))
            (finally (super/stop! c2)))))
      (finally (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-usage-limit-pauses-sessions-holds-their-mail-and-resumes-them-staggered-across-a-restart
  (let [{:keys [dir conversations] :as opts} (restartable)
        real (System/currentTimeMillis)
        clock (atom (- real 600000))
        opts (assoc opts :now #(deref clock))
        c (super/start! opts)
        router-root (str (fs/path conversations "router"))
        w-root (str (fs/path conversations "super-W1"))
        limit! (fn [root at] (varv.inbox/announce! {:root root :limit {:at at :until (+ at 60000) :window "5-hour" :text "You've hit your 5-hour limit"}} false))
        texts (fn [root] (mapv :text (varv.inbox/pending root)))
        paused (fn [c] (set (map first (model/pauses @(:state c)))))]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :register-router! :args {:conversation "router"}})
      (call dir {:command :thread! :args {:title "limited"}})
      (run-worker dir "T1")
      (limit! router-root (- real 300000))
      (limit! w-root (- real 300000))
      (is (wait-for #(= #{"router" "W1"} (paused c))) "observe-limits! pauses both from agent.json")
      (call dir {:command :say! :args {:text "hello" :origin :emacs}})
      (call dir {:command :steer! :args {:thread "T1" :text "also this"}})
      (Thread/sleep 100)
      (is (= [] (texts router-root) (texts w-root)) "their mail is held")
      (let [{:keys [router sections]} (:ok (call dir {:command :sections}))]
        (is (str/starts-with? (:line router) "Router paused until "))
        (is (str/ends-with? (:line router) ", 5-hour limit"))
        (is (str/starts-with? (:line (first (:threads (first sections)))) "paused until "))
        (is (str/includes? (pane/header {:badge 0 :router router} nil) "Router paused until ")))
      (super/stop! c)
      (reset! clock real)
      (let [c2 (super/start! opts)]
        (swap! controllers assoc dir c2)
        (try
          (is (wait-for #(= #{"W1"} (paused c2))) "after the restart the Router, due first, resumes")
          (is (wait-for #(= 2 (count (texts router-root)))))
          (let [[hello resumed] (texts router-root)]
            (is (str/includes? hello "hello") "the held message first")
            (is (str/includes? resumed "[Resumed] The usage limit has reset.")))
          (Thread/sleep 200)
          (is (= #{"W1"} (paused c2)) "the Worker waits out the stagger")
          (swap! clock + 46000)
          (is (wait-for #(empty? (paused c2))))
          (is (wait-for #(= 2 (count (texts w-root)))))
          (is (str/includes? (first (texts w-root)) "also this"))
          (is (str/starts-with? (second (texts w-root)) "[Resumed]"))
          (is (= :working (get-in @(:state c2) [:workers "W1" :state])) "a pause fails nothing")
          (doseq [root [router-root w-root] m (varv.inbox/pending root)] (varv.inbox/ack! {:root root} (:id m)))
          (let [launched (count (get @opened dir))]
            (limit! w-root (- real 1000))
            (is (wait-for #(= #{"W1"} (paused c2))) "a second limit right after resuming pauses again")
            (is (= "W1" (:ok (call dir {:command :resume! :args {:thread "T1"}}))) "u in the Inbox resumes it now")
            (is (empty? (paused c2)))
            (is (wait-for #(some (fn [t] (str/includes? t "The person resumed you")) (texts w-root))))
            (is (= launched (count (get @opened dir))) "without reopening its session"))
          (limit! router-root (- real 1000))
          (is (wait-for #(= #{"router"} (paused c2))))
          (call dir {:command :pause-ended! :args {:subject "router" :how :cancel}})
          (is (empty? (paused c2)) "varv inbox unpause router lifts the pause")
          (Thread/sleep 100)
          (is (= [] (texts router-root)) "and owes it no [Resumed] row")
          (finally (super/stop! c2))))
      (finally (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-cancel-while-the-launch-makes-the-workspace-stops-the-launch-and-owes-its-cleanup
  ;; T231/T261: cancelled before :worker-prepared!, the Worker ended at once
  ;; with nothing owed; the launch's record was then refused, so its
  ;; workspace and wf run leaked.
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-conv"}))
        ws (str (fs/create-temp-dir {:prefix "varv-super-ws"}))
        entered (promise)
        go (promise)
        launch (-> (stub-launch dir ws)
                   (update :workspace! (fn [make] (fn [d w] (deliver entered true) @go (make d w)))))
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :launch launch})]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "cancel mid-launch"}})
      (let [started (future (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}}))]
        (is (deref entered 5000 false) "the launch is making the workspace")
        (call dir {:command :cancel! :args {:thread "T1" :reason "not now"}})
        (is (wait-for #(= :cancelled (get-in @(:state c) [:workers "W1" :state]))) "nothing to tell, so the cancel ends at once")
        (deliver go true)
        (is (:ok (deref started 10000 nil)) "the start answers")
        (let [w (get-in @(:state c) [:workers "W1"])]
          (is (some? (:workspace w)) "the launch's record lands")
          (is (some? (:wf-run w)))
          (is (every? (set (:owes w)) [:close-wf :retire]) "its end owes their cleanup")
          (is (= :cancelled (:state w))))
        (is (empty? (get @opened dir)) "no session opens for it"))
      (finally (super/stop! c) (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-deadline-fires-once-across-a-controller-restart
  (let [{:keys [dir conversations] :as opts} (restartable)
        clock (atom (System/currentTimeMillis))
        log (atom [])
        opts (-> opts (assoc :now #(deref clock) :policy {:notify-delay-seconds 5}
                             :notify {:show! (fn [n _] (swap! log conj (:summary n)) {}) :close! (fn [_])})
                 (update :launch assoc :host-up? (constantly false)
                         :open! (fn [_] (throw (ex-info "no host" {:error :no-host})))))
        c (super/start! opts)
        fired (fn [c] (mapv (comp (juxt :kind :subject) :data) (filter #(= :timer-fired (:kind %)) (store/events (:db c)))))
        row (fn [c] (select-keys (first (mapcat :threads (:sections (:ok (call dir {:command :sections}))))) [:section :line]))]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "slow start"}})
      (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}})
      (is (= :starting (get-in @(:state c) [:workers "W1" :state])))
      (swap! clock + (* 9 60000))
      (Thread/sleep 50)
      (is (= [] (fired c)) "not before the deadline")
      (super/stop! c)
      (swap! clock + 61000)
      (let [c2 (super/start! opts)]
        (try
          (is (wait-for #(= 1 (count (fired c2)))) "the restarted controller notifies once past the deadline")
          (swap! clock + (* 60 60000))
          (Thread/sleep 50)
          (is (= [[:notify [:needs-human "W1"]]] (fired c2)) "the person is told once")
          (is (= {:section :needs-attention :line "W1 has been starting for 10 minutes and its session has not opened."} (row c2)))
          (is (= ["T1 needs you: slow start"] @log))
          (is (= :starting (get-in @(:state c2) [:workers "W1" :state])) "nothing is killed")
          (testing "a cancel that the Worker does not obey is told the same way"
            (with-redefs [model/cancel-owed? (constantly true) varv.inbox/agent (constantly {:pid 1 :start 1})]
              (call dir {:command :cancel! :args {:thread "T1" :reason "stop"}})
              (swap! clock + (* 10 60000) 1000)
              (is (= :cancelling (get-in @(:state c2) [:workers "W1" :state])))
              (is (= "W1 was told to stop 10 minutes ago and has not." (:line (row c2))))))
          (locking (:db c2) (is (= (store/replay (:db c2)) @(:state c2))))
          (finally (super/stop! c2))))
      (finally (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-send-the-controller-died-before-recording-is-one-message
  (let [{:keys [dir conversations] :as opts} (restartable)
        c (super/start! opts)
        root (str (fs/path conversations "super-W1"))]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "plan"}})
      (run-worker dir "T1")
      (super/stop! c)
      (let [db (store/open (str (fs/path dir "super.db")))
            st (try (:state (store/commit! db (store/replay db) :owner {:id "s1" :command :steer! :args {:thread "T1" :text "use plan B"}}))
                    (finally (store/close! db)))
            row (some #(when (= :steer (:delivery %)) %) (vals (:outbox st)))
            message (model/message-id (:id row))]
        (is (= :pending (:state row)))
        (varv.inbox/send! root (:text row) nil {:kind :steer :message-id message})
        (let [c2 (super/start! opts)]
          (try
            (is (wait-for #(= :sent (get-in @(:state c2) [:outbox (:id row) :state]))) "the next pass sends the row again")
            (is (= [{:id message :kind "steer" :text "[Steering] use plan B"}] (varv.inbox/pending root))
                "and the mailbox holds one message, the row's")
            (varv.inbox/ack! {:root root} message)
            (is (wait-for #(= :done (get-in @(:state c2) [:outbox (:id row) :state]))))
            (Thread/sleep 50)
            (is (= [] (varv.inbox/pending root)) "a taken message is not sent again")
            (locking (:db c2) (is (= (store/replay (:db c2)) @(:state c2))))
            (finally (super/stop! c2)))))
      (finally (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-cancel-is-an-outbox-row-taken-once-across-a-controller-restart
  (let [{:keys [dir conversations] :as opts} (restartable)
        c (super/start! opts)
        root (str (fs/path conversations "super-W1"))]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "stop me"}})
      (run-worker dir "T1")
      (let [session (varv.inbox/start! {:root root :project "p" :scan-ms 5 :deliver (fn [_])})
            files #(sort (map fs/file-name (fs/glob root "**")))]
        (try
          (super/reconcile! c)
          (is (= {:ok "W1"} (call dir {:command :cancel! :args {:thread "T1" :reason "stop now"}})))
          (let [row (some #(when (= :cancel (:delivery %)) %) (vals (:outbox @(:state c))))
                message (model/message-id (:id row))]
            (is (wait-for #(= :sent (get-in @(:state c) [:outbox (:id row) :state]))))
            (is (= [{:id message :kind "cancel" :text "[Cancelled] stop now"}] (varv.inbox/pending root)))
            (is (not-any? #(re-find #"received|0-cancel" %) (files)) "no file of its own and no receipt")
            (super/reconcile! c)
            (is (= :cancelling (get-in @(:state c) [:workers "W1" :state])) "it waits for the session")
            (super/stop! c)
            (let [c2 (super/start! opts)]
              (try
                (super/reconcile! c2)
                (Thread/sleep 50)
                (is (= :cancelling (get-in @(:state c2) [:workers "W1" :state])) "and still does after a restart")
                (is (= [message] (map :id (varv.inbox/pending root))) "the restart sends no second cancel")
                (varv.inbox/ack! {:root root} message)
                (is (wait-for #(= :cancelled (get-in @(:state c2) [:workers "W1" :state]))))
                (is (= :done (get-in @(:state c2) [:outbox (:id row) :state])))
                (is (= {:cancel-requested 1 :worker-finished 1}
                       (select-keys (frequencies (map :kind (store/events (:db c2)))) [:cancel-requested :worker-finished])))
                (is (= [] (varv.inbox/pending root)))
                (locking (:db c2) (is (= (store/replay (:db c2)) @(:state c2))))
                (finally (super/stop! c2)))))
          (finally (varv.inbox/stop! session))))
      (finally (when-not @(:stopped c) (super/stop! c)) (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-reply-stops-waiting-when-its-worker-ends
  (with-controller
    (fn [c dir conversations]
      (let [{:keys [version token]} (thread-with-ask dir)
            section #(model/section @(:state c) (get-in @(:state c) [:threads "T1"]))]
        (call dir {:command :reply! :args {:thread "T1" :asks-version version :picks {"a1" "no"}}})
        (is (= [:sent] (map :state (vals (:replies @(:state c))))))
        (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :failed :reason "gave up"}})))
        (is (= [:closed] (map :state (vals (:replies @(:state c))))) "closed, a state of its own: nobody answered it")
        (is (not= :sent (section)))
        (is (wait-for #(= [] (varv.inbox/pending (str (fs/path conversations "super-W1"))))) "its message is deleted unread")
        (let [reply (ffirst (:replies @(:state c)))]
          (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "again" :repo (str (fs/home))}})
          (is (= :ok (ffirst (call dir {:command :answered! :args {:thread "T1" :reply reply}}))))
          (is (= [:closed] (map :state (vals (:replies @(:state c))))) "a later Worker cannot answer what it never took")
          (is (not-any? #(= :reply-answered (:kind %)) (store/events (:db c)))))
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(deftest an-outbox-row-is-done-when-its-mailbox-file-is-removed
  (with-controller
    (fn [c dir conversations]
      (let [{:keys [version token]} (thread-with-ask dir)]
        (call dir {:command :reply! :args {:thread "T1" :asks-version version :picks {"a1" "no"}}})
        (is (wait-for #(seq (fs/glob conversations "super-W1/mailbox/*.json"))))
        (let [files (fs/glob conversations "super-W1/mailbox/*.json")
              text (slurp (str (first files)))]
          (is (= 1 (count files)))
          (is (re-find #"Keep Ctrl\+Alt\+W as an alias\?: No" text))
          (is (wait-for #(= :sent (get-in @(:state c) [:outbox "o2" :state]))) "the send is recorded after the file lands")
          (doseq [f files] (fs/delete f))
          (is (wait-for #(= :done (get-in @(:state c) [:outbox "o2" :state]))))
          (is (not-any? #{:acked :processed} (map :state (vals (:outbox @(:state c))))))
          (is (= [:sent] (map :state (vals (:asks @(:state c))))) "an ack moves only the row")
          (is (= [:sent] (map :state (vals (:replies @(:state c))))))
          (call dir {:token token :command :answered! :args {:reply (ffirst (:replies @(:state c)))}})
          (is (= [:answered] (map :state (vals (:replies @(:state c))))) "the Worker's answered! does")
          (call dir {:command :steer! :args {:thread "T1" :text "use the small build"}})
          (is (wait-for #(seq (varv.inbox/pending (str (fs/path conversations "super-W1"))))))
          (is (= [{:kind "steer" :text "[Steering] use the small build"}]
                 (mapv #(select-keys % [:kind :text]) (varv.inbox/pending (str (fs/path conversations "super-W1")))))
              "a steer lands as its own kind"))))))

(deftest the-controller-serves-the-website-and-leaves-a-taken-port-alone
  (let [port (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
        dir (str (fs/create-temp-dir {:prefix "varv-super"}))
        c (super/start! {:dir dir :conversations (str (fs/create-temp-dir {:prefix "varv-super-conv"})) :scan-ms 10
                         :launch (stub-launch dir (str (fs/create-temp-dir {:prefix "varv-super-ws"})))
                         :web {:port port}})]
    (try
      (is (wait-for #(some? @(:web c))))
      (let [r (babashka.http-client/get (str "http://127.0.0.1:" port "/api/super/threads") {:throw false})]
        (is (= 403 (:status r)) "the controller answers the site's requests")
        (is (re-find #"Tailnet owner only" (:body r))))
      (is (nil? ((requiring-resolve 'varv.web/serve!) {:port port :conversations dir :super-dir dir})) "a taken port gives nil")
      (finally (super/stop! c)))
    (is (thrown? java.net.ConnectException
                 (with-open [_ (java.net.Socket. "127.0.0.1" (int port))])) "stop! closes it")))

(deftest a-second-controller-on-the-same-store-is-refused
  (with-controller
    (fn [_ dir _]
      (is (thrown-with-msg? Exception #"already running" (super/start! {:dir dir}))))))

(deftest threads-list-in-number-order
  (with-controller
    (fn [_ dir _]
      (dotimes [n 10] (call dir {:command :thread! :args {:title (str "t" (inc n))}}))
      (is (= "T10" (:id (last (:ok (call dir {:command :threads}))))))
      (is (= (map #(str "T" %) (range 10 0 -1))
             (map :id (mapcat :threads (:sections (:ok (call dir {:command :sections}))))))))))

(deftest sections-derive-from-a-fixed-event-list-as-the-table-says
  (let [base [{:seq 1 :at "2026-11-02T10:00:00Z" :kind :thread-created :thread "T1" :data {:id "T1" :title "t"}}
              {:seq 2 :at "2026-11-02T10:00:01Z" :kind :worker-started :thread "T1" :data {:id "W1" :state :starting :generation 1}}
              {:seq 2 :at "2026-11-02T10:00:01Z" :kind :worker-running :thread "T1" :data {:id "W1" :conversation "c" :outbox "o0" :text "go"}}]
        ask (fn [n & {:as more}] {:seq n :kind :ask-opened :thread "T1" :data (merge {:id "a1" :worker "W1" :kind :question :text "?" :options [{:id "y" :label "Y"}] :stopped false} more)})
        reply {:seq 4 :kind :reply-sent :thread "T1" :data {:id "r1" :thread "T1" :worker "W1" :picks {"a1" "y"} :note "" :dismiss #{} :outbox "o1" :conversation "c" :text "m"}}
        section (fn [events cursor]
                  (let [state (reduce model/fold model/empty-state (conj events {:seq 99 :kind :thread-read :data {:thread "T1" :seq cursor}}))]
                    (model/section state (get-in state [:threads "T1"]))))]
    (is (= :working (section base 2)))
    (is (= :new (section base 0)) "the thread's creation is a milestone the client has not seen")
    (is (= :stopped (section (conj base (ask 3 :stopped true)) 3)))
    (is (= :waiting (section (conj base (ask 3)) 3)))
    (is (= :sent (section (conj base (ask 3) reply) 4)))
    (is (= :working (section (conj base (ask 3) reply {:seq 5 :kind :outbox-sent :thread "T1" :data {:id "o1" :message "m"}}
                                   {:seq 6 :kind :outbox-acked :thread "T1" :data {:id "o1"}}
                                   {:seq 7 :kind :reply-answered :thread "T1" :data {:id "r1"}}) 7)))
    (is (= :archived (section (conj base {:seq 3 :kind :thread-resolved :thread "T1" :data {}}) 3)))
    ;; T495: the badge counts what waits on the person, items not threads: each open ask and each :high/:medium follow-up to triage.
    (is (= 4 (model/badge [{:section :stopped :threads [{:id "T1" :asks [{:id "a1" :stopped true :seq 3} {:id "a2" :seq 4}]}]}
                           {:section :followups :threads [{:id "T2" :followups [{:id "f1" :severity :medium :seq 5} {:id "f2" :severity :high :seq 6}]}]}
                           {:section :working :threads [{:id "T3"} {:id "T4"}]}])))
    (is (= ["a1" "a2" "f2" "f1"]
           (map :id (model/needs-you [{:section :waiting :threads [{:id "T1" :asks [{:id "a2" :seq 4} {:id "a1" :stopped true :seq 9}]}]}
                                      {:section :followups :threads [{:id "T2" :followups [{:id "f1" :severity :medium :seq 5} {:id "f2" :severity :high :seq 6}]}]}])))
        "stopped asks first, then asks oldest first, then follow-ups most severe first")))

(deftest the-inbox-outline-heads-each-thread-and-ask-with-its-id
  (let [sections {:badge 1
                  :sections [{:section :stopped :title "Stopped on you"
                              :threads [{:id "T1" :title "Alt+W closes windows" :updated-at (str (java.time.Instant/now))
                                         :execution :waiting :line "Keep?"
                                         :asks [{:id "a1" :kind :question :text "Keep?" :stopped true :recommended "no"
                                                 :options [{:id "no" :label "No"} {:id "yes" :label "Yes"}]
                                                 :details "Because\nof reasons" :evidence "/tmp/e.md"}
                                                {:id "a2" :kind :review :text "Approve?" :revision "abc" :evidence-sha "0123456789" :options []}]
                                         :draft {:picks {"a1" "yes"} :answers {"a2" "looks good\nship it"} :note "and why" :asks-version 3}}]}
                             {:section :archived :title "Archived" :threads [{:id "T3" :title "old" :came-back true}]}]}]
    (is (= ["* STOPPED T1 Alt+W closes windows  waiting · now"
            "** a1 Keep?"
            "   1. No  (recommended)"
            "   2. Yes  <- picked"
            "*** Details"
            "    Because"
            "    of reasons"
            "    [[file:/tmp/e.md][/tmp/e.md]]"
            "*** Answer"
            ""
            "** a2 Approve?  [review]"
            "   revision abc  evidence 01234567  A approve"
            "*** Answer"
            "    looks good"
            "    ship it"
            "  note: and why"
            "* ARCHIVED T3 old (came back)"]
           (clojure.string/split-lines (pane/org-view sections))))
    (is (clojure.string/starts-with? (pane/header sections []) "varv inbox · 1 need you   1-9 pick  . recommended  i answer/note  s/C-n send"))
    (is (clojure.string/starts-with? (pane/header sections ["controller" "web"]) "varv inbox · 1 need you · old code: controller, web   1-9 pick"))))

(deftest the-split-view-lists-a-line-per-thread-and-the-selected-threads-progress
  (let [sections {:sections [{:section :stopped :threads [{:id "T1" :title "Alt+W\tcloses\nwindows" :status :on-you
                                                           :updated-at (str (java.time.Instant/now)) :milestone-seq 7 :read-seq 5 :worker "W1"
                                                           :asks [{:id "a1"}]}]}
                             {:section :quiet :threads [{:id "T2" :title "done one" :status :done :milestone-seq 3 :read-seq 3 :asks []}]}]}]
    (is (= ["#+thread: id=T1\tsection=stopped\tstatus=on-you\tasks=1\tage=now\tunseen=1\tworker=W1\ttitle=Alt+W closes windows"
            "#+thread: id=T2\tsection=quiet\tstatus=done\tasks=0\tage=\tunseen=0\tworker=\ttitle=done one"]
           (pane/split-rows sections))
        "unseen once the thread moved past its read cursor; tabs and newlines never split a field"))
  (let [at "2026-11-08T10:00:00Z"
        events [{:kind :thread-created :at at :data {}}
                {:kind :milestone :at at :data {:text "half way"}}
                {:kind :outbox-sent :at at :data {}}
                {:kind :ask-opened :at at :data {:id "a1" :text "Keep?"}}
                {:kind :reply-sent :at at :data {:id "r1" :picks {"a1" "no"} :note "why"}}
                {:kind :worker-finished :at at :data {:id "W1" :state :done :landed "abcdef0123"}}]
        lines (pane/split-progress "T1" events 3)]
    (is (= ["asked" "replied" "finished"] (map #(nth (clojure.string/split % #"\t") 2) lines)) "the newest that tell how the work went")
    (is (= ["a1 Keep?" "r1 a1 note: why" "W1 done, landed abcdef01"] (map #(nth (clojure.string/split % #"\t") 3) lines)))
    (is (every? #(re-matches #"#\+progress: T1\t\d\d-\d\d \d\d:\d\d\t.*" %) lines))))

(deftest an-ask-is-one-line-and-its-details-ride-along
  (with-controller
    (fn [c dir _]
      (let [{:keys [token]} (thread-with-ask dir)
            ask (fn [args] (call dir {:token token :command :ask! :args (merge {:kind :question :options [{:id "y" :label "Y"}]} args)}))]
        (is (= :invalid (:error (ask {:text "Keep it?\nBecause the old one..."}))))
        (is (= :invalid (:error (ask {:text (apply str (repeat 161 "x"))}))))
        (let [id (:ok (ask {:text "Keep it?" :details "Because." :evidence "/tmp/e.md"}))]
          (is (= ["Keep it?" "Because." "/tmp/e.md"] ((juxt :text :details :evidence) (get-in @(:state c) [:asks id])))))))))

(deftest marking-a-thread-read-or-unread-is-shared-and-moves-nothing-else
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (call dir {:command :thread! :args {:title "one"}})
            (call dir {:command :thread! :args {:title "two"}})
            (let [section (fn [id] (some (fn [{:keys [section threads]}] (when (some #(= id (:id %)) threads) section))
                                         (:sections (:ok (call dir {:command :sections})))))
                  events #(count (remove (comp #{:machine-observed} :kind) (store/events (:db c))))
                  at (get-in @(:state c) [:threads "T1" :updated-at])]
              (is (= [:new :new] (map section ["T1" "T2"])) "a new thread is unread")
              (pane/read! ["T1"] true)
              (is (= [:quiet :new] (map section ["T1" "T2"])) "read leaves the thread's section for :new")
              (is (= at (get-in @(:state c) [:threads "T1" :updated-at])) "reading does not change the row's age")
              (let [n (events)]
                (pane/read! ["T1"] true)
                (is (= n (events)) "reading a read thread records nothing"))
              (pane/read! ["T1"] false)
              (is (= :new (section "T1")) "unread brings it back")
              (pane/read! ["all"] true)
              (is (= [:quiet :quiet] (map section ["T1" "T2"])) "all marks every unread thread")
              (call dir {:command :milestone! :args {:thread "T2" :text "half way"}})
              (is (= :quiet (section "T2")) "a later milestone leaves it read (T495)")
              (is (= "half way" (get-in @(:state c) [:threads "T2" :summary])) "but updates its summary")
              (call dir {:command :milestone! :args {:thread "T2" :text "W1 landed, your working copy stayed" :news true}})
              (is (= :new (section "T2")) "one marked :news, as a kept working copy's is, makes it unread")
              (is (= :no-such-thread (:error (call dir {:command :read! :args {:threads ["T9"] :read true}}))))
              (locking (:db c) (is (= (store/replay (:db c)) @(:state c)))))))))))

(deftest a-typed-answer-closes-its-ask-and-reaches-the-worker
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (let [{:keys [token]} (thread-with-ask dir)
                  a2 (:ok (call dir {:token token :command :ask! :args {:kind :question :text "Which name?" :options [{:id "x" :label "X"} {:id "y" :label "Y"}]}}))]
              (testing "a pick lands on the ask you name, not only the newest"
                (pane/pick! "T1" 2 :ask "a1")
                (is (= {"a1" "week"} (get-in @(:state c) [:threads "T1" :draft :picks]))))
              (testing "an answer saved to the draft shows in the outline"
                (pane/answer! "T1" a2 "call it Zed")
                (is (re-find #"\*\*\* Answer\n    call it Zed" (pane/org-view (:ok (call dir {:command :sections :args {}}))))))
              (pane/send! "T1" :answers {a2 "call it Zed, please"})
              (let [reply (first (vals (:replies @(:state c))))
                    outbox (get-in @(:state c) [:outbox (:outbox reply)])]
                (is (= {a2 "call it Zed, please"} (:answers reply)))
                (is (= #{:sent} (set (map #(get-in @(:state c) [:asks % :state]) ["a1" a2]))) "the pick and the answer both close their asks")
                (is (clojure.string/includes? (:text outbox) "- Which name?: call it Zed, please"))
                (is (clojure.string/includes? (:text outbox) (str "(super-answered! \"" (:id reply) "\")"))))
              (is (nil? (pane/send! "T1")) "nothing left to send sends nothing")
              (locking (:db c) (is (= (store/replay (:db c)) @(:state c)))))))))))

(deftest the-inbox-carries-the-last-message-a-worker-wrote-once-its-turn-is-over
  (with-controller
    (fn [_ dir conversations]
      (call dir {:command :thread! :args {:title "Fix it"}})
      (let [token (run-worker dir "T1")
            transcript (str (fs/path conversations "super-W1" "messages.jsonl"))
            say! (fn [& ms] (spit transcript (apply str (map #(str (cheshire.core/generate-string %) "\n") ms)) :append true))
            sections (fn [args] (:ok (call dir {:command :sections :args args})))
            row (fn [args] (first (mapcat :threads (:sections (sections args)))))
            thread (fn [] (:ok (call dir {:command :thread :args {:id "T1"}})))]
        (say! {:role "user" :content "brief"} {:role "assistant" :content "Looking at it now."})
        (testing "a Worker in its turn has no last message yet"
          (is (not-any? #(contains? % :final-from) [(row {}) (row {:final :full}) (thread)]))
          (is (not (str/includes? (pane/org-view (sections {:final :full})) "Last message"))))
        (call dir {:token token :command :ask! :args {:kind :question :text "Keep it?" :stopped true
                                                       :options [{:id "no" :label "No"} {:id "yes" :label "Yes"}]}})
        (say! {:role "assistant" :content "I need a pick; the evidence is in `/tmp/e.md`."})
        (testing "a stopped ask ends the turn: the ask stays first and the message follows it"
          (is (= "Keep it?" (:line (row {}))) "the row's line is still the ask")
          (is (re-find #"(?s)^\* STOPPED T1 Fix it.*\n\*\* a1 Keep it\?\n.*\*\*\* Answer\n\n\*\* Last message from W1\n   I need a pick; the evidence is in /tmp/e\.md \.$"
                       (pane/org-view (sections {:final :full})))))
        (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done :override "test"}})
        (say! {:role "assistant" :content "" :tool_calls [{:id "t1" :type "function" :function {:name "clojure" :arguments "{}"}}]}
              {:role "tool" :tool_call_id "t1" :content "=> \"W1\""}
              {:role "assistant" :content "It works. The report is at /tmp/report.html.\n\n**Checks:** all pass."})
        (testing "a finished Worker's report: whole in the thread and the Emacs outline, a preview in every row"
          (is (= "It works. The report is at /tmp/report.html .\n\n**Checks:** all pass." (:final (thread))))
          (is (= "W1" (:final-from (thread))))
          (is (= "It works. The report is at /tmp/report.html . Checks: all pass." (:final-preview (row {}))))
          (is (nil? (:final (row {}))) "the phone's list carries only the preview")
          (is (str/ends-with? (pane/org-view (sections {:final :full}))
                              "** Last message from W1\n   It works. The report is at /tmp/report.html .\n   \n   **Checks:** all pass.")))
        (call dir {:command :archive! :args {:thread "T1"}})
        (testing "an archived thread keeps the preview, not the whole text"
          (is (nil? (:final (row {:final :full}))))
          (is (str/ends-with? (pane/org-view (sections {:final :full}))
                              "** Last message from W1\n   It works. The report is at /tmp/report.html . Checks: all pass.")))))))

(deftest a-finished-worker-s-row-shows-how-it-ended-not-its-last-note
  (let [base [{:seq 1 :kind :thread-created :thread "T1" :data {:id "T1" :title "Fix it"}}
              {:seq 2 :kind :worker-started :thread "T1" :data {:id "W1" :state :starting :generation 1}}
              {:seq 3 :kind :worker-running :thread "T1" :data {:id "W1" :conversation "super-W1" :outbox "o1" :text "brief"}}
              {:seq 4 :kind :milestone :thread "T1" :data {:text "Writing failing test"}}]
        finish (fn [data] {:seq 5 :kind :worker-finished :thread "T1" :data (assoc data :id "W1")})
        row (fn [events]
              (let [state (reduce model/fold model/empty-state events)]
                [(get-in state [:threads "T1" :summary])
                 (pane/org-view {:sections (model/sections (assoc-in state [:threads "T1" :read-seq] 5))})]))]
    (testing "a running thread shows its execution and its latest note"
      (is (re-find #"^\* WORKING T1 Fix it  working\n  Writing failing test$" (second (row base)))))
    (testing "finishing replaces the summary, and the row shows the outcome"
      (let [[summary r] (row (conj base (finish {:state :done :landed "abcdef1234567890"})))]
        (is (= "W1 done, landed abcdef12. Last note: Writing failing test" summary))
        (is (re-find #"^\* QUIET T1 Fix it  done\n  W1 done, landed abcdef12\. Last note: Writing failing test$" r)))
      (is (= "W1 failed: REPL died. Last note: Writing failing test" (first (row (conj base (finish {:state :failed :reason "REPL died"}))))))
      (is (= "W1 cancelled: Cancelled from the inbox. Last note: Writing failing test"
             (first (row (conj base (finish {:state :cancelled :reason "Cancelled from the inbox"})))))))
    (testing "a Worker that never wrote a note still gets a summary"
      (is (= "W1 done" (first (row (conj (pop base) (finish {:state :done})))))))
    (testing "the next generation does not show the last one's note as its own"
      (let [events (conj base (finish {:state :done})
                         {:seq 6 :kind :worker-started :thread "T1" :data {:id "W2" :state :starting :generation 2}}
                         {:seq 7 :kind :worker-running :thread "T1" :data {:id "W2" :conversation "super-W2" :outbox "o2" :text "brief"}}
                         {:seq 8 :kind :worker-finished :thread "T1" :data {:id "W2" :state :done}})]
        (is (= "W2 done" (first (row events))))))))

(deftest jjui-opens-in-the-worker-workspace-until-it-is-gone-then-the-repo
  (let [dir (fs/create-temp-dir {:prefix "varv-inbox-dir"})
        repo (str (fs/create-dirs (fs/path dir "repo")))
        workspace (str (fs/create-dirs (fs/path dir "T1-2")))
        thread {:id "T1" :workers [{:id "W1" :repo repo :workspace (str (fs/path dir "T1-1"))}
                                   {:id "W2" :repo repo :workspace workspace}]}]
    (is (= workspace (varv.super.pane/workdir thread)))
    (fs/delete workspace)
    (is (= repo (varv.super.pane/workdir thread)))
    (is (thrown-with-msg? Exception #"T2 has no Worker" (varv.super.pane/workdir {:id "T2" :workers []})))))

(deftest a-worker-on-a-missing-repository-starts-a-new-project
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-new"}))
        repo (str (fs/path dir "projects" "game"))
        path (workspace/workspace! dir {:repo repo :thread "T1" :generation 1})]
    (is (fs/exists? (fs/path repo ".jj")))
    (is (fs/exists? (fs/path path ".jj")))))

(defn- jj-repo
  "A temporary jj repository with one committed file."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-repo"}))]
    (spit (str (fs/path dir "README")) "hello\n")
    (doseq [args [["git" "init"] ["commit" "-m" "start"]]]
      (let [{:keys [exit err]} (apply babashka.process/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
        (when-not (zero? exit) (throw (ex-info (str "jj " args ": " err) {})))))
    dir))

(defn- with-workers
  "A controller whose Emacs buffer and wf start are recorded instead of run, on a
  temporary jj repo, with a policy of two Workers. Calls F with the controller,
  its dir, the repo and the atom of launches. POLICY adds to the policy."
  ([f] (with-workers {} f))
  ([policy f]
   (let [dir (str (fs/create-temp-dir {:prefix "varv-super-w"}))
         conversations (str (fs/create-temp-dir {:prefix "varv-super-wconv"}))
         repo (jj-repo)
         launches (atom [])
         c (super/start! {:dir dir :conversations conversations :scan-ms 10
                          :policy (merge {:workers 2} policy)
                          :launch {:wf-start! (fn [workspace w] (str "run-" (:id w)))
                                   :open! (fn [spec] (swap! launches conj spec) (str "wC:p" (count @launches)))
                                   :release! (constantly nil)}})]
     (try (f c dir repo launches)
          (finally (super/stop! c))))))

(defn- start-worker [dir thread & {:as more}]
  (call dir {:command :start-worker! :args (merge {:thread thread :workflow :change :brief (str "work on " thread) :repo (:repo more) :check "true"} more)}))

(deftest a-project-name-brings-its-repo-and-check
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-p"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-pconv"}))
        repo (jj-repo)
        other (jj-repo)
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :policy {:workers 3 :projects {"demo" {:repo repo :check "make t" :about "a demo"}}}
                         :launch {:wf-start! (fn [_ w] (str "run-" (:id w))) :open! (fn [_] "buf")}})]
    (try
      (dotimes [_ 3] (call dir {:command :thread! :args {:title "p"}}))
      (is (= {"demo" {:repo repo :check "make t" :about "a demo"}} (:ok (call dir {:command :projects}))))
      (call dir {:command :start-worker! :args {:thread "T1" :workflow :change :brief "b" :project "demo"}})
      (is (= [repo "make t"] ((juxt :repo :check) (get-in @(:state c) [:workers "W1"]))))
      (call dir {:command :start-worker! :args {:thread "T2" :workflow :change :brief "b" :project "demo" :check "make u"}})
      (is (= "make u" (get-in @(:state c) [:workers "W2" :check])) "a named check wins")
      (is (= :no-such-project (:error (call dir {:command :start-worker! :args {:thread "T3" :workflow :change :brief "b" :project "nope"}}))))
      (call dir {:command :start-worker! :args {:thread "T3" :workflow :change :brief "b" :repo other :check "make v"}})
      (is (= {:repo other :check "make v" :used true} (get (:ok (call dir {:command :projects})) (str (fs/file-name other))))
          "a repository a Worker used joins the list under its folder name")
      (fs/delete-tree other)
      (is (not (contains? (:ok (call dir {:command :projects})) (str (fs/file-name other))))
          "a used repository that is gone drops out of the list")
      (is (= :no-such-repo (:error (call dir {:command :start-worker! :args {:thread "T3" :workflow :change :brief "again"}}))))
      (is (not (fs/exists? other)) "continuing a thread does not bring its gone repository back empty")
      (finally (super/stop! c)))))

(deftest two-workers-get-their-own-jj-workspaces-and-the-main-checkout-is-untouched
  (with-workers
    (fn [c dir repo launches]
      (call dir {:command :thread! :args {:title "first"}})
      (call dir {:command :thread! :args {:title "second"}})
      (let [w1 (:ok (start-worker dir "T1" :repo repo))
            w2 (:ok (start-worker dir "T2" :repo repo))]
        (is (= [:working :working] (map :state [w1 w2])))
        (is (= [(str (fs/path dir "workspaces" "T1-1")) (str (fs/path dir "workspaces" "T2-1"))] (map :workspace [w1 w2])))
        (is (fs/exists? (fs/path (:workspace w1) "README")) "the workspace holds the repository's files")
        (is (fs/starts-with? (str (:workspace w1)) dir))
        (when (fs/starts-with? (str (:workspace w1)) dir)
          (spit (str (fs/path (:workspace w1) "only-here")) "x"))
        (is (not (fs/exists? (fs/path repo "only-here"))))
        (is (not (fs/exists? (fs/path (:workspace w2) "only-here"))))
        (is (= #{"default" "T1-1" "T2-1"}
               ;; jj 0.47 marks the current workspace: "default (current): ...".
               (set (map #(first (clojure.string/split % #"[: ]")) (clojure.string/split-lines (:out (babashka.process/shell {:dir repo :out :string} "jj" "workspace" "list")))))))
        (is (= ["T1 first" "T2 second"] (map #(str (:thread %) " " (:title %)) @launches)))
        (is (every? #(re-matches #"[0-9a-f]{48}" (:token %)) @launches) "each buffer gets its Worker's token")
        (is (= "super-W1" (:conversation (first @launches))))
        (is (fs/exists? (fs/path (:conversations c) "super-W1")))
        (let [t (:ok (call dir {:command :thread :args {:id "T1"}}))]
          (is (= "W1" (:worker t)))
          (is (= :working (:execution t))))))))

(deftest a-worker-past-the-cap-is-queued-and-starts-when-one-finishes
  (with-workers
    (fn [c dir repo launches]
      (doseq [t ["a" "b" "c"]] (call dir {:command :thread! :args {:title t}}))
      (start-worker dir "T1" :repo repo)
      (start-worker dir "T2" :repo repo)
      (let [w3 (:ok (start-worker dir "T3" :repo repo))]
        (is (= :queued (:state w3)))
        (is (= "2 Workers already running" (:reason w3)))
        (is (= 2 (count @launches)))
        (is (= :queued (:execution (:ok (call dir {:command :thread :args {:id "T3"}})))))
        (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})))
        (is (= 3 (count @launches)) "the queued Worker was launched")
        (is (= :working (:state (get-in @(:state c) [:workers "W3"]))))
        (let [t (:ok (call dir {:command :thread :args {:id "T1"}}))]
          (is (nil? (:worker t)))
          (is (= ["W1"] (:history t)))
          (is (= :done (:execution t))))))))

(deftest the-brief-is-the-workers-first-mailbox-message
  (with-workers
    (fn [c dir repo _]
      (call dir {:command :thread! :args {:title "a"}})
      (start-worker dir "T1" :repo repo :brief "Make Alt+W close windows everywhere.")
      (let [root (fs/path (:conversations c) "super-W1")]
        (is (wait-for #(seq (fs/glob root "mailbox/*.json"))))
        (let [text (slurp (str (first (fs/glob root "mailbox/*.json"))))]
          (is (re-find #"\[T1 brief for W1\]" text))
          (is (re-find #"Make Alt\+W close windows everywhere" text))
          (is (re-find #"run-W1" text))
          (is (clojure.string/includes? text (str "Work only in your jj workspace " (fs/path dir "workspaces" "T1-1"))) "it says where to work")
          (is (clojure.string/includes? text (str repo " is the main checkout"))))
        (doseq [f (fs/glob root "mailbox/*.json")] (fs/delete f))
        (is (wait-for #(= [:done] (map :state (vals (:outbox @(:state c)))))))
        (is (= {} (:replies @(:state c))) "a brief is not a reply")
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(deftest unresolved-messages-reach-the-router-together-one-file-a-row
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-r"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-rconv"}))
        c (super/start! {:dir dir :conversations conversations :scan-ms 1500})]
    (try
      (let [token (:token (:ok (call dir {:command :register-router! :args {:conversation "router"}})))
            root (fs/path conversations "router")]
        (is (re-matches #"[0-9a-f]{48}" token))
        (is (= {:ok {:to :router}} (call dir {:command :say! :args {:text "Make the page show cost per session" :origin :rex}})))
        (is (= {:ok {:to :router}} (call dir {:command :say! :args {:text "and what is T3 doing" :origin :voice}})))
        (is (wait-for #(seq (fs/glob root "mailbox/*.json"))))
        (Thread/sleep 100)
        (is (= [{:id "0000000001-o1" :text "o1 [rex] Make the page show cost per session"}
                {:id "0000000002-o2" :text "o2 [voice] (spoken) and what is T3 doing"}]
               (varv.inbox/pending (str root)))
            "each row is its own message, named after the row, and one turn takes both")
        (is (= #{:sent} (set (map :state (vals (:outbox @(:state c)))))))
        (testing "the Router's token starts work but does not answer asks"
          (is (= {:ok "T1"} (call dir {:token token :command :thread! :args {:title "web cost per session"}})))
          (is (= :forbidden (:error (call dir {:token token :command :reply! :args {:thread "T1" :asks-version 0 :picks {}}})))))
        (testing "a handle for a thread without a Worker goes to the Router with the thread named"
          (is (= {:ok {:to :router :thread "T1"}} (call dir {:command :say! :args {:text "T1 go ahead" :origin :phone}}))))
        (testing "registering again revokes the old token"
          (call dir {:command :register-router! :args {:conversation "router"}})
          (is (= :unauthorized (:error (call dir {:token token :command :threads}))))))
      (finally (super/stop! c)))))

(deftest an-idle-controller-sleeps-until-a-commit-or-poke
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-idle"}))
        looks (atom 0)
        ;; Each pass reads the clock for its timers, so its reads count the passes.
        c (super/start! {:dir dir :conversations (str (fs/create-temp-dir {:prefix "varv-super-idle-conv"})) :scan-ms 10
                         :now #(do (swap! looks inc) (System/currentTimeMillis))
                         :launch (stub-launch dir (str (fs/create-temp-dir {:prefix "varv-super-idle-ws"})))})]
    (try
      (is (wait-for #(pos? @(:last-health c))) "the first pass is done")
      (Thread/sleep 200)
      (let [before @looks]
        (Thread/sleep 500)
        (is (= before @looks) "with nothing live it does not look every scan-ms")
        (call dir {:command :thread! :args {:title "wake"}})
        (is (wait-for #(> @looks before)) "a commit wakes it"))
      (let [before @looks]
        (is (= {:ok true} (call dir {:command :poke})) "a poke needs no token")
        (is (wait-for #(> @looks before)) "and wakes it"))
      (finally (super/stop! c)))))

(deftest a-sleeping-controller-hears-of-a-job-exit-from-the-job
  ;; scan-ms and health-ms longer than the test: only the job's poke can make it look.
  (let [root (fs/create-temp-dir {:prefix "varv-super-poke"})
        dir (str (fs/path root "controller"))
        conversations (str (fs/path root "conversations"))
        c (super/start! {:dir dir :conversations conversations :scan-ms 600000 :health-ms 600000
                         :launch (stub-launch dir (str (fs/path root "workspaces")))})
        jobs (str (fs/create-dirs (fs/path conversations "super-W1" "jobs")))]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "poke"}})
      (run-worker dir "T1")
      (is (= :working (get-in @(:state c) [:workers "W1" :state])) "a commit delivers the brief at once")
      (with-redefs [client/super-dir (constantly dir)
                    varv.tools/jobs-dir (constantly jobs)]
        (varv.tools/job "exit 3"))
      (is (wait-for #(some (fn [o] (re-find #"Job \S+ exited with status 3" (:text o))) (vals (:outbox @(:state c)))))
          "the job's exit reaches its Worker without waiting for a scan")
      (finally (super/stop! c) (swap! controllers dissoc dir)))))

(deftest job-exits-wake-the-worker-once-after-controller-restart
  (let [root (fs/create-temp-dir {:prefix "super-job-recovery"})
        dir (str (fs/path root "controller"))
        conversations (str (fs/path root "conversations"))
        opts {:dir dir :conversations conversations :scan-ms 10
              :launch (stub-launch dir (str (fs/path root "workspaces")))}
        c (super/start! opts)
        jobs (fs/create-dirs (fs/path conversations "super-W1" "jobs"))
        base (str (fs/path jobs "build-1"))
        job-rows (fn [c] (filter #(clojure.string/starts-with? (:text %) "[Job") (vals (:outbox @(:state c)))))]
    (swap! controllers assoc dir c)
    (try
      (thread-with-ask dir)
      (spit (str base ".cmd") "build command")
      (babashka.process/shell
        {:out :discard :err :discard}
        "setsid" "-f" "bash" "-c"
        (str "echo $$ > " (pr-str (str base ".pid"))
             "; while [ ! -f " (pr-str (str base ".release")) " ]; do sleep 0.02; done; "
             "echo compiler-failed >> " (pr-str (str base ".log"))
             "; echo 17 > " (pr-str (str base ".exit"))))
      (super/observe-jobs! c)
      (is (empty? (job-rows c)) "a running job does not wake the Worker")
      (super/stop! c)
      (let [c2 (super/start! opts)]
        (try
          (super/observe-jobs! c2)
          (is (empty? (job-rows c2)) "restart does not manufacture an exit")
          (spit (str base ".release") "go")
          (is (wait-for #(seq (fs/glob conversations "super-W1/mailbox/*.json"))))
          (dotimes [_ 3] (super/observe-jobs! c2))
          (is (= [{:id "build-1" :exit 17 :log (str base ".log")}]
                 (vec (vals (get-in @(:state c2) [:workers "W1" :jobs])))))
          (is (= 1 (count (filter #(= :job-exited (:kind %)) (store/events (:db c2))))))
          (is (= 1 (count (job-rows c2))))
          (is (re-find #"Job build-1 exited with status 17"
                       (:text (cheshire.core/parse-string
                                (slurp (str (first (fs/glob conversations "super-W1/mailbox/*.json")))) true))))
          (locking (:db c2) (is (= (store/replay (:db c2)) @(:state c2))))
          (finally (super/stop! c2))))
      (let [c3 (super/start! opts)]
        (try
          (super/observe-jobs! c3)
          (is (= 1 (count (job-rows c3))))
          (is (= 1 (count (fs/glob conversations "super-W1/mailbox/*.json"))))
          (is (= "compiler-failed\n" (slurp (str base ".log"))) "the command executed once")
          (finally (super/stop! c3))))
      (finally
        (spit (str base ".release") "go")
        (when-not @(:stopped c) (super/stop! c))
        (fs/delete-tree root)))))

(deftest incomplete-exit-markers-and-unowned-jobs-do-not-wake-workers
  (with-controller
    (fn [c dir conversations]
      (let [{:keys [token]} (thread-with-ask dir)
            jobs (fs/create-dirs (fs/path conversations "super-W1" "jobs"))]
        (spit (str (fs/path jobs "partial.cmd")) "test")
        (spit (str (fs/path jobs "partial.exit")) "")
        (spit (str (fs/path jobs "orphan.exit")) "0")
        (super/observe-jobs! c)
        (is (= ["o1"] (keys (:outbox @(:state c)))) "only the brief")
        (is (= :forbidden (:error (call dir {:token token :command :job-exited!
                                             :args {:job "fake" :exit 0 :log "fake.log"}}))))
        (spit (str (fs/path jobs "partial.exit")) "0")
        (is (wait-for #(= 0 (get-in @(:state c) [:workers "W1" :jobs "partial" :exit]))))))))

(deftest a-job-exit-the-worker-already-read-sends-no-message
  (with-controller
    (fn [c dir conversations]
      (thread-with-ask dir)
      (let [jobs (fs/create-dirs (fs/path conversations "super-W1" "jobs"))
            base #(str (fs/path jobs %))
            job-rows #(filter (fn [o] (clojure.string/starts-with? (:text o) "[Job")) (vals (:outbox @(:state c))))]
        (spit (str (base "seen") ".cmd") "test")
        (spit (str (base "seen") ".seen") "")
        (spit (str (base "seen") ".exit") "0")
        (spit (str (base "waited") ".cmd") "test")
        (spit (str (base "waited") ".waiting") (str (+ (System/currentTimeMillis) 60000)))
        (spit (str (base "waited") ".exit") "3")
        (super/observe-jobs! c)
        (is (= 0 (get-in @(:state c) [:workers "W1" :jobs "seen" :exit])) "the exit is recorded")
        (is (nil? (get-in @(:state c) [:workers "W1" :jobs "waited"])))
        (is (empty? (job-rows)) "neither sends a message")
        (fs/delete (str (base "waited") ".waiting"))
        (super/observe-jobs! c)
        (is (= 1 (count (job-rows))) "an exit nobody read once the wait ended sends one")
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(deftest mail-to-a-finished-worker-is-dropped-and-its-file-deleted
  (with-controller
    (fn [c dir conversations]
      (let [{:keys [version]} (thread-with-ask dir)]
        (call dir {:command :reply! :args {:thread "T1" :asks-version version :picks {"a1" "no"}}})
        (is (wait-for #(= :sent (get-in @(:state c) [:outbox "o2" :state]))))
        (is (= 1 (count (fs/glob conversations "super-W1/mailbox/*.json"))))
        (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :failed :reason "x"}})))
        (is (wait-for #(= :dropped (get-in @(:state c) [:outbox "o2" :state]))))
        (is (empty? (fs/glob conversations "super-W1/mailbox/*.json")) "the unread file is deleted")
        (is (empty? (filter #(#{:pending :sent} (:state %)) (vals (:outbox @(:state c))))))
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(deftest cancellation-kills-only-identity-verified-detached-jobs
  (with-controller
    (fn [c dir conversations]
      (thread-with-ask dir)
      (let [root (fs/path conversations "super-W1")
            jobs (fs/create-dirs (fs/path root "jobs"))
            base (str (fs/path jobs "cancel-job"))]
        (spit (str base ".cmd") "sleep 60")
        (babashka.process/shell {:out :discard :err :discard} "setsid" "-f" "bash" "-c"
                               (str "echo $$ > " (pr-str (str base ".pid")) "; sleep 60"))
        (is (wait-for #(fs/exists? (str base ".pid"))))
        (let [pid (parse-long (clojure.string/trim (slurp (str base ".pid"))))
              identity (varv.super.process/identity-of pid)]
          (try
            (is (string? (:start identity)))
            (spit (str base ".start") "wrong-start")
            (is (false? (varv.super.process/stop-job! {:pid pid :start "wrong-start"})))
            (is (= identity (varv.super.process/identity-of pid)))
            (spit (str base ".start") (:start identity))
            (is (= {:ok "W1"} (call dir {:id "cancel-once" :command :cancel! :args {:thread "T1" :reason "stop the build"}})))
            (is (= {:ok "W1"} (call dir {:id "cancel-once" :command :cancel! :args {:thread "T1" :reason "stop the build"}})))
            (is (wait-for #(nil? (varv.super.process/identity-of pid))))
            (is (= "137\n" (slurp (str base ".exit"))))
            (is (= :cancelled (get-in @(:state c) [:workers "W1" :state])))
            (is (= [] (filter #(= :open (:state %)) (vals (:asks @(:state c))))))
            (finally (when (varv.super.process/matches? identity) (varv.super.process/stop-job! identity)))))))))

(defn- running-job!
  "A detached job in conversation ROOT that sleeps, as `job` starts one, with
  its identity recorded. Returns its identity."
  [root id]
  (let [base (str (fs/path root "jobs" id))]
    (fs/create-dirs (fs/parent base))
    (spit (str base ".cmd") "sleep 60")
    (babashka.process/shell {:out :discard :err :discard} "setsid" "-f" "bash" "-c"
                            (str "echo $$ > " (pr-str (str base ".pid")) "; sleep 60"))
    (wait-for #(fs/exists? (str base ".pid")))
    (let [identity (varv.super.process/identity-of (parse-long (clojure.string/trim (slurp (str base ".pid")))))]
      (spit (str base ".start") (:start identity))
      identity)))

(deftest an-ended-worker-leaves-no-job-running
  (with-workers
    (fn [c dir repo _]
      (call dir {:command :thread! :args {:title "t"}})
      (start-worker dir "T1" :repo repo)
      (let [root (fs/path (:conversations c) "super-W1")
            during (running-job! root "during")]
        (try
          (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :failed :reason "gave up"}})))
          (is (nil? (varv.super.process/identity-of (:pid during))) "its job is stopped at the finish")
          (is (= "137\n" (slurp (str (fs/path root "jobs" "during.exit")))))
          (let [after (running-job! root "after")]
            (try
              (super/reconcile! c)
              (is (nil? (varv.super.process/identity-of (:pid after))) "a health pass stops one an ended Worker still has")
              (finally (when (varv.super.process/matches? after) (varv.super.process/stop-job! after)))))
          (finally (when (varv.super.process/matches? during) (varv.super.process/stop-job! during))))))))

(deftest a-done-worker-leaves-no-job-or-what-it-started-running
  (with-workers
    (fn [c dir repo _]
      (call dir {:command :thread! :args {:title "t"}})
      (start-worker dir "T1" :repo repo)
      (let [root (fs/path (:conversations c) "super-W1")
            base (str (fs/path root "jobs" "browser"))
            child-file (str base ".child")]
        (fs/create-dirs (fs/parent base))
        (spit (str base ".cmd") "node headed.mjs")
        (babashka.process/shell {:out :discard :err :discard} "setsid" "-f" "bash" "-c"
                                (str "echo $$ > " (pr-str (str base ".pid"))
                                     "; set -m; sleep 60 & echo $! > " (pr-str child-file) "; wait"))
        (is (wait-for #(seq (varv.super.process/read-text child-file))))
        (let [job (varv.super.process/identity-of (parse-long (varv.super.process/read-text (str base ".pid"))))
              child (varv.super.process/identity-of (parse-long (varv.super.process/read-text child-file)))]
          (spit (str base ".start") (:start job))
          (try
            (is (some? child))
            (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})))
            (is (wait-for #(nil? (varv.super.process/identity-of (:pid job)))) "its job is stopped")
            (is (wait-for #(not (varv.super.process/matches? child))) "what the job started in another group is stopped too")
            (finally
              (doseq [p [job child] :when (varv.super.process/matches? p)]
                (babashka.process/shell {:continue true :err :discard} "kill" "-KILL" (str (:pid p)))))))))))

(defn- effect-events [c]
  (locking (:db c)
    (mapv (juxt :kind (comp :kind :data)) (filter #(= :effect-done (:kind %)) (store/events (:db c))))))

(deftest a-finish-the-controller-died-after-is-settled-once-at-restart
  (let [root (fs/create-temp-dir {:prefix "super-effects"})
        dir (str (fs/path root "controller"))
        ran (atom [])
        opts {:dir dir :conversations (str (fs/path root "conversations")) :scan-ms 10
              :launch (assoc (stub-launch dir (str (fs/path root "workspaces")))
                             :retire! (fn [w] (swap! ran conj [:retire (:id w)]) nil)
                             :advance! (fn [{:keys [tip]}] (swap! ran conj [:advance tip]) :moved))}
        c (super/start! opts)]
    (swap! controllers assoc dir c)
    (try
      (doseq [t ["lands" "fails"]] (call dir {:command :thread! :args {:title t}}))
      (run-worker dir "T1")
      (run-worker dir "T2")
      (let [run-of #(get-in @(:state c) [:workers % :wf-run])
            runs [(run-of "W1") (run-of "W2")]]
        (is (= [:active :active] (map #(:status (varv.workflow/status %)) runs)))
        (super/stop! c)
        (let [db (store/open (str (fs/path dir "super.db")))]
          (try (reduce (fn [st cmd] (:state (store/commit! db st :controller cmd)))
                       (store/replay db)
                       [{:id "f1" :command :finish-worker! :args {:worker "W1" :state-after :done :landed "tip1"}}
                        {:id "f2" :command :finish-worker! :args {:worker "W2" :state-after :failed :reason "gave up"}}])
               (finally (store/close! db))))
        (is (= [] @ran))
        (let [c2 (super/start! opts)
              owed #(mapcat (fn [w] (model/obligations @(:state c2) w)) (vals (:workers @(:state c2))))]
          (try
            (is (= [:stop-jobs :close-wf :advance :retire] (get-in @(:state c2) [:workers "W1" :owes])))
            (is (= [:stop-jobs :close-wf :retire] (get-in @(:state c2) [:workers "W2" :owes])))
            (is (wait-for #(= 6 (count (effect-events c2)))) "the first pass after the restart runs them")
            (is (= [[:advance "tip1"] [:retire "W1"]] @ran) "a failed Worker's workspace stays until its thread is archived")
            (is (= [:abandoned :abandoned] (map #(:status (varv.workflow/status %)) runs)))
            (is (re-find #"ended failed: gave up" (pr-str (varv.workflow/status (second runs)))))
            (is (= {:ok "T2"} (call dir {:command :archive! :args {:thread "T2"}})))
            (is (= [[:advance "tip1"] [:retire "W1"] [:retire "W2"]] @ran))
            (is (empty? (owed)))
            (is (= 7 (count (effect-events c2))))
            (locking (:db c2) (is (= (store/replay (:db c2)) @(:state c2))))
            (finally (super/stop! c2))))
        (let [c3 (super/start! opts)]
          (try
            (super/reconcile! c3)
            (Thread/sleep 100)
            (is (= 3 (count @ran)) "a second restart runs nothing again")
            (is (= 7 (count (effect-events c3))))
            (finally (super/stop! c3)))))
      (finally (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-failing-effect-is-retried-until-it-succeeds
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-retry"}))
        tries (atom 0)
        c (super/start! {:dir dir :conversations (str (fs/create-temp-dir {:prefix "varv-super-retry-conv"})) :scan-ms 10 :health-ms 20
                         :launch (assoc (stub-launch dir (str (fs/create-temp-dir {:prefix "varv-super-retry-ws"})))
                                        :retire! (fn [_]
                                                   (if (< (swap! tries inc) 3)
                                                     (throw (ex-info "jj is locked" {}))
                                                     nil)))})]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "t"}})
      (run-worker dir "T1")
      (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done :override "test"}})) "the finish stands")
      (is (wait-for #(empty? (model/obligations @(:state c) (get-in @(:state c) [:workers "W1"])))))
      (is (= 3 @tries))
      (is (= [[:effect-done :stop-jobs] [:effect-done :close-wf] [:effect-done :retire]]
             (effect-events c)))
      (finally (super/stop! c) (swap! opened dissoc dir) (swap! controllers dissoc dir)))))

(deftest a-dead-session-waits-for-resume-holding-no-slot
  (with-workers
    (fn [c dir repo launches]
      (call dir {:command :thread! :args {:title "recover me"}})
      (call dir {:command :thread! :args {:title "b"}})
      (call dir {:command :thread! :args {:title "c"}})
      (call dir {:command :thread! :args {:title "d"}})
      (start-worker dir "T1" :repo repo)
      (start-worker dir "T2" :repo repo)
      (let [c (assoc c :restart-grace-ms -1)
            health #(get-in @(:state c) [:workers % :health :classification])]
        (with-redefs [varv.workflow/status (fn [_] {:status :active :phase :implement})]
          (dotimes [_ 2] (super/reconcile! c))
          (is (= 2 (count @launches)) "nothing is relaunched")
          (is (= [:session-ended :working] [(health "W1") (get-in @(:state c) [:workers "W1" :state])]))
          (is (= :needs-attention (model/section @(:state c) (get-in @(:state c) [:threads "T1"]))))
          (is (re-find #"Resume it" (:line (first (:threads (first (model/sections @(:state c))))))))
          (is (not (model/holds-slot? @(:state c) (get-in @(:state c) [:workers "W1"]))) "an ended session holds no slot")
          (is (= :working (:state (:ok (start-worker dir "T3" :repo repo)))) "so a third Worker starts under a cap of two")
          (is (= :working (:state (:ok (start-worker dir "T4" :repo repo)))) "and a fourth")
          (is (= :cap-full (:error (call dir {:command :resume! :args {:thread "T1"}}))) "a resume waits for a free slot")
          (call dir {:command :finish-worker! :args {:worker "W3" :state-after :failed :reason "x"}})
          (let [old-token (:token (first @launches))]
            (is (= {:ok "W1"} (call dir {:command :resume! :args {:thread "T1"}})))
            (is (= 5 (count @launches)))
            (is (= ["super-W1" "run-W1"] ((juxt :conversation :wf-run) (last @launches))) "the same conversation and wf run")
            (is (not= old-token (:token (last @launches))) "with a fresh token")
            (is (= :unauthorized (:error (call dir {:token old-token :command :note! :args {:text "x"}}))) "the old token is revoked"))
          (is (some #(re-find #"^\[Recovery\]" (:text %)) (vals (:outbox @(:state c)))))
          (is (model/holds-slot? @(:state c) (get-in @(:state c) [:workers "W1"])) "it holds its slot again")
          (is (= :not-ended (:error (call dir {:command :resume! :args {:thread "T1"}})))))
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(deftest replying-to-a-dead-session-reopens-it
  (with-workers
    (fn [c dir repo launches]
      (call dir {:command :thread! :args {:title "stranded"}})
      (start-worker dir "T1" :repo repo)
      (let [c (assoc c :restart-grace-ms -1)
            a (:ok (call dir {:token (:token (first @launches)) :command :ask! :args {:kind :question :text "ok?" :options [{:id "y" :label "Yes"}]}}))]
        (with-redefs [varv.workflow/status (fn [_] {:status :active :phase :implement})]
          (dotimes [_ 2] (super/reconcile! c))
          (is (model/session-ended? (get-in @(:state c) [:workers "W1"])))
          (call dir {:command :reply! :args {:thread "T1" :asks-version (get-in @(:state c) [:threads "T1" :asks-version]) :picks {a "y"}}})
          (is (= [2 "super-W1"] [(count @launches) (:conversation (last @launches))]) "the reply reopens its session")
          (is (not (model/session-ended? (get-in @(:state c) [:workers "W1"])))))
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(deftest cancelling-an-ended-session-keeps-its-slot-free
  (let [w {:id "W1" :thread "T1" :state :cancelling :health {:classification :session-ended}}
        state {:threads {"T1" {:id "T1" :worker "W1"}} :workers {"W1" w}}]
    (is (model/session-ended? w))
    (is (not (model/holds-slot? state w)))
    (is (thrown-with-msg? Exception #"has not ended"
                          (model/decide* state {:command :resume! :args {:thread "T1"}})))))

(deftest an-ended-session-stays-ended-when-health-names-another-problem
  (let [w {:id "W1" :thread "T1" :state :working :wf-run "r1"}
        state {:threads {"T1" {:id "T1" :worker "W1"}} :workers {"W1" w}}
        observe (fn [obs] (assoc w :health (model/health state w (merge {:agent nil :jobs [] :wf {:status :active} :repl? false :waits {}} obs) 0 60000)))
        resume (fn [w] (try (:result (model/decide* (assoc-in state [:workers "W1"] w) {:command :resume! :args {:thread "T1"}}))
                            (catch Exception e (:error (ex-data e)))))]
    (is (model/session-ended? (observe {})))
    (let [lost (observe {:jobs [{:id "j1" :state :lost}]})]
      (is (= :needs-human (get-in lost [:health :classification])))
      (is (model/session-ended? lost))
      (is (not (model/holds-slot? state lost)))
      (is (= "W1" (resume lost))))
    (let [missing (observe {:wf {:status :missing}})]
      (is (not (model/holds-slot? state missing)))
      (is (= :wf-missing (resume missing))))
    (is (not (model/session-ended? (observe {:agent {:pid 1 :start "s"} :repl? true}))) "a live session has not ended")))

(deftest a-launch-that-meets-the-host-down-waits-instead-of-failing
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-ed"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-edconv"}))
        up (atom false)
        opened (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :restart-grace-ms -1
                         :launch {:wf-start! (fn [_ w] (str "run-" (:id w)))
                                  :host-up? #(deref up)
                                  :open! (fn [spec] (if @up (do (swap! opened conj (:conversation spec)) "buf")
                                                        (throw (ex-info "varv host is not running" {:error :no-host}))))}})]
    (try
      (call dir {:command :thread! :args {:title "t"}})
      (is (= :starting (:state (:ok (start-worker dir "T1" :repo (jj-repo))))))
      (is (= :starting (get-in @(:state c) [:workers "W1" :state])))
      (reset! up true)
      (with-redefs [varv.workflow/status (fn [_] {:status :active :phase :implement})]
        (super/reconcile! c))
      (is (= ["super-W1"] @opened))
      (is (= :working (get-in @(:state c) [:workers "W1" :state])))
      (finally (super/stop! c)))))

(deftest the-controller-keeps-a-router-running-once-the-host-is-up
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-rt"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-rtconv"}))
        up (atom false)
        opened (atom [])
        session (atom nil)
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :restart-grace-ms -1 :manage-router true
                         :launch {:host-up? #(deref up)
                                  :open-router! (fn [{:keys [conversation token]}]
                                                  (swap! opened conj [conversation token])
                                                  (reset! session (varv.inbox/start! {:root (str (fs/path conversations conversation)) :deliver (fn [_])})))}})]
    (try
      (is (wait-for #(pos? @(:last-health c))) "the dispatcher's first pass is done")
      (super/reconcile! c)
      (is (= [] @opened) "host down: no Router yet")
      (reset! up true)
      (super/reconcile! c)
      (super/reconcile! c)
      (is (= ["router"] (map first @opened)) "started once, kept while its session lives")
      (is (= "router" (get-in @(:state c) [:router :router :conversation])))
      (is (= {:ok []} (call dir {:token (second (first @opened)) :command :threads})) "its token is the Router's")
      (varv.inbox/stop! @session)
      (super/reconcile! c)
      (is (= 2 (count @opened)) "a Router whose session ended is started again")
      (is (= :unauthorized (:error (call dir {:token (second (first @opened)) :command :threads}))) "and the old token is revoked")
      (finally (some-> @session varv.inbox/stop!) (super/stop! c)))))

(deftest the-controller-restarts-the-router-on-request-only-once-it-is-idle
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-rr"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-rrconv"}))
        opened (atom [])
        session (atom nil)
        root (str (fs/path conversations "router"))
        request (fs/path dir super/router-restart-file)
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :restart-grace-ms -1 :router-idle-ms 50 :manage-router true
                         :sessions {:sweep! (fn [_] {:shells-ended 0 :timers-swept 0 :mail-timers 0})}
                         :launch {:host-up? (constantly true)
                                  :open-router! (fn [{:keys [conversation token]}]
                                                  (some-> @session varv.inbox/stop!)
                                                  (swap! opened conj [conversation token])
                                                  (reset! session (varv.inbox/start! {:root (str (fs/path conversations conversation)) :deliver (fn [_])})))}})]
    (try
      (is (wait-for #(pos? @(:last-health c))) "the dispatcher's first pass is done")
      (super/reconcile! c)
      (is (= 1 (count @opened)))
      (varv.inbox/announce! {:root root} true)
      (spit (str request) "{:by \"make refresh\"}")
      ;; Its writer pokes the controller, which otherwise finds it at the next health pass.
      (call dir {:command :poke})
      (Thread/sleep 300)
      (is (= 1 (count @opened)) "a Router in a turn is not restarted")
      (is (fs/exists? request) "and the request waits")
      (varv.inbox/announce! {:root root} false)
      (let [m (varv.inbox/send! root "a reply" nil {})]
        (Thread/sleep 300)
        (is (= 1 (count @opened)) "nor one with mail it has not taken")
        (varv.inbox/ack! {:root root} (:id m)))
      (is (wait-for #(= 2 (count @opened))) "an idle Router is reopened on its conversation")
      (is (= "router" (first (second @opened))))
      (is (wait-for #(not (fs/exists? request))) "and the request is done")
      (is (= :unauthorized (:error (call dir {:token (second (first @opened)) :command :threads}))) "the old session's token is revoked")
      (is (= {:ok []} (call dir {:token (second (second @opened)) :command :threads})) "the new one holds the Router's")
      (varv.inbox/stop! @session)
      (reset! session nil)
      (spit (str request) "{}")
      ;; Nothing is live, so the controller sleeps: a writer pokes it, as a job's exit does.
      (is (= {:ok true} (call dir {:command :poke})) "a poke needs no token")
      (is (wait-for #(not (fs/exists? request))) "with no Router running the request is dropped")
      (is (= 2 (count @opened)) "without opening one; ensure-router! starts it on the current code")
      (finally (some-> @session varv.inbox/stop!) (super/stop! c)))))

(deftest surviving-workers-are-observed-not-restarted-and-cancel-waits-for-the-session
  (with-workers
    (fn [c dir repo launches]
      (call dir {:command :thread! :args {:title "survive sleep"}})
      (start-worker dir "T1" :repo repo)
      (let [root (str (fs/path (:conversations c) "super-W1"))
            poller (varv.inbox/start! {:root root :project repo :scan-ms 5 :deliver (fn [_])})]
        (try
          (dotimes [_ 2] (super/reconcile! (assoc c :restart-grace-ms -1)))
          (is (= 1 (count @launches)))
          (is (= (.pid (java.lang.ProcessHandle/current)) (get-in @(:state c) [:workers "W1" :health :process :pid])))
          (is (= {:ok "W1"} (call dir {:command :cancel! :args {:thread "T1" :reason "stop now"}})))
          (is (= :cancelling (get-in @(:state c) [:workers "W1" :state])))
          (is (= "W1" (get-in @(:state c) [:threads "T1" :worker])))
          (is (wait-for #(some (fn [m] (= "cancel" (:kind m))) (varv.inbox/pending root))))
          (let [[m :as cancels] (filter #(= "cancel" (:kind %)) (varv.inbox/pending root))
                row (some #(when (= :cancel (:delivery %)) %) (vals (:outbox @(:state c))))]
            (is (= [{:id (model/message-id (:id row)) :kind "cancel" :text "[Cancelled] stop now"}] cancels)
                "the cancellation is an outbox row's message")
            (super/reconcile! c)
            (is (= :cancelling (get-in @(:state c) [:workers "W1" :state])) "it waits for the session to take it")
            (varv.inbox/ack! {:root root} (:id m))
            (is (wait-for #(= :done (get-in @(:state c) [:outbox (:id row) :state])))))
          (super/reconcile! c)
          (is (= :cancelled (get-in @(:state c) [:workers "W1" :state])))
          (is (nil? (get-in @(:state c) [:threads "T1" :worker])))
          (finally (varv.inbox/stop! poller)))))))

(deftest sigkill-controller-rediscovers-a-running-job-without-relaunch
  (let [root (fs/create-temp-dir {:prefix "super-sigkill"})
        dir (str (fs/path root "controller"))
        conversations (str (fs/path root "conversations"))
        opts {:dir dir :conversations conversations :scan-ms 10}
        proc (babashka.process/process
               {:out :string :err :string}
               "snabb" "-cp" "src" "-e"
               (str "(require '[varv.super :as s] '[babashka.fs :as fs]) (s/start! (assoc " (pr-str opts)
                    " :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path " (pr-str (str root)) " (:thread w)))))"
                    " :open! (fn [{:keys [token]}] (spit " (pr-str (str root "/token")) " token) \"buf\")})) @(promise)"))
        base (str (fs/path conversations "super-W1" "jobs" "survivor"))]
    (try
      (is (wait-for #(fs/exists? (fs/path dir "port"))))
      (call dir {:command :thread! :args {:title "survivor"}})
      (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}})
      (is (wait-for #(fs/exists? (fs/path root "token"))))
      (fs/create-dirs (fs/parent base))
      (spit (str base ".cmd") "one execution")
      (babashka.process/shell {:out :discard :err :discard} "setsid" "-f" "bash" "-c"
        (str "echo $$ > " (pr-str (str base ".pid"))
             "; stat=$(cat /proc/$$/stat); rest=${stat##*) }; set -- $rest; shift 19; echo $1 > " (pr-str (str base ".start"))
             "; while [ ! -f " (pr-str (str base ".release")) " ]; do sleep 0.02; done; echo ran >> "
             (pr-str (str base ".log")) "; echo 0 > " (pr-str (str base ".exit"))))
      (is (wait-for #(fs/exists? (str base ".start"))))
      (.destroyForcibly (:proc proc))
      (deref proc 10000 nil)
      (let [c (super/start! opts)]
        (try
          (super/reconcile! c)
          (is (= :running (get-in @(:state c) [:workers "W1" :health :jobs 0 :state])))
          (is (= ["o1"] (keys (:outbox @(:state c)))) "only the brief")
          (spit (str base ".release") "go")
          (is (wait-for #(some (fn [m] (clojure.string/starts-with? (:text m) "[Job")) (varv.inbox/pending (str (fs/path conversations "super-W1"))))))
          (is (= "ran\n" (slurp (str base ".log"))))
          (is (= 1 (count (filter #(= :job-exited (:kind %)) (store/events (:db c))))))
          (finally (super/stop! c))))
      (finally
        (spit (str base ".release") "go")
        (when (babashka.process/alive? proc) (.destroyForcibly (:proc proc)))
        (fs/delete-tree root)))))

(deftest a-draft-lives-in-the-controller-until-a-reply-takes-it
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!
              draft #(get-in @(:state c) [:threads "T1" :draft])]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (let [{:keys [token version]} (thread-with-ask dir)
                  updated (get-in @(:state c) [:threads "T1" :updated-at])]
              (pane/pick! "T1" 2)
              (pane/note! "T1" "only for a week")
              (is (= {:picks {"a1" "week"} :note "only for a week" :asks-version version} (draft)))
              (is (= updated (get-in @(:state c) [:threads "T1" :updated-at])) "a draft does not move the thread in the Inbox")
              (fs/delete-if-exists pane/*state-file*)
              (is (re-find #"2\. Yes, for a week  <- picked" (pane/org-view (:ok (call dir {:command :sections :args {}}))))
                  "the pick outlives this client's state, as across an Emacs restart")
              (pane/send! "T1")
              (is (= [[{"a1" "week"} "only for a week"]] (mapv (juxt :picks :note) (vals (:replies @(:state c))))))
              (is (nil? (draft)) "the reply takes the draft")
              (call dir {:token token :command :ask! :args {:kind :question :text "Again?" :options [{:id "y" :label "Y"}]}})
              (pane/note! "T1" "hm")
              (call dir {:token token :command :ask! :args {:kind :question :text "And?" :options [{:id "z" :label "Z"}]}})
              (is (thrown-with-msg? Exception #"stale" (pane/pick! "T1" 1)) "a draft from before a new ask refuses a pick")
              (pane/-main "clear" "T1")
              (is (nil? (draft)))
              (pane/pick! "T1" 1)
              (is (= {"a3" "z"} (:picks (draft))))
              (locking (:db c) (is (= (store/replay (:db c)) @(:state c)))))))))))

(deftest voice-drafts-need-send-and-action-asks-require-keyboard
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (let [{:keys [token]} (thread-with-ask dir)]
              (pane/select! "T1")
              (is (= {:thread "T1" :draft true :option 2} (voice/submit! "option two" :target :selected)))
              (is (= {"a1" "week"} (get-in @(:state c) [:threads "T1" :draft :picks])) "the pick is the thread's draft in the controller")
              (is (= {} (:replies @(:state c))))
              (is (= {:thread "T1" :sent true} (voice/submit! "send" :target :selected)))
              (is (= [{"a1" "week"}] (mapv :picks (vals (:replies @(:state c))))))
              (call dir {:token token :command :ask! :args {:kind :action :text "Switch system?" :options [{:id "yes" :label "Yes"}]}})
              (is (thrown-with-msg? Exception #"Voice cannot approve" (voice/submit! "option one" :target :selected)))
              (pane/pick! "T1" 1)
              (is (thrown-with-msg? Exception #"keyboard" (voice/submit! "send" :target :selected))))))))))

(deftest voice-expiry-handle-precedence-and-stale-drafts
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (let [{:keys [token]} (thread-with-ask dir)]
              (call dir {:command :register-router! :args {:conversation "router"}})
              (call dir {:command :thread! :args {:title "second"}})
              (run-worker dir "T2")
              (pane/select! "T2")
              (is (= {:thread "T1" :draft true :option 2} (voice/submit! "tee one, option two")))
              (call dir {:token token :command :ask! :args {:kind :question :text "A new question" :options []}})
              (is (thrown? Exception (voice/submit! "tee one send")))
              (spit pane/*state-file* (pr-str {:selected {:thread "T2" :at 1}}))
              (is (= {:to :router} (voice/submit! "investigate my build" :target :selected)))
              (is (= :voice (:origin (:data (last (filter #(= :router-queued (:kind %)) (store/events (:db c)))))))))))))))

(deftest the-agent-voice-binding-goes-to-the-router-whatever-the-inbox-selected
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))
                        voice/eko! (fn [& _] {:exit 0 :out "Hey, look at my commit history"})]
            (thread-with-ask dir)
            (call dir {:command :register-router! :args {:conversation "router"}})
            (pane/select! "T1")
            (is (= {:to :router} (voice/stop!)))
            (is (= ["[voice] (spoken) Hey, look at my commit history"] (mapv :text (filter #(= "router" (:conversation %)) (vals (:outbox @(:state c)))))))
            (is (nil? (get-in @(:state c) [:threads "T1" :draft])) "no draft was made on the selected thread")
            (testing "a spoken handle still names its thread"
              (is (= {:thread "T1" :draft true :option 2} (voice/submit! "tee one, option two"))))
            (testing "the selected-thread mode keeps acting on the selection"
              (is (= {:thread "T1" :sent true} (voice/submit! "send" :target :selected))))))))))

(deftest handle-input-does-not-target-undeliverable-workers
  (doseq [[worker-state conversation] [[:queued nil] [:starting nil] [:cancelling "super-W1"]]]
    (let [state (-> model/empty-state
                    (assoc-in [:threads "T1"] {:id "T1" :worker "W1"})
                    (assoc-in [:workers "W1"] {:id "W1" :thread "T1" :state worker-state :conversation conversation}))]
      (is (= :not-running
             (try (model/decide state :owner {:id "voice-probe" :command :say!
                                              :args {:text "tee one use plan B" :origin :voice}})
                  :accepted
                  (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))))))

(deftest the-router-sandbox-never-falls-back-to-the-owner-token
  (is (= [:unauthorized "varv super: no Router token"]
         (try (sandbox/eval-in (sandbox/context sandbox/bindings) "(super-threads)")
              (catch clojure.lang.ExceptionInfo e [(:error (ex-data e)) (ex-message e)])))))

(defn- fake-nrepl!
  "A loopback socket that answers each request with one bencode map, as
  `describe` does, with its port in ROOT/repl.port. Returns the server."
  [root]
  (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getLoopbackAddress))]
    (spit (str (fs/path root "repl.port")) (str (.getLocalPort server)))
    (doto (Thread. #(try (loop []
                           (with-open [s (.accept server)]
                             (bencode.core/read-bencode (java.io.PushbackInputStream. (.getInputStream s)))
                             (bencode.core/write-bencode (.getOutputStream s) {"status" ["done"]})
                             (.flush (.getOutputStream s)))
                           (recur))
                         (catch java.net.SocketException _ nil)))
      (.setDaemon true) (.start))
    server))

(deftest health-is-decided-from-what-the-controller-observed
  (let [w {:id "W1" :thread "T1" :state :working :conversation "super-W1" :wf-run "run1"}
        state {:outbox {"o1" {:id "o1" :thread "T1" :state :sent :conversation "super-W1"}}}
        asked (assoc state :asks {"a1" {:id "a1" :thread "T1" :worker "W1" :state :open :stopped true}})
        alive {:agent {:pid 7 :start "9"} :jobs [] :wf {:status :active} :repl? true :waits {}}
        judge (fn [w obs] ((juxt :classification :problem) (model/health state w obs 1000 60000)))
        judge-asked (fn [w obs] ((juxt :classification :problem) (model/health asked w obs 1000 60000)))]
    (is (= [:running nil] (judge w alive)))
    (is (= [:waiting nil] (judge-asked w alive)) "a stopped ask is open")
    (is (= [:running nil] (judge-asked w (assoc-in alive [:agent :busy] true))) "a turn wins over a stopped ask")
    (is (= [:running nil] (judge-asked (assoc w :id "W2") alive)) "another Worker's ask")
    (is (= [:waiting nil] (judge (assoc w :state :queued) {})))
    (is (= [:needs-human "Its session (pid 7) is alive but its REPL does not answer."] (judge w (assoc alive :repl? false))))
    (is (= [:needs-human "Delivery o1 has waited 2 min in its mailbox while the Worker runs; it is not taking messages."]
           (judge w (assoc alive :waits {"o1" 120000}))))
    (is (= [:running nil] (judge w (assoc alive :waits {"o1" 59999}))) "younger than the limit")
    (is (= [:needs-human "Job j1 can no longer be identified as the process that started it; check it before anything kills or reruns it."]
           (judge w (assoc alive :jobs [{:id "j1" :state :lost}]))))
    (is (= [:needs-human "Its wf run run1 is missing, so it cannot be resumed."] (judge w (assoc alive :wf {:status :missing}))))
    (is (= [:session-ended "Its session ended. Resume it with u in the Inbox or varv inbox resume T1."] (judge w {:jobs [] :waits {}})))
    (is (= [:starting nil] (judge (assoc w :state :starting) {:jobs [] :waits {}})))
    (is (= "o1" (:oldest-unacked (model/health state w alive 1000 60000))))
    (is (= [500 1000] (mapv #(:since (model/health state (assoc w :health {:classification % :since 500}) alive 1000 60000)) [:running :waiting]))
        "since holds while the classification holds")))

(deftest a-steady-worker-writes-its-health-once
  (with-controller
    (fn [c dir _]
      (call dir {:command :thread! :args {:title "steady"}})
      (run-worker dir "T1")
      (let [before (count (store/events (:db c)))]
        (dotimes [_ 10] (super/reconcile! c))
        (is (= [:health-observed :health-observed] (map :kind (drop before (store/events (:db c)))))
            "a problem is written when first seen and when the next pass confirms it, then nothing new")
        (is (= :session-ended (get-in @(:state c) [:workers "W1" :health :classification])))))))

(deftest a-delivery-left-in-a-live-workers-mailbox-past-the-policy-age-needs-you
  (with-controller
    (fn [c dir conversations]
      (call dir {:command :thread! :args {:title "stuck mailbox"}})
      (run-worker dir "T1")
      (let [root (str (fs/path conversations "super-W1"))
            poller (varv.inbox/start! {:root root :project root :scan-ms 5 :deliver (fn [_])})
            server (fake-nrepl! root)
            health #(get-in @(:state c) [:workers "W1" :health])
            row #(first (:threads (first (filter (fn [s] (= :needs-attention (:section s))) (model/sections @(:state c))))))]
        (try
          (call dir {:command :steer! :args {:thread "T1" :text "use plan B"}})
          (is (wait-for #(= :sent (get-in @(:state c) [:outbox "o2" :state]))))
          (super/reconcile! c)
          (is (= [:running nil] [(:classification (health)) (:problem (health))]) "a fresh delivery is not an anomaly")
          (super/reconcile! (assoc c :policy {:stale-delivery-minutes 0}))
          (is (nil? (row)) "one pass that saw it is not yet a problem")
          (super/reconcile! (assoc c :policy {:stale-delivery-minutes 0}))
          (let [problem (str "Delivery o2" " has waited 0 min in its mailbox while the Worker runs; it is not taking messages.")]
            (is (= [:needs-human problem] [(:classification (health)) (:problem (health))]))
            (is (= ["T1" problem] [(:id (row)) (:line (row))]) "the row says why it needs you"))
          (doseq [m (varv.inbox/pending root)] (varv.inbox/ack! {:root root} (:id m)))
          (is (wait-for #(= :done (get-in @(:state c) [:outbox "o2" :state]))))
          (super/reconcile! (assoc c :policy {:stale-delivery-minutes 0}))
          (is (= [:running nil] [(:classification (health)) (:problem (health))]) "it clears once the Worker takes it")
          (varv.inbox/stop! poller)
          (super/reconcile! c)
          (is (= :session-ended (:classification (health))) "a session gone with its wf run kept waits to be resumed")
          (finally (varv.inbox/stop! poller) (.close server)))))))

(deftest a-continued-workers-repl-is-probed-where-it-runs
  (with-controller
    (fn [c dir conversations]
      (call dir {:command :thread! :args {:title "continued"}})
      (run-worker dir "T1")
      (let [root (str (fs/path conversations "super-W1"))
            next-root (str (fs/create-dirs (fs/path conversations "conv-2")))
            poller (varv.inbox/start! {:root root :project root :scan-ms 5 :deliver (fn [_])})
            dead (doto (java.net.ServerSocket. 0 50 (java.net.InetAddress/getLoopbackAddress)) .close)
            _ (spit (str (fs/path root "repl.port")) (str (.getLocalPort dead)))
            _ (spit (str (fs/path root "continued-in")) "conv-2")
            _ (fs/create-dirs (fs/path conversations "conv-3"))
            _ (spit (str (fs/path next-root "continued-in")) "conv-3")
            server (fake-nrepl! next-root)
            jobs (str (fs/create-dirs (fs/path next-root "jobs")))]
        (spit (str (fs/path jobs "j1.cmd")) "true")
        (spit (str (fs/path jobs "j1.exit")) "3\n")
        (try
          (is (wait-for #(varv.inbox/agent root)))
          (super/observe-jobs! c)
          (is (= 3 (get-in @(:state c) [:workers "W1" :jobs "j1" :exit])) "a job the REPL started in conv-2 is seen")
          (super/reconcile! c)
          (is (= [true nil] ((juxt :repl :problem) (get-in @(:state c) [:workers "W1" :health])))
              "the REPL started in conv-2 keeps running after conv-3 continues it")
          (finally (varv.inbox/stop! poller) (.close server)))))))

(deftest a-worker-whose-launch-fails-is-failed-with-the-reason-and-frees-its-slot
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-lf"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-lfconv"}))
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :policy {:workers 1}
                         :launch {:workspace! (fn [_ _] (throw (ex-info "jj workspace add: no repo" {})))}})]
    (try
      (call dir {:command :thread! :args {:title "bad repo"}})
      (is (= :failed (:error (start-worker dir "T1" :repo "/nonexistent"))))
      (is (= :failed (get-in @(:state c) [:workers "W1" :state])))
      (let [row (first (:threads (first (model/sections @(:state c)))))]
        (is (= [:needs-attention "Launch failed: jj workspace add: no repo"] [(:section row) (:line row)])))
      (call dir {:command :thread! :args {:title "next"}})
      (start-worker dir "T2" :repo "/nonexistent")
      (is (= :failed (get-in @(:state c) [:workers "W2" :state])) "W2 was not queued behind the dead W1")
      (finally (super/stop! c)))))

(deftest start-worker-refuses-a-missing-required-flag-before-any-workspace
  (with-workers
    (fn [c dir repo launches]
      (call dir {:command :thread! :args {:title "no check"}})
      (is (= [:invalid :check] ((juxt :error (comp :field :data)) (start-worker dir "T1" :repo repo :check nil))))
      (is (= :unknown-workflow (:error (start-worker dir "T1" :repo repo :workflow :nope))))
      (is (empty? (:workers @(:state c))))
      (is (not (fs/exists? (fs/path dir "workspaces"))))
      (is (= :working (:state (:ok (start-worker dir "T1" :repo repo))))))))

(deftest routed-messages-ride-along-in-the-routers-next-batch-but-never-wake-it
  (with-controller
    (fn [c dir conversations]
      (call dir {:command :register-router! :args {:conversation "router"}})
      (call dir {:command :thread! :args {:title "Alt+W"}})
      (run-worker dir "T1")
      (let [router (fs/path conversations "router")
            prompts #(mapv (fn [f] (:text (cheshire.core/parse-string (slurp (str f)) true))) (fs/glob router "mailbox/*.json"))]
        (call dir {:command :say! :args {:text "T1 keep the alias" :origin :rex}})
        (is (wait-for #(seq (fs/glob (fs/path conversations "super-W1") "mailbox/*.json"))) "the Worker got it")
        (Thread/sleep 100)
        (is (= [] (prompts)) "a routed message alone wakes no Router")
        (call dir {:command :say! :args {:text "what is running" :origin :phone}})
        (is (wait-for #(seq (prompts))))
        (is (wait-for #(= 2 (count (prompts)))))
        (is (= ["[routed to T1 W1 from rex] keep the alias" "o4 [phone] what is running"] (sort (prompts))))
        (testing "typed messages from a Rex pane route the same way"
          (call dir {:command :say! :args {:text "T1 and under Rex" :origin :rex}})
          (call dir {:command :say! :args {:text "anything else" :origin :rex}})
          (is (wait-for #(= 4 (count (prompts)))))
          (is (some #{"[routed to T1 W1 from rex] and under Rex"} (prompts)))
          (is (some #(re-find #"^o\d+ \[rex\] anything else$" %) (prompts))))
        (testing "obs triage's automatic reports reach the Router tagged [obs], even one that names a thread"
          (call dir {:command :say! :args {:text "T1 wireplumber at 35% CPU for 30 min" :origin :obs}})
          (is (wait-for #(= 5 (count (prompts)))))
          (is (some #(re-find #"^o\d+ \[obs\] T1 wireplumber at 35% CPU for 30 min$" %) (prompts)))
          (is (not-any? #(str/includes? (slurp (str %)) "wireplumber") (fs/glob (fs/path conversations "super-W1") "mailbox/*.json"))))
        (testing "sim hunter's automatic reports reach the Router tagged [sim] and never steer live Workers"
          (call dir {:command :say! :args {:text "T1 [sim] segel:confined failed on seed 399" :origin :sim}})
          (is (wait-for #(= 6 (count (prompts)))))
          (is (some #(re-find #"^o\d+ \[sim\] T1 \[sim\] segel:confined failed on seed 399$" %) (prompts)))
          (is (not-any? #(str/includes? (slurp (str %)) "segel:confined") (fs/glob (fs/path conversations "super-W1") "mailbox/*.json"))))
        (testing "Herdr is gone, so its origin is refused"
          (is (= :invalid (:error (call dir {:command :say! :args {:text "T1 hi" :origin :herdr}})))))))))

(deftest pictures-ride-with-a-message-to-the-router-or-the-worker-it-is-routed-to
  (with-controller
    (fn [_ dir conversations]
      (call dir {:command :register-router! :args {:conversation "router"}})
      (call dir {:command :thread! :args {:title "Popup shots"}})
      (run-worker dir "T1")
      (let [texts (fn [conv] (mapv #(:text (cheshire.core/parse-string (slurp (str %)) true))
                                   (sort (fs/glob (fs/path conversations conv) "mailbox/*.json"))))
            line "[Image from the popup: /s/a.png. See it with (look \"your question\" \"/s/a.png\").]"]
        (is (= {:ok {:to :router}} (call dir {:command :say! :args {:text "what is this" :origin :popup :images ["/s/a.png"]}})))
        (is (wait-for #(seq (texts "router"))))
        (is (re-matches #"o\d+ \[popup\] what is this" (first (str/split (first (texts "router")) #"\n\n"))))
        (is (= line (second (str/split (first (texts "router")) #"\n\n"))) "the Router's message names the picture on its own line")
        (testing "a picture alone, with no words, is a message"
          (is (= {:ok {:to :router}} (call dir {:command :say! :args {:text "" :origin :popup :images ["/s/b.png"]}}))))
        (testing "routed to a Worker, the picture goes to it; the Router only hears of it"
          (is (= {:ok {:to "W1" :thread "T1"}} (call dir {:command :say! :args {:text "T1 see this" :origin :popup :images ["/s/a.png"]}})))
          (is (wait-for #(some (fn [t] (str/includes? t "see this")) (texts "super-W1"))))
          (is (= (str "[T1 from popup] see this\n\n" line) (some #(when (str/includes? % "see this") %) (texts "super-W1")))))
        (testing "what is not an absolute picture path is refused, and nothing is sent"
          (doseq [bad [["rel.png"] ["/etc/passwd"] ["/a b.png"] "/s/a.png" (vec (repeat 5 "/s/a.png"))]]
            (is (= :invalid (:error (call dir {:command :say! :args {:text "x" :origin :popup :images bad}}))) (pr-str bad))))
        (testing "no words and no picture is still refused"
          (is (= :invalid (:error (call dir {:command :say! :args {:text " " :origin :popup :images []}})))))))))

(deftest approval-binds-to-the-reviewed-revision-and-its-evidence
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-ap"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-apconv"}))
        wf-root (str (fs/create-temp-dir {:prefix "varv-super-wf"}))
        evidence (fs/path wf-root "run-W1" "evidence")
        repo (jj-repo)
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :wf-root wf-root
                         :launch {:wf-start! (fn [_ w] (str "run-" (:id w))) :open! (fn [_] "wC:p1")}})]
    (try
      (fs/create-dirs evidence)
      (spit (str (fs/path evidence "verify.md")) "checks pass")
      (call dir {:command :thread! :args {:title "review me"}})
      (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "b" :repo repo}})
      (let [ask! (fn [m] (call dir {:command :ask! :args (merge {:thread "T1" :worker "W1" :kind :review :text "Ship it?"} m)}))]
        (is (= :invalid (:error (ask! {}))) "a review names its revision")
        (let [a1 (:ok (ask! {:revision "c068de11"}))
              sha (:evidence-sha (get-in @(:state c) [:asks a1]))
              approve #(call dir {:command :approve! :args (merge {:thread "T1" :ask a1 :revision "c068de11" :evidence-sha sha} %)})]
          (is (= 64 (count sha)))
          (is (= :stale (:error (approve {:revision "deadbeef"}))))
          (is (= :stale (:error (approve {:evidence-sha "0000"}))))
          (spit (str (fs/path evidence "verify.md")) "checks pass, then one more edit")
          (is (= [:stale "the evidence changed since the review was asked"] ((juxt :error :message) (approve {}))))
          (let [a2 (:ok (ask! {:revision "c068de12" :supersedes [a1]}))
                sha2 (:evidence-sha (get-in @(:state c) [:asks a2]))]
            (is (= :stale (:error (approve {}))) "a superseded review cannot be approved")
            (let [r (:ok (call dir {:command :approve! :args {:thread "T1" :ask a2 :revision "c068de12" :evidence-sha sha2}}))]
              (is (= :sent (get-in @(:state c) [:asks a2 :state])))
              (is (clojure.string/includes? (:text (get-in @(:state c) [:outbox (get-in @(:state c) [:replies r :outbox])]))
                                 (str "Approved " a2 " at revision c068de12 (evidence " (subs sha2 0 8) ")")))))))
      (finally (super/stop! c)))))

(deftest the-inbox-approves-a-review-at-what-it-shows-and-voice-cannot
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (call dir {:command :thread! :args {:title "review"}})
            (let [token (run-worker dir "T1")]
              (call dir {:token token :command :ask! :args {:kind :review :text "Ship it?" :revision "c068de11" :stopped true}})
              (is (clojure.string/includes? (pane/org-view (:ok (call dir {:command :sections :args {}})))
                                            "revision c068de11  evidence e3b0c442  A approve")
                  "the outline shows what A approves")
              (is (thrown-with-msg? Exception #"Voice cannot approve" (voice/submit! "tee one approve")))
              (is (thrown-with-msg? Exception #"Voice cannot approve" (voice/submit! "tee one option one")))
              (is (= :open (get-in @(:state c) [:asks "a1" :state])))
              (let [r (pane/approve! "T1")]
                (is (= {"a1" "c068de11"} (get-in @(:state c) [:replies r :approved])))
                (is (= :sent (get-in @(:state c) [:asks "a1" :state])))))))))))

(deftest the-list-holds-its-order-while-you-look-and-new-threads-wait
  (let [row (fn [id & {:as m}] (merge {:id id :title id} m))
        before [{:section :stopped :threads [(row "T1")]} {:section :working :threads [(row "T2") (row "T3")]}]
        shown (model/order before)
        now [{:section :stopped :threads [(row "T1") (row "T3" :line "Can I push?")]}
             {:section :working :threads [(row "T2") (row "T4")]}]
        {:keys [sections fresh]} (model/hold shown now)]
    (is (= [["T1" :stopped] ["T2" :working] ["T3" :working]] shown))
    (is (= [["T1" :stopped nil] ["T2" :working nil] ["T3" :working :stopped]]
           (for [{:keys [section threads]} sections t threads] [(:id t) section (:now t)])))
    (is (= "Can I push?" (:line (second (:threads (second sections))))) "a held row shows current data")
    (is (= 1 fresh) "T4 waits")
    (is (= (model/order now) (model/order (:sections (model/hold (model/order now) now)))) "revealing shows the current list")))

(deftest a-worker-stuck-needing-you-starts-no-other-thread
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-wd"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-wdconv"}))
        repo (jj-repo)
        launches (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :restart-grace-ms 3600000
                         :launch {:wf-start! (fn [_ w] (str "run-" (:id w))) :open! (fn [spec] (swap! launches conj spec) "wC:p1")}})]
    (try
      (call dir {:command :thread! :args {:title "Alt+W"}})
      (start-worker dir "T1" :repo repo :workflow :investigation)
      (dotimes [_ 3] (super/reconcile! c))
      (let [st @(:state c)]
        (is (= :needs-human (get-in st [:workers "W1" :health :classification])))
        (is (= ["T1"] (keys (:threads st))) "it shows under Needs attention and starts nothing else")
        (is (= 1 (count @launches))))
      (finally (super/stop! c)))))

(defn- run-commands
  "Commit each [principal command] in turn on an in-memory store. Returns the
  db, the final state and each result, a refusal as {:error kw}."
  [steps]
  (let [db (store/open nil)]
    (reduce (fn [{:keys [state] :as acc} [principal cmd]]
              (let [r (try (store/commit! db state principal cmd)
                           (catch clojure.lang.ExceptionInfo e {:state state :result {:error (:error (ex-data e))}}))]
                (-> acc (assoc :state (:state r)) (update :results conj (:result r)))))
            {:db db :state (store/replay db) :results []}
            steps)))

(defn- running
  "The controller's step that has Worker W running, as launch does."
  [w]
  [:controller {:id (str "run-" w) :command :worker-running!
                :args {:worker w :conversation (str "super-" w) :wf-run "run" :workspace "/w" :buffer "b" :started-at 0}}])

(defn- start-cmd [id thread & {:as args}]
  [:owner {:id id :command :start-worker! :token-hash (str "h-" id) :requires []
           :policy {:workers 1}
           :args (merge {:thread thread :workflow :change :brief "b" :repo "/r"} args)}])

(deftest a-worker-answered-in-its-chat-is-working-and-its-asks-close
  (let [health (fn [id h] [:controller {:id id :command :health!
                                         :args {:worker "W1" :at 0 :health (merge {:classification :running :process {:pid 7 :start "s"}} h)}}])
        asking [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                (start-cmd "at" "T1") (running "W1")
                [[:worker "W1"] {:id "k1" :command :ask! :args {:kind :question :text "Which?" :stopped true}}]]
        busy (:state (run-commands (conj asking (health "h1" {:busy true :prompted-at 0}))))
        typed (:state (run-commands (conj asking (health "h1" {:busy true :prompted-at (+ (System/currentTimeMillis) 1000)}))))]
    (is (model/waiting? busy (get-in busy [:workers "W1"])) "a prompt older than the ask answers nothing")
    (is (= :working (get-in busy [:workers "W1" :state])) "waiting is read from the ask, not stored")
    (is (= :open (get-in busy [:asks "a1" :state])))
    (is (= :working (model/execution busy "T1")) "a session in a turn shows working")
    (is (= :superseded (get-in typed [:asks "a1" :state])))
    (is (= :working (get-in typed [:workers "W1" :state])))
    (is (not= :stopped (model/section typed (get-in typed [:threads "T1"]))))))

(deftest a-worker-on-an-archived-thread-resumes-when-its-stopped-ask-is-answered
  (let [asking [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                (start-cmd "at" "T1") (running "W1")
                [:owner {:id "ar" :command :archive! :args {:thread "T1"}}]
                [[:worker "W1"] {:id "k1" :command :ask! :args {:kind :question :text "Which?" :options [{:id "y" :label "Y"}] :stopped true}}]]
        version (get-in (run-commands asking) [:state :threads "T1" :asks-version])
        {:keys [state]} (run-commands (conj asking [:owner {:id "r1" :command :reply! :args {:thread "T1" :asks-version version :picks {"a1" "y"}}}]))]
    (is (= :sent (get-in state [:asks "a1" :state])))
    (is (= :working (get-in state [:workers "W1" :state])))
    (is (some? (get-in state [:threads "T1" :resolved-at])) "the thread stays archived")))

(deftest archiving-a-thread-cancels-its-queued-worker-so-it-never-launches
  (let [{:keys [state results]} (run-commands [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                                               [:owner {:id "t2" :command :thread! :args {:title "b"}}]
                                               (start-cmd "s1" "T1")
                                               (start-cmd "s2" "T2")
                                               [:owner {:id "ar" :command :archive! :args {:thread "T2"}}]
                                               [:controller {:id "f1" :command :finish-worker! :args {:worker "W1" :state-after :done}}]
                                               [:controller {:id "p1" :command :promote-worker! :token-hash "h-p" :policy {:workers 2}}]])]
    (is (= :queued (:state (nth results 3))))
    (is (nil? (last results)) "nothing to promote")
    (is (= [:cancelled "thread archived"] ((juxt :state :reason) (get-in state [:workers "W2"]))))))

(deftest a-starting-worker-holds-the-only-slot-so-a-second-one-queues
  (let [{:keys [state results]} (run-commands [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                                               [:owner {:id "t2" :command :thread! :args {:title "b"}}]
                                               (start-cmd "s1" "T1")
                                               (start-cmd "s2" "T2")])]
    (is (= :starting (:state (nth results 2))))
    (is (= [:queued "1 Workers already running"] ((juxt :state :reason) (nth results 3))))
    (is (not-any? #(re-find #"lock|lease" (name %)) (keys state)) "no lock records")))

(deftest a-thread-with-a-starting-worker-takes-no-second-one
  (let [{:keys [results]} (run-commands [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                                         (start-cmd "s1" "T1")
                                         (start-cmd "s2" "T1")])]
    (is (= [:thread-has-worker] (map :error (drop 2 results))))))

(deftest removed-commands-are-unknown
  (let [removed [:attach-worker! :link! :takeover! :handback! :restart-worker! :restart-failed! :worker-restarted!]
        error #(:error (first (:results (run-commands [[:owner {:id "c1" :command % :args {:thread "T1" :worker "W1"}}]]))))]
    (is (= (zipmap removed (repeat :unknown-command)) (zipmap removed (map error removed))))))

(deftest a-stopped-ask-does-not-undo-a-cancel
  (let [{:keys [state results]} (run-commands [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                                               (start-cmd "a1" "T1") (running "W1")
                                               [:owner {:id "c1" :command :cancel! :args {:thread "T1" :reason "stop"}}]
                                               [[:worker "W1"] {:id "k1" :command :ask! :args {:kind :question :text "q?" :stopped true}}]
                                               [:controller {:id "cd" :command :cancel-delivered! :args {:worker "W1"}}]])]
    (is (= :cancelling (:error (nth results 4))))
    (is (= :cancelled (get-in state [:workers "W1" :state])))))

(deftest a-worker-waits-exactly-while-its-stopped-ask-is-open
  (let [base [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
              (start-cmd "s1" "T1") (running "W1")
              [[:worker "W1"] {:id "k1" :command :ask! :args {:kind :question :text "ok?" :stopped true}}]]
        shown (fn [more] (let [state (:state (run-commands (into base more)))]
                           [(get-in state [:workers "W1" :state]) (:state (model/linked state :workers "W1")) (model/execution state "T1")]))]
    (is (= [:working :waiting :waiting] (shown [])) "execution is derived: neither the Worker nor the thread holds a copy")
    (is (not (contains? (get-in (run-commands base) [:state :threads "T1"]) :execution)) "the thread record holds no copy")
    (is (= [:working :working :working] (shown [[:owner {:id "d1" :command :dismiss! :args {:thread "T1"}}]]))
        "a dismissed ask")
    (is (= [:working :working :working] (shown [[[:worker "W1"] {:id "k2" :command :ask! :args {:kind :question :text "FYI" :supersedes ["a1"]}}]]))
        "superseded by an ask that does not stop")
    (is (= [:working :waiting :waiting] (shown [[[:worker "W1"] {:id "k2" :command :ask! :args {:kind :question :text "and?" :stopped true :supersedes ["a1"]}}]]))
        "superseded by one that does")
    (is (= [:cancelling :cancelling :working] (shown [[:owner {:id "c1" :command :cancel! :args {:thread "T1" :reason "stop"}}]]))
        "a cancel wins")
    (is (= [:done :done :done] (shown [[[:worker "W1"] {:id "f1" :command :finish-worker! :args {:state-after :done :followups []}}]])))))

(deftest a-finished-workers-open-asks-are-superseded
  (let [{:keys [state]} (run-commands [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                                       (start-cmd "a1" "T1") (running "W1")
                                               [[:worker "W1"] {:id "k1" :command :ask! :args {:kind :review :text "ok?" :revision "abc" :evidence-sha "none"}}]
                                               [[:worker "W1"] {:id "f1" :command :finish-worker! :args {:state-after :failed :followups []}}]])]
    (is (= :superseded (get-in state [:asks "a1" :state])))
    (is (empty? (filter #(= :open (:state %)) (vals (:asks state)))))))

(deftest a-late-ack-does-not-move-an-answered-reply-back
  (let [{:keys [state]} (run-commands [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                                       (start-cmd "a1" "T1") (running "W1")
                                       [[:worker "W1"] {:id "k1" :command :ask! :args {:kind :question :text "q?" :options [{:id "y" :label "Y"}]}}]
                                       [:owner {:id "r1" :command :reply! :args {:thread "T1" :asks-version 5 :picks {"a1" "y"}}}]
                                       [:controller {:id "s1" :command :outbox-sent! :args {:outbox "o2" :message "m1"}}]
                                       [[:worker "W1"] {:id "n1" :command :answered! :args {:reply "r1"}}]
                                       [:controller {:id "ack" :command :outbox-acked! :args {:outbox "o2"}}]
                                       [:controller {:id "s2" :command :outbox-sent! :args {:outbox "o2" :message "m1"}}]])]
    (is (= :answered (get-in state [:replies "r1" :state])))
    (is (= :answered (get-in state [:asks "a1" :state])))
    (is (= :done (get-in state [:outbox "o2" :state])))))

(deftest controller-commands-refuse-a-missing-or-ended-worker
  (let [{:keys [results]} (run-commands [[:controller {:id "p" :command :worker-prepared! :args {:worker "W9"}}]
                                         [:controller {:id "h" :command :health! :args {:worker "W9" :health {} :at 1}}]
                                         [:controller {:id "h0" :command :health! :args {:at 1}}]])]
    (is (= [:no-such-worker :no-such-worker :no-such-worker] (map :error results)) "health names its Worker")))

(deftest promotion-is-one-commit-so-a-queued-worker-starts-once
  (let [{:keys [state results]} (run-commands [[:owner {:id "t1" :command :thread! :args {:title "a"}}]
                                               [:owner {:id "t2" :command :thread! :args {:title "b"}}]
                                               (start-cmd "s1" "T1")
                                               (start-cmd "s2" "T2")
                                               [:controller {:id "f1" :command :finish-worker! :args {:worker "W1" :state-after :done}}]
                                               [:controller {:id "p1" :command :promote-worker! :token-hash "hp1" :policy {:workers 1}}]
                                               [:controller {:id "p2" :command :promote-worker! :token-hash "hp2" :policy {:workers 1}}]])]
    (is (= "W2" (nth results 5)))
    (is (nil? (nth results 6)) "nothing left to promote")
    (is (= :starting (get-in state [:workers "W2" :state])))
    (is (= [:worker "W2"] (get-in state [:tokens "hp1" :principal])))))

(deftest a-worker-on-an-archived-thread-holds-no-slot
  (let [policy {:workers 1}
        {:keys [results state]}
        (run-commands [[:owner {:id "t1" :command :thread! :args {:title "archived"}}]
                       [:owner {:id "t2" :command :thread! :args {:title "next"}}]
                       [:owner {:id "t3" :command :thread! :args {:title "after"}}]
                       (start-cmd "a1" "T1") (running "W1")
                       [:owner {:id "r1" :command :archive! :args {:thread "T1"}}]
                       [:owner {:id "s2" :command :start-worker! :token-hash "h2" :requires [] :policy policy
                                :args {:thread "T2" :workflow :change :brief "b" :repo "/r"}}]
                       [:owner {:id "s3" :command :start-worker! :token-hash "h3" :requires [] :policy policy
                                :args {:thread "T3" :workflow :change :brief "b" :repo "/r"}}]])]
    (is (= :starting (:state (nth results 6))) "W1 on the archived thread holds no slot")
    (is (= [:queued "1 Workers already running"] ((juxt :state :reason) (nth results 7))) "W2 does hold it")
    (is (= :working (get-in state [:workers "W1" :state])) "archiving leaves the Worker itself alone")))

(deftest a-silent-client-does-not-block-the-controller
  (with-controller
    (fn [_ dir _]
      (with-open [_ (java.net.Socket. "127.0.0.1" (int (parse-long (clojure.string/trim (slurp (str (fs/path dir "port")))))))]
        (is (= {:ok []} (deref (future (call dir {:command :threads})) 3000 :blocked)))))))

(deftest the-owner-token-file-is-never-readable-by-others
  (with-controller
    (fn [_ dir _]
      (is (= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString (fs/posix-file-permissions (fs/path dir "token"))))))))

(deftest voice-takes-a-pick-and-send-in-one-breath
  (with-controller
    (fn [c dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (let [{:keys [token]} (thread-with-ask dir)
                  replies #(mapv :picks (sort-by :seq (vals (:replies @(:state c)))))]
              (pane/select! "T1")
              (is (= {:thread "T1" :draft true :option 2 :sent true} (voice/submit! "Yes, for a week, send." :target :selected)))
              (is (= [{"a1" "week"}] (replies)))
              (call dir {:token token :command :ask! :args {:kind :question :text "Which build?" :recommended "small"
                                                            :options [{:id "big" :label "Big"} {:id "small" :label "Small"}]}})
              (is (= {:thread "T1" :draft true :option 2 :sent true} (voice/submit! "the recommended one, send" :target :selected)))
              (call dir {:token token :command :ask! :args {:kind :question :text "Again?" :options [{:id "y" :label "Yes"} {:id "n" :label "No"}]}})
              (is (= {:thread "T1" :draft true :option 1 :sent true} (voice/submit! "Option 1 and send" :target :selected)))
              (is (= [{"a1" "week"} {"a2" "small"} {"a3" "y"}] (replies)))
              (is (thrown-with-msg? Exception #"Voice cannot approve" (voice/submit! "approve" :target :selected)))
              (is (= "T1" (:thread (voice/submit! "don't approve until CI passes" :target :selected)))
                  "a message that mentions approval is a message, not an approval"))))))))

(deftest a-pick-lands-only-on-the-ask-it-was-checked-against
  (with-controller
    (fn [_ dir _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (let [{:keys [token]} (thread-with-ask dir)
                  draft #(:draft (:ok (call dir {:command :thread :args {:id "T1"}})))]
              (call dir {:token token :command :ask! :args {:kind :action :text "Switch?" :options [{:id "yes" :label "Yes"}]}})
              (pane/pick! "T1" 1 :ask "a1")
              (is (= {"a1" "no"} (:picks (draft))) "an older ask still open takes the pick")
              (pane/send! "T1")
              (is (thrown-with-msg? Exception #"changed" (pane/pick! "T1" 1 :ask "a1")) "a closed one refuses it")
              (is (nil? (draft))))))))))

(deftest a-quick-tap-stops-eko-only-after-it-started
  (let [calls (atom [])
        dir (str (fs/create-temp-dir {:prefix "varv-say"}))]
    (with-redefs [voice/eko! (fn [& args] (Thread/sleep 50) (swap! calls conj (vec args))
                              (if (= "start" (second args)) {:exit 0 :out ""} {:exit 4 :out ""}))]
      (voice/request-stop! "take-1" :dir dir)
      (is (= {:silence true} (deref (future (voice/take! "take-1" :dir dir :poll-ms 5)) 3000 :hung)))
      (is (= [["dictation" "start"] ["dictation" "stop" "--print"]] @calls))
      (is (empty? (fs/list-dir dir)) "the stop request is used up"))))

(defn- fake-host
  "Stand in for the host: record each [op args] host/call! gets and answer
  with OUT, a value, or a fn of op and args."
  [out]
  (let [calls (atom [])]
    {:calls calls
     :call! (fn [op args] (swap! calls conj [op args]) (if (fn? out) (out op args) out))}))

(deftest a-worker-opens-in-the-host-with-its-token-and-run
  (let [{:keys [calls call!]} (fake-host "T1 a")]
    (with-redefs [varv.super.host/call! call!]
      (is (= "T1 a" (super/open! {:workspace "/w" :thread "T1" :title "a" :conversation "super-W1" :token "tok" :wf-run "run-1"})))
      (is (= [[:open {:conversation "super-W1" :dir "/w" :title "T1 a"
                      :env {"VARV_SUPER_TOKEN" "tok" "WF_RUN" "run-1" "VARV_ROLE" "worker"}}]]
             @calls)))))

(deftest the-sweep-passes-ended-conversations-to-the-host
  (let [{:keys [calls call!]} (fake-host [1 0 2 0])]
    (with-redefs [varv.super.host/call! call!]
      (is (= {:shells-ended 1 :timers-swept 0 :mail-timers 2 :buffers-dropped 0} (super/sweep-host! ["super-W12" "super-W404"])))
      (is (= [[:sweep {:ended ["super-W12" "super-W404"]}]] @calls)))))

(deftest a-worker-on-another-model-opens-with-varv-model-set
  (let [{:keys [calls call!]} (fake-host "T1 a")]
    (with-redefs [varv.super.host/call! call!]
      (super/open! {:workspace "/w" :thread "T1" :title "a" :conversation "super-W1" :token "tok" :wf-run "run-1" :model "claude/claude-fable-5-2"})
      (is (= "claude/claude-fable-5-2" (get-in (first @calls) [1 :env "VARV_MODEL"]))))))

(deftest a-fable-worker-launches-and-resumes-on-its-model
  (with-workers {:worker-models ["claude/claude-fable-5-2"]}
    (fn [c dir repo launches]
      (call dir {:command :thread! :args {:title "fable"}})
      (call dir {:command :thread! :args {:title "plain"}})
      (is (= :invalid (:error (start-worker dir "T1" :repo repo :model "claude/claude-fabel-5-2"))) "a typo is refused")
      (start-worker dir "T1" :repo repo :model "claude/claude-fable-5-2")
      (start-worker dir "T2" :repo repo)
      (is (= ["claude/claude-fable-5-2" nil] (map :model @launches)) "only the Worker that asked runs on Fable")
      (is (= {"T1" "claude/claude-fable-5-2" "T2" nil}
             (into {} (for [s (:sections (:ok (call dir {:command :sections}))) t (:threads s)] [(:id t) (:model t)])))
          "varv super list, the Inbox and the web show it")
      (with-redefs [varv.workflow/status (fn [_] {:status :active :phase :implement})]
        (super/reconcile! (assoc c :restart-grace-ms -1))
        (is (= {:ok "W1"} (call dir {:command :resume! :args {:thread "T1"}})))
        (is (= ["super-W1" "claude/claude-fable-5-2"] ((juxt :conversation :model) (last @launches))) "a resume keeps it"))
      (locking (:db c) (is (= (store/replay (:db c)) @(:state c))) "the model survives a restart"))))

(deftest no-host-is-an-error-that-says-so
  (let [e (try (varv.super.host/call! (str (fs/create-temp-dir {:prefix "varv-no-host"})) :open {}) nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :no-host (:error (ex-data e))))
    (is (clojure.string/includes? (ex-message e) "varv host is not running"))))

(deftest a-launch-waits-for-a-down-host-and-fails-on-one-that-refuses
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-em"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-emconv"}))
        repo (jj-repo)
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :policy {:workers 2}
                         :launch {:wf-start! (fn [_ w] (str "run-" (:id w)))}})]
    (try
      ;; with-redefs, not binding: the controller launches on its own thread.
      (with-redefs [varv.super.host/call! (fn [& _] (throw (ex-info "varv host is not running" {:error :no-host})))
                    varv.super.host/up? (constantly false)]
        (call dir {:command :thread! :args {:title "no host"}})
        (is (= :starting (:state (:ok (start-worker dir "T1" :repo repo)))))
        (is (= :starting (get-in @(:state c) [:workers "W1" :state])) "it waits for the host"))
      (with-redefs [varv.super.host/call! (fn [op _] (if (= :open op) (throw (ex-info "varv host: invalid: No such directory: /w" {:error :invalid})) nil))
                    varv.super.host/up? (constantly true)]
        (call dir {:command :thread! :args {:title "refused"}})
        (is (= :invalid (:error (start-worker dir "T2" :repo repo))))
        (is (= :failed (get-in @(:state c) [:workers "W2" :state])))
        (is (clojure.string/includes? (get-in @(:state c) [:workers "W2" :reason]) "No such directory: /w")))
      (finally (super/stop! c)))))

(deftest the-inbox-finds-a-threads-worker-buffer
  (with-workers
    (fn [_ dir repo _]
      (binding [pane/*state-file* (str (fs/path dir "inbox.edn"))]
        (let [original client/call!]
          (with-redefs [client/call! (fn ([r] (original dir r)) ([d r] (original d r)))]
            (call dir {:command :thread! :args {:title "a"}})
            (call dir {:command :thread! :args {:title "b"}})
            (start-worker dir "T1" :repo repo)
            (is (= "wC:p1\n" (with-out-str (pane/-main "buffer" "T1"))))
            (let [data (fs/create-temp-dir {:prefix "varv-super-data"})
                  _ (fs/create-sym-link (fs/path (fs/create-dirs (fs/path data "varv")) "super") dir)
                  r (babashka.process/shell {:out :string :err :string :continue true
                                             :env (assoc (hermetic/env) "XDG_DATA_HOME" (str data) "XDG_STATE_HOME" (str data))}
                                            "snabb" "-e" "(require 'varv.super.pane) (varv.super.pane/-main \"buffer\" \"T2\")")]
              (is (= 1 (:exit r)))
              (is (clojure.string/includes? (:err r) "T2 has no Worker") (:err r)))))))))

(defn- jj-in [dir & args]
  ;; A nil DIR would run jj in the checkout the tests run from.
  (when-not (and dir (fs/starts-with? dir (System/getProperty "java.io.tmpdir")))
    (throw (ex-info (str "jj-in outside the temporary directory: " dir) {})))
  (let [{:keys [exit out err]} (apply babashka.process/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
    (when-not (zero? exit) (throw (ex-info (str "jj " args ": " err) {})))
    (clojure.string/trim out)))

(defn- line-of
  "The descriptions from REV down to the root, skipping empty undescribed commits."
  [repo rev]
  (clojure.string/split-lines
   (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" (str "::" rev " ~ root() ~ (empty() & description(exact:\"\"))")
          "-T" "description.first_line() ++ \"\\n\"")))

(defn- landed [c worker] (get-in @(:state c) [:workers worker :landed]))

(defn- workspaces [repo]
  (set (clojure.string/split-lines (jj-in repo "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\n\""))))

(defn- commit-file [workspace file text message]
  (assert workspace "a Worker without a workspace")
  (spit (str (fs/path workspace file)) text)
  (jj-in workspace "commit" "-m" message))

(deftest finished-workers-land-in-one-line-and-the-users-change-stays-put
  (with-workers
    (fn [c dir repo _]
      (doseq [t ["one" "two" "three"]] (call dir {:command :thread! :args {:title t}}))
      (let [[w1 w2] (map #(:ok (start-worker dir % :repo repo)) ["T1" "T2"])]
        (assert (every? :workspace [w1 w2]) "both Workers started")
        (spit (str (fs/path repo "mine")) "in progress\n")
        (let [users (jj-in repo "log" "--no-graph" "-r" "@" "-T" "commit_id")]
          (commit-file (:workspace w1) "one" "1\n" "one")
          (commit-file (:workspace w2) "two" "2\n" "[T2] two")
          (is (= {:ok "W2"} (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done}})))
          (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})))
          (is (= ["[T1] one" "[T2] two" "start"] (line-of repo (landed c "W1")))
              "the later finish lands on the earlier one, each change prefixed with its thread once")
          (is (= #{"default"} (workspaces repo)) "a done Worker's workspace is forgotten")
          (is (not (fs/exists? (:workspace w1))) "and its directory removed")
          (is (= "[T1] one" (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "heads(all()) ~ default@" "-T" "description.first_line()"))
              "no empty change dangles beside the line")
          (is (= users (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "default@" "-T" "commit_id"))
              "the user's working-copy change is not rewritten")
          (let [w3 (:ok (start-worker dir "T3" :repo repo))]
            (assert (:workspace w3) "the third Worker started")
            (spit (str (fs/path (:workspace w3) "one")) "clash\n")
            (is (= :in-progress (:error (call dir {:command :finish-worker! :args {:worker "W3" :state-after :done}}))))
            (jj-in (:workspace w3) "commit" "-m" "three")
            (let [r (call dir {:command :finish-worker! :args {:worker "W3" :state-after :done}})]
              (is (= 1 (count (:conflicts (:ok r)))) (pr-str r))
              (is (re-find #"Resolve them now in your workspace" (:todo (:ok r))) "it tells the Worker to resolve them"))
            (is (= :working (:state (get-in @(:state c) [:workers "W3"]))) "a conflicted landing leaves the Worker running")
            (is (fs/exists? (:workspace w3)) "and its workspace in place")
            (is (= ["[T3] three" "[T1] one" "[T2] two" "start"] (line-of repo "T3-1@")) "its commits moved, conflicted, onto the tip")
            (spit (str (fs/path (:workspace w3) "one")) "clash\n")
            (jj-in (:workspace w3) "squash")
            (is (= {:ok "W3"} (call dir {:command :finish-worker! :args {:worker "W3" :state-after :done}})) "once resolved it lands")
            (is (= ["[T3] three" "[T1] one" "[T2] two" "start"] (line-of repo (landed c "W3"))))
            (is (= #{"default"} (workspaces repo)))))))))

(deftest a-landing-moves-main-forward-and-lands-on-main-after-the-checkout-moves-there
  ;; T395: a landing on the working copy's line left main behind; the person
  ;; then moved their checkout to main, and the landed change was off main.
  (with-workers
    (fn [c dir repo _]
      (jj-in repo "bookmark" "set" "main" "-r" "@-")
      (doseq [t ["one" "two"]] (call dir {:command :thread! :args {:title t}}))
      (let [main #(jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "main" "-T" "description.first_line()")
            w1 (:ok (start-worker dir "T1" :repo repo))]
        (commit-file (:workspace w1) "one" "1\n" "one")
        (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})))
        (is (= "[T1] one" (main)) "the landing moved main to what it landed")
        (jj-in repo "new" "main")
        (let [w2 (:ok (start-worker dir "T2" :repo repo))]
          (commit-file (:workspace w2) "two" "2\n" "two")
          (is (= {:ok "W2"} (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done}})))
          (is (= ["[T2] two" "[T1] one" "start"] (line-of repo "main")) "the next landing is on main, after the first"))))))

(defn- wip-changes [repo]
  (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "description(regex:\"^(.T[0-9]+. )?wip\")" "-T" "description.first_line() ++ \"\\n\""))

(deftest a-workers-change-is-described-wip-until-it-commits-and-wip-never-lands
  (with-workers
    (fn [c dir repo _]
      (doseq [t ["idle" "busy"]] (call dir {:command :thread! :args {:title t}}))
      (let [[w1 w2] (map #(:ok (start-worker dir % :repo repo)) ["T1" "T2"])]
        (assert (every? :workspace [w1 w2]) "both Workers started")
        (is (= "[T1] wip(W1): idle" (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "T1-1@" "-T" "description.first_line()"))
            "the user's jj log names the Worker and its thread")
        (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})) "an idle Worker finishes")
        (is (nil? (landed c "W1")) "landing nothing")
        (is (= "[T2] wip(W2): busy" (wip-changes repo)) "and its empty wip change is abandoned with its workspace")
        (spit (str (fs/path (:workspace w2) "two")) "2\n")
        (is (= :in-progress (:error (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done}})))
            "edits under the wip description are uncommitted work")
        (jj-in (:workspace w2) "new")
        (is (= :wip (:error (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done}})))
            "a commit still described wip does not land")
        (jj-in (:workspace w2) "describe" "-r" "@-" "-m" "two")
        (is (= {:ok "W2"} (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done}})))
        (is (= ["[T2] two" "start"] (line-of repo (landed c "W2"))))
        (is (= "" (wip-changes repo)) "no wip change is left anywhere")))))

(deftest retiring-unlanded-work-keeps-it-but-not-an-empty-wip-change
  (let [repo (jj-repo)
        dir (str (fs/create-temp-dir {:prefix "varv-super-ws"}))
        idle (workspace/workspace! dir {:repo repo :thread "T1" :id "W1" :title "idle" :generation 1})
        busy (workspace/workspace! dir {:repo repo :thread "T2" :id "W2" :title "busy" :generation 1})]
    (is (nil? (workspace/retire! {:repo repo :workspace idle :keep? true})) "an empty wip change is no work to keep")
    (spit (str (fs/path busy "x")) "x\n")
    (is (= "super/T2-1" (workspace/retire! {:repo repo :workspace busy :keep? true})))
    (is (= "[T2] wip(W2): busy" (wip-changes repo)) "the kept work stays, under its bookmark, still marked wip")))

(defn- parent-of-default [repo]
  (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "default@-" "-T" "change_id"))

(deftest a-landing-moves-the-users-empty-working-copy-and-leaves-one-with-changes
  (with-workers
    (fn [c dir repo _]
      (doseq [t ["one" "two"]] (call dir {:command :thread! :args {:title t}}))
      (let [w1 (:ok (start-worker dir "T1" :repo repo))]
        (commit-file (:workspace w1) "one" "1\n" "one")
        (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})))
        (is (= (landed c "W1") (parent-of-default repo)) "an empty working copy moves onto the new tip")
        (is (= "1\n" (slurp (str (fs/path repo "one")))) "and the checkout has the new work")
        (let [w2 (:ok (start-worker dir "T2" :repo repo))]
          (commit-file (:workspace w2) "two" "2\n" "two")
          (spit (str (fs/path repo "mine")) "in progress\n")
          (is (= {:ok "W2"} (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done}})))
          (is (= (landed c "W1") (parent-of-default repo)) "a working copy with changes stays")
          (is (= "in progress\n" (slurp (str (fs/path repo "mine")))) "with its edit")
          (is (not (fs/exists? (fs/path repo "two"))))
          (is (re-find #"^W2 landed \w{8}\. Your working copy has changes, so it was left where it is\. To take it: jj rebase -r @ -d \w{8} in "
                       (get-in @(:state c) [:threads "T2" :summary]))
              "the thread says so and how to take the work"))))))

(deftest a-user-who-opts-in-has-a-working-copy-with-changes-moved
  (with-workers {:move-working-copy :always}
    (fn [c dir repo _]
      (call dir {:command :thread! :args {:title "one"}})
      (let [w1 (:ok (start-worker dir "T1" :repo repo))]
        (commit-file (:workspace w1) "one" "1\n" "one")
        (spit (str (fs/path repo "mine")) "in progress\n")
        (is (= {:ok "W1"} (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})))
        (is (= (landed c "W1") (parent-of-default repo)))
        (is (= ["1\n" "in progress\n"] (map #(slurp (str (fs/path repo %))) ["one" "mine"])))))))

(deftest advance-moves-nothing-it-cannot-judge
  (let [repo (jj-repo)
        ws (str (fs/create-temp-dir {:prefix "varv-super-adv"}) "/w")]
    (jj-in repo "workspace" "add" "--name" "w" "-r" "@-" ws)
    (commit-file ws "x" "x\n" "x")
    (let [tip (jj-in ws "log" "--no-graph" "-r" "@-" "-T" "commit_id")
          before (jj-in repo "log" "--no-graph" "-r" "default@" "-T" "commit_id")]
      (is (= :skipped (workspace/advance! {:repo ws :tip tip})) "a repo dir that is not the default workspace")
      (is (= :failed (:kept (workspace/advance! {:repo repo :tip "nosuchrev"}))))
      (is (= before (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "default@" "-T" "commit_id")))
      (is (= :moved (workspace/advance! {:repo repo :tip tip})))
      (is (= :current (workspace/advance! {:repo repo :tip tip})) "a repeat is a no-op")
      (jj-in repo "commit" "-m" "mine")
      (is (= :current (workspace/advance! {:repo repo :tip tip})) "a working copy above the tip stays above it")
      (is (= "mine" (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "default@-" "-T" "description.first_line()")))
      (jj-in repo "edit" tip)
      (jj-in ws "new" tip)
      (commit-file ws "y" "y\n" "y")
      (let [tip2 (jj-in ws "log" "--no-graph" "-r" "@-" "-T" "commit_id")
            r (workspace/advance! {:repo repo :tip tip2 :move :always})]
        (is (= {:kept :editing :at tip} r) "an edited ancestor of the tip is reported as such")
        (is (re-find #"on top of \w{8}, the commit your working copy edits \(jj edit\), so it stays there\. To work on the tip: jj new \w{8} in "
                     (workspace/kept-milestone {:worker "W9" :repo repo :tip tip2} r)))))))

(deftest an-unclear-tip-is-refused-until-the-worker-names-one
  (with-workers
    (fn [c dir repo _]
      (doseq [t ["one" "two"]] (call dir {:command :thread! :args {:title t}}))
      (let [[w1 w2] (map #(:ok (start-worker dir % :repo repo)) ["T1" "T2"])]
        (assert (every? :workspace [w1 w2]) "both Workers started")
        (commit-file (:workspace w1) "one" "1\n" "one")
        (commit-file (:workspace w2) "two" "2\n" "two")
        (spit (str (fs/path repo "yours")) "y\n")
        (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})
        (jj-in repo "commit" "-m" "yours")
        (let [r (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done}})]
          (is (= :unclear-tip (:error r)))
          (is (re-find #"2 heads.*one|2 heads.*yours" (:message r)) (:message r)))
        (is (= {:ok "W2"} (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done :onto (landed c "W1")}})))
        (is (= ["[T2] two" "[T1] one" "start"] (line-of repo (landed c "W2"))))))))

(deftest inbox-views-reload-on-a-change-but-not-on-a-health-pass-that-found-nothing-new
  (with-controller
    (fn [c dir _]
      (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
            pokes (atom 0)
            settled #(let [n @pokes] (Thread/sleep 200) (= n @pokes))]
        (future (while true (with-open [_ (.accept server)] (swap! pokes inc))))
        (try
          (client/register-view! dir (.getLocalPort server))
          (let [{:keys [token]} (thread-with-ask dir)]
            ;; the first pass finds its session gone, the second confirms it
            (dotimes [_ 2] (super/reconcile! c))
            (is (wait-for settled))
            (let [before @pokes]
              (super/reconcile! c)
              (is (wait-for settled))
              (is (= before @pokes) "a health pass that saw the same health pokes no view")
              (call dir {:token token :command :note! :args {:text "looking at kanata"}})
              (is (wait-for #(< before @pokes)) "a Worker's note pokes the views")))
          (finally (.close server)))))))

(deftest failed-work-stays-until-its-thread-is-archived-then-is-kept-under-a-bookmark
  (with-workers
    (fn [c dir repo _]
      (call dir {:command :thread! :args {:title "one"}})
      (let [w (:ok (start-worker dir "T1" :repo repo))]
        (assert (:workspace w) "the Worker started")
        (commit-file (:workspace w) "one" "1\n" "half done")
        (spit (str (fs/path (:workspace w) "two")) "uncommitted\n")
        (call dir {:command :finish-worker! :args {:worker "W1" :state-after :failed :reason "stuck"}})
        (is (= #{"default" "T1-1"} (workspaces repo)) "a failed Worker's workspace stays for inspection")
        (is (fs/exists? (:workspace w)))
        (call dir {:command :archive! :args {:thread "T1"}})
        (is (= #{"default"} (workspaces repo)) "archiving the thread forgets it")
        (is (not (fs/exists? (:workspace w))) "and deletes its directory")
        (is (= ["half done" "start"] (line-of repo "super/T1-1")) "its work is kept under a bookmark")
        (is (= "uncommitted" (jj-in repo "--ignore-working-copy" "file" "show" "-r" "super/T1-1" "two"))
            "including what it had not committed")))))

(deftest retire-is-idempotent-and-survives-a-forgotten-workspace-or-a-missing-repo
  (let [repo (jj-repo)
        ws (str (fs/path (fs/create-temp-dir) "T9-1"))]
    (jj-in repo "workspace" "add" "--name" "T9-1" "-r" "@-" ws)
    (is (nil? (workspace/retire! {:repo repo :workspace ws})))
    (is (= #{"default"} (workspaces repo)))
    (fs/create-dirs ws)
    (is (nil? (workspace/retire! {:repo repo :workspace ws :keep? true})) "a forgotten workspace's directory still goes")
    (is (not (fs/exists? ws)))
    (is (nil? (workspace/retire! {:repo repo :workspace ws})) "a second retire is a no-op")
    (fs/create-dirs ws)
    (is (nil? (workspace/retire! {:repo (str repo "-gone") :workspace ws})) "a missing repo is skipped")
    (is (not (fs/exists? ws)))))

(deftest sweep-lists-orphaned-workspaces-and-retires-them-only-when-confirmed
  (with-workers
    (fn [c dir repo _]
      (doseq [t ["one" "two"]] (call dir {:command :thread! :args {:title t}}))
      (let [[w1 w2] (map #(:ok (start-worker dir % :repo repo)) ["T1" "T2"])
            stray (str (fs/path dir "workspaces" "T7-1"))]
        (assert (every? :workspace [w1 w2]) "both Workers started")
        (jj-in repo "workspace" "add" "--name" "T7-1" "-r" "@-" stray)
        (call dir {:command :finish-worker! :args {:worker "W2" :state-after :failed :reason "x"}})
        (is (= [{:workspace stray :worker nil :state nil :repo repo}]
               (:ok (call dir {:command :sweep! :args {}})))
            "a running Worker and a failed one on an open thread are not orphans; a directory nothing owns is")
        (is (fs/exists? stray) "a dry run deletes nothing")
        (is (= [{:workspace stray :worker nil :state nil :repo repo :bookmark nil}]
               (:ok (call dir {:command :sweep! :args {:confirm true}}))))
        (is (= #{"default" "T1-1" "T2-1"} (workspaces repo)))
        (is (not (fs/exists? stray)))))))

(deftest a-workers-session-leaves-its-workspace-before-the-workspace-goes
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-r"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-rconv"}))
        repo (jj-repo)
        released (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :policy {:workers 2}
                         :launch {:wf-start! (fn [_ w] (str "run-" (:id w))) :open! (fn [_] "buf")
                                  :release! (fn [spec] (swap! released conj (assoc spec :workspaces (set (map (comp str fs/file-name) (fs/list-dir (fs/path dir "workspaces"))))))
                                              "buf")}})]
    (try
      (doseq [t ["done" "failed"]] (call dir {:command :thread! :args {:title t}}))
      (let [[w1 w2] (map #(:ok (start-worker dir % :repo repo)) ["T1" "T2"])]
        (assert (every? :workspace [w1 w2]) "both Workers started")
        (commit-file (:workspace w1) "one" "1\n" "one")
        (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})
        (is (= [{:conversation "super-W1" :dir repo :workspaces #{"T1-1" "T2-1"}}] @released)
            "a done Worker's session moves to the repo while its workspace still exists")
        (is (not (fs/exists? (:workspace w1))))
        (call dir {:command :finish-worker! :args {:worker "W2" :state-after :failed :reason "x"}})
        (is (= 1 (count @released)) "a failed Worker's workspace stays, and so does its session")
        (call dir {:command :archive! :args {:thread "T2"}})
        (is (= {:conversation "super-W2" :dir repo :workspaces #{"T2-1"}} (last @released))
            "archiving moves it out before the workspace goes")
        (is (not (fs/exists? (:workspace w2)))))
      (finally (super/stop! c)))))

(deftest release-asks-the-host-to-move-the-session
  (let [{:keys [calls call!]} (fake-host "T1 a")]
    (with-redefs [varv.super.host/call! call!]
      (is (= "T1 a" (super/release! {:conversation "super-W1" :dir "/repo"})))
      (is (= [[:release {:conversation "super-W1" :dir "/repo"}]] @calls)))))

(deftest a-controller-on-a-stub-launch-leaves-the-machines-sessions-alone
  ;; T265: tern_e2e's controller swept the live session host on its health
  ;; pass (refused only by a Worker's guard) and listed the machine's sessions.
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-stub-io"}))
        c (super/start! {:dir dir :conversations (str (fs/create-temp-dir {:prefix "varv-super-stub-conv"})) :scan-ms 10
                         :launch (stub-launch dir (str (fs/create-temp-dir {:prefix "varv-super-stub-ws"})))})]
    (swap! controllers assoc dir c)
    (is (nil? (:sweep! (:sessions c))) "no host sweep")
    (is (= [] ((:live (:sessions c)))) "none of the machine's sessions are its own")
    (is (map? (super/observe-machine! c)) "its health pass still reports")))

(defn- apply-cmd
  "[state error events] after PRINCIPAL's CMD on STATE; a refusal leaves STATE."
  [state principal cmd]
  (try (let [{:keys [events result]} (model/decide state principal cmd)]
         [(reduce model/fold state (map-indexed #(assoc %2 :seq (+ 1000 %1) :at "t") events)) nil events result])
       (catch clojure.lang.ExceptionInfo e [state (:error (ex-data e)) nil])))

(defn- router-world
  "A Router, thread T1 with Worker W1 at work, and o1, a message from emacs to the Router."
  []
  (reduce (fn [st [p cmd]] (first (apply-cmd st p cmd)))
          model/empty-state
          [[:controller {:command :register-router! :args {:conversation "router"} :token-hash "r"}]
           [:owner {:command :thread! :args {:title "a"}}]
           [:owner {:id "m1" :command :say! :args {:text "restart it" :origin :emacs}}]
           [:owner {:command :start-worker! :token-hash "h1" :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}}]
           [:controller {:command :worker-running! :args {:worker "W1" :conversation "super-W1" :wf-run "run1" :workspace "/ws/T1-1"}}]]))

(deftest a-router-command-logs-the-persons-message-it-names
  (let [steer #(apply-cmd (router-world) :router {:command :steer! :args (merge {:thread "T1" :text "go on"} %)})
        logged #(select-keys (:data (first (nth % 2))) [:for :origin])]
    (is (= {:for "o1" :origin :emacs} (logged (steer {:for "o1"}))))
    (is (= [nil {}] [(second (steer {})) (logged (steer {}))]) "naming no message is allowed and logs none")
    (is (= :invalid (second (steer {:for "o404"}))) "a message the controller never recorded for the Router")))

(deftest starting-on-a-thread-whose-worker-session-ended-replaces-it-and-the-log-names-it
  (let [st (first (apply-cmd (router-world) :controller {:command :health! :args {:worker "W1" :health {:classification :session-ended :process {} :jobs []}}}))
        replace #(apply-cmd st :router {:command :start-worker! :token-hash "h2"
                                        :args (merge {:thread "T1" :workflow :change :brief "resume" :repo "/r"} %)})
        [st' err events] (replace {:for "o1"})]
    (is (= [nil [:worker-finished :worker-started :token-issued]] [err (mapv :kind events)]))
    (is (= {:for "o1" :origin :emacs} (select-keys (:data (first events)) [:for :origin])))
    (is (= [:failed "Replaced by W2 as o1 asked"] ((juxt :state :reason) (get-in st' [:workers "W1"]))))
    (is (= ["T1" :starting 2 :emacs] ((juxt :thread :state :generation :origin) (get-in st' [:workers "W2"])))
        "the new Worker is the thread's next generation, so its workspace is new")
    (let [alive (first (apply-cmd st :controller {:command :health! :args {:worker "W1" :health {:classification :needs-human :process {:pid 7 :start "9"}}}}))]
      (is (= :thread-has-worker (second (apply-cmd alive :router {:command :start-worker! :token-hash "h2"
                                                                  :args {:thread "T1" :for "o1" :workflow :change :brief "r" :repo "/r"}})))
          "a Worker whose session still runs is cancelled, not replaced"))))

(deftest a-new-workers-brief-and-a-steer-carry-the-thread-facts-from-state
  (let [steps (fn [st steps] (reduce (fn [st [p cmd]] (let [[st' err] (apply-cmd st p cmd)] (is (nil? err) (pr-str cmd)) st')) st steps))
        st (steps model/empty-state
                  [[:owner {:command :thread! :args {:title "a"}}]
                   [:owner {:command :start-worker! :token-hash "h1" :args {:thread "T1" :workflow :change :brief "first" :repo "/r"}}]
                   (running "W1")])
        first-brief (some #(when (str/includes? (:text %) "[T1 brief for W1]") (:text %)) (vals (:outbox st)))
        started (steps st [[[:worker "W1"] {:command :note! :args {:thread "T1" :text "panel built, tests green"}}]
                           [:controller {:command :finish-worker! :args {:worker "W1" :state-after :done :landed "lmulqvuqzyxwvuts"}}]
                           [:owner {:command :start-worker! :token-hash "h2" :args {:thread "T1" :workflow :change :brief "second" :repo "/r"}}]])
        st (steps started [(running "W2")])
        facts "Thread facts from the controller, not retyped: the last Worker was W1, done, landed change lmulqvuqzyxwvuts. Its last note: panel built, tests green"
        brief (some #(when (str/includes? (:text %) "[T1 brief for W2]") (:text %)) (vals (:outbox st)))]
    (is (not (str/includes? first-brief "Thread facts")) "a thread's first Worker has no earlier facts")
    (let [[st'] (apply-cmd (update-in started [:workers "W1"] dissoc :last-note) :controller (second (running "W2")))]
      (is (str/includes? (some #(when (str/includes? (:text %) "[T1 brief for W2]") (:text %)) (vals (:outbox st'))) facts)
          "a Worker that finished before notes were kept, as in an old snapshot, still has its note from the thread's finish line"))
    (is (str/includes? brief (str "second\n\n" facts)) "the brief carries W1's id, landed change and last note after the Router's text")
    (let [[st' err] (apply-cmd st :router {:command :steer! :args {:thread "T1" :text "also do X"}})]
      (is (nil? err))
      (is (some #{(str "[Steering] also do X\n\n" facts)} (map :text (vals (:outbox st')))) "a steer carries them too"))))

(deftest starting-on-an-archived-thread-reopens-it
  (let [st (reduce (fn [st [p cmd]] (first (apply-cmd st p cmd)))
                   model/empty-state
                   [[:owner {:command :thread! :args {:title "a"}}]
                    [:owner {:command :start-worker! :token-hash "h1" :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}}]
                    [:owner {:command :cancel! :args {:thread "T1" :reason "later"}}]
                    [:controller {:command :cancel-delivered! :args {:worker "W1"}}]
                    [:owner {:command :archive! :args {:thread "T1"}}]])
        [st' err events] (apply-cmd st :owner {:command :start-worker! :token-hash "h2" :args {:thread "T1" :workflow :change :brief "again" :repo "/r"}})]
    (is (some? (get-in st [:threads "T1" :resolved-at])))
    (is (= [nil [:thread-reopened :worker-started :token-issued]] [err (mapv :kind events)]))
    (is (nil? (get-in st' [:threads "T1" :resolved-at])))
    (is (= :starting (get-in st' [:workers "W2" :state])))))

(deftest super-threads-omits-archived-by-default-and-supports-all-and-limit
  (let [st (reduce (fn [st [p cmd]] (first (apply-cmd st p cmd)))
                   model/empty-state
                   [[:owner {:command :thread! :args {:title "archived-1"}}]
                    [:owner {:command :archive! :args {:thread "T1"}}]
                    [:owner {:command :thread! :args {:title "active-2"}}]
                    [:owner {:command :thread! :args {:title "active-3"}}]])
        sent (atom [])
        v (varv.super.verbs/bind (fn [cmd args] (swap! sent conj [cmd args]) (model/threads-view st args))
                                 varv.super.verbs/router)
        super-threads (get v 'super-threads)]
    (is (= ["T1" "T2" "T3"] (mapv :id (model/threads-view st))))
    (is (= ["T2" "T3"] (mapv :id (super-threads))))
    (is (= ["T1" "T2" "T3"] (mapv :id (super-threads {:all true}))))
    (is (= ["T2" "T3"] (mapv :id (super-threads {:all true :limit 2}))))
    (is (= ["T3"] (mapv :id (super-threads {:limit 1}))))))

(deftest worker-opening-brief-includes-phase-1-workflow-brief
  (let [st (reduce (fn [st [p cmd]] (first (apply-cmd st p cmd)))
                   model/empty-state
                   [[:owner {:command :thread! :args {:title "t"}}]
                    [:owner {:command :start-worker! :token-hash "h1" :args {:thread "T1" :workflow :change :brief "do x" :repo "/r"}}]
                    [:controller {:command :worker-running! :args {:worker "W1" :conversation "super-W1" :wf-run "r1"
                                                                   :workspace "/ws" :buffer "b" :started-at 1
                                                                   :wf-brief "phase shape\nbrief: Name the data shape\n<principle name=\"model-the-domain\">"}}]])
        brief (some :text (vals (:outbox st)))]
    (is (str/includes? brief "phase shape"))
    (is (str/includes? brief "<principle name=\"model-the-domain\">"))))

(deftest answering-a-worker-whose-session-ended-resumes-it-first
  (let [asked (fn [args] (-> (router-world)
                             (apply-cmd [:worker "W1"] {:command :ask! :args (merge {:thread "T1" :text "ok?" :options [{:id "y" :label "Yes"}]} args)})
                             first
                             (apply-cmd :controller {:command :health! :args {:worker "W1" :health {:classification :session-ended :process {} :jobs []}}})
                             first))
        answer (fn [st cmd]
                 (let [[st' err events] (apply-cmd st :owner (assoc cmd :id "r1" :token-hash "h2"))]
                   [err (mapv :kind events) (model/session-ended? (get-in st' [:workers "W1"]))
                    (count (filter #(= "super-W1" (:conversation %)) (vals (:outbox st'))))
                    (count (filter #(= "super-W1" (:conversation %)) (vals (:outbox st))))]))
        st (asked {:kind :question})
        review (asked {:kind :review :revision "c1" :evidence-sha "e1"})]
    (is (= [nil [:worker-resumed :token-issued :reply-sent] false]
           (take 3 (answer st {:command :reply! :args {:thread "T1" :asks-version (get-in st [:threads "T1" :asks-version]) :picks {"a1" "y"}}})))
        "a reply resumes the Worker, which then reads it")
    (let [[_ _ _ after before] (answer st {:command :reply! :args {:thread "T1" :asks-version (get-in st [:threads "T1" :asks-version]) :picks {"a1" "y"}}})]
      (is (= (+ 2 before) after) "the recovery message and the reply each get their own outbox row"))
    (is (= [nil [:worker-resumed :token-issued :reply-sent] false]
           (take 3 (answer review {:command :approve! :args {:thread "T1" :ask "a1" :revision "c1" :evidence-sha "e1" :current-sha "e1"}})))
        "an approval resumes it too")))

(deftest steering-a-worker-whose-session-ended-resumes-it-first
  (let [st (first (apply-cmd (router-world) :controller {:command :health! :args {:worker "W1" :health {:classification :session-ended :process {} :jobs []}}}))
        [st' err events result] (apply-cmd st :router {:command :steer! :token-hash "h2" :args {:thread "T1" :text "go on" :for "o1"}})]
    (is (= [nil [:worker-resumed :token-issued :worker-steered]] [err (mapv :kind events)]))
    (is (= {:worker "W1" :resumed true} result))
    (is (not (model/session-ended? (get-in st' [:workers "W1"]))))
    (is (= ["[Steering] go on"] (keep #(when (str/starts-with? (:text %) "[Steering]") (:text %)) (vals (:outbox st')))))
    (is (= :no-such-thread (second (apply-cmd model/empty-state :owner {:command :steer! :args {:thread "T9" :text "x"}})))
        "a thread that does not exist")))

(defn- job-files!
  "A job ID under ROOT that never wrote an exit, its pid long gone, with the boot id BOOT when given."
  [root id boot]
  (let [base (str (fs/path root "jobs" id))]
    (fs/create-dirs (fs/path root "jobs"))
    (spit (str base ".cmd") "sleep 1000")
    (spit (str base ".pid") "999999")
    (spit (str base ".start") "1")
    (when boot (spit (str base ".boot") boot))
    base))

(deftest a-job-from-before-the-last-boot-is-rebooted-not-lost
  (let [root (str (fs/create-temp-dir {:prefix "varv-super-boot"}))
        boot {:id "this-boot" :at-ms (- (System/currentTimeMillis) 60000)}
        state #(into {} (map (juxt :id :state)) (process/jobs root boot))]
    (job-files! root "other-boot" "an-earlier-boot")
    (job-files! root "this-boot" "this-boot")
    (job-files! root "no-boot-id" nil)
    (is (= {"other-boot" :rebooted "this-boot" :lost "no-boot-id" :lost} (state)))
    (fs/set-last-modified-time (fs/path root "jobs" "no-boot-id.cmd") (fs/millis->file-time (- (:at-ms boot) 1000)))
    (is (= :rebooted (get (state) "no-boot-id")) "a job from before .boot was written, launched before the boot")))

(deftest a-worker-whose-jobs-died-in-a-reboot-is-told-when-resumed
  (with-workers
    (fn [c dir repo launches]
      (call dir {:command :thread! :args {:title "recover me"}})
      (start-worker dir "T1" :repo repo)
      (let [c (assoc c :restart-grace-ms -1)
            root (#'super/conversation-root c "super-W1")
            base (job-files! root "build" nil)]
        (with-redefs [varv.workflow/status (fn [_] {:status :active :phase :implement})]
          (super/reconcile! c)
          (is (= [1 :needs-human] [(count @launches) (get-in @(:state c) [:workers "W1" :health :classification])])
              "a job that may still run elsewhere needs you")
          (spit (str base ".boot") "an-earlier-boot")
          (super/reconcile! c)
          (is (= [1 :session-ended] [(count @launches) (get-in @(:state c) [:workers "W1" :health :classification])])
              "nothing restarts it behind the person's back")
          (is (= "W1" (:ok (call dir {:command :resume! :args {:thread "T1"}}))))
          (is (some #(re-find #"jobs build died unfinished" (str (:text %))) (vals (:outbox @(:state c)))))
          (locking (:db c) (is (= (store/replay (:db c)) @(:state c)))))))))

(deftest this-boots-time-is-read-so-an-old-job-without-a-boot-id-is-rebooted
  (let [root (str (fs/create-temp-dir {:prefix "varv-super-boot"}))]
    (job-files! root "ancient" nil)
    (fs/set-last-modified-time (fs/path root "jobs" "ancient.cmd") (fs/millis->file-time 1000))
    (is (= [:rebooted] (mapv :state (process/jobs root))))))

(deftest the-routers-sandbox-cancels-a-worker-under-your-message-and-logs-it
  (with-controller
    (fn [c dir _]
      (thread-with-ask dir)
      (let [router (:token (:ok (call dir {:command :register-router! :args {:conversation "router"}})))
            _ (call dir {:command :say! :args {:text "stop W1, it is stuck" :origin :emacs}})
            for (some (fn [[id o]] (when (= "router" (:conversation o)) id)) (:outbox @(:state c)))]
        (with-redefs [varv.sysenv/getenv (let [getenv varv.sysenv/getenv] (fn [k] (if (= "VARV_SUPER_TOKEN" k) router (getenv k))))
                      client/call! (let [call! client/call!] (fn [req] (call! dir req)))]
          (is (= "W1" (sandbox/eval-in (sandbox/context sandbox/bindings) (format "(super-cancel! \"T1\" \"stuck\" :for %s)" (pr-str for))))))
        (is (= [{:id "W1" :reason "stuck" :for for :origin :emacs}]
               (mapv #(select-keys (:data %) [:id :reason :for :origin]) (filter #(= :cancel-requested (:kind %)) (store/events (:db c))))))
        (is (#{:cancelling :cancelled} (get-in @(:state c) [:workers "W1" :state])))
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(defn- refuse-or-nil [refused code] (or (refused code) ""))

(deftest the-routers-call-shapes-reach-a-live-worker
  (with-controller
    (fn [c dir _]
      (thread-with-ask dir)
      (let [router (:token (:ok (call dir {:command :register-router! :args {:conversation "router"}})))
            _ (call dir {:command :say! :args {:text "tell W1 to hurry" :origin :emacs}})
            for (some (fn [[id o]] (when (= "router" (:conversation o)) id)) (:outbox @(:state c)))
            ctx (sandbox/context sandbox/bindings)
            run #(sandbox/eval-in ctx %)
            refused #(try (run %) nil (catch Exception e (ex-message e)))
            wire #(client/call! {:token router :command %1 :args %2})]
        (call dir {:command :thread! :args {:title "second"}})
        (call dir {:command :start-worker! :args {:thread "T2" :workflow :investigation :brief "look" :repo (str (fs/home))}})
        (with-redefs [varv.sysenv/getenv (let [getenv varv.sysenv/getenv] (fn [k] (if (= "VARV_SUPER_TOKEN" k) router (getenv k))))
                      client/call! (let [call! client/call!] (fn [req] (call! dir req)))]
          (testing "steer by thread id, by Worker id, and in the pre-T104 wire shape"
            (is (= {:worker "W1"} (run (format "(super-steer! \"T1\" \"a\" :for %s)" (pr-str for)))))
            (is (= {:worker "W1"} (run (format "(super-steer! \"W1\" \"b\" {:for %s})" (pr-str for)))))
            (is (= {:worker "W1"} (:ok (wire :steer! {:worker "W1" :text "c" :for for}))))
            (is (= [for for for] (mapv (comp :for :data) (filter #(= :worker-steered (:kind %)) (store/events (:db c)))))
                "{:for} names the person's message each time")
            (is (re-find #"no thread or Worker \"T9\"" (refuse-or-nil refused "(super-steer! \"T9\" \"x\")"))))
          (testing "start with :replaces names only the thread's Worker"
            (is (re-find #"W9 is not T1's Worker" (refuse-or-nil refused (format "(super-start! \"T1\" \"b\" :for %s :replaces \"W9\")" (pr-str for)))))
            (is (re-find #"thread-has-worker" (refuse-or-nil refused (format "(super-start! \"T1\" \"b\" :for %s :replaces \"W1\")" (pr-str for))))
                "a live Worker is cancelled, not replaced"))
          (testing "cancel by Worker id"
            (is (= "W1" (run (format "(super-cancel! \"W1\" \"stuck\" :for %s)" (pr-str for)))))
            (is (#{:cancelling :cancelled} (get-in @(:state c) [:workers "W1" :state]))))
          (testing "start with :replaces replaces a Worker whose session ended"
            (#'super/run! c :controller {:command :health! :args {:worker "W2" :health {:classification :session-ended :process {} :jobs []}}})
            (is (= "W3" (:id (run (format "(super-start! \"T2\" \"again\" :for %s :replaces \"W2\")" (pr-str for))))))
            (is (= :failed (get-in @(:state c) [:workers "W2" :state])))))
        (locking (:db c) (is (= (store/replay (:db c)) @(:state c))))))))

(deftest the-routers-sandbox-continues-a-thread-with-only-a-brief
  (with-workers
    (fn [c dir repo _]
      (call dir {:command :thread! :args {:title "t"}})
      (start-worker dir "T1" :repo repo :check "make x" :bench "make b")
      (call dir {:command :finish-worker! :args {:worker "W1" :state-after :failed :reason "stuck"}})
      (let [router (:token (:ok (call dir {:command :register-router! :args {:conversation "router"}})))
            _ (call dir {:command :say! :args {:text "T1: try again" :origin :emacs}})
            for (some (fn [[id o]] (when (= "router" (:conversation o)) id)) (:outbox @(:state c)))
            ctx (sandbox/context sandbox/bindings)
            refused #(try (sandbox/eval-in ctx %) nil (catch Exception e (ex-message e)))]
        (with-redefs [varv.sysenv/getenv (let [getenv varv.sysenv/getenv] (fn [k] (if (= "VARV_SUPER_TOKEN" k) router (getenv k))))
                      client/call! (let [call! client/call!] (fn [req] (call! dir req)))]
          (is (= "W2" (:id (sandbox/eval-in ctx (format "(super-start! \"T1\" \"try again\" :for %s)" (pr-str for))))))
          (is (= [:change repo "make x" "make b" 2] ((juxt :workflow :repo :check :bench :generation) (get-in @(:state c) [:workers "W2"])))
              "what the start leaves out comes from the thread's last Worker")
          (is (re-find #"has no option :forr" (refuse-or-nil refused "(super-steer! \"T1\" \"x\" :forr \"o1\")")))
          (is (re-find #"resolve symbol: super-start-worker!" (refuse-or-nil refused "(super-start-worker! {:thread \"T1\" :brief \"b\"})"))
              "the old spec shape is gone"))))))

(deftest a-thread-rows-status-is-decided-once-by-the-controller
  (is (= [:on-you :on-you :stuck :stuck :working :working :archived :done :quiet]
         (map #(apply model/status %) [[:stopped :working] [:new :waiting] [:needs-attention :none] [:quiet :failed]
                                       [:new :working] [:working :queued] [:archived :none] [:quiet :done] [:quiet :none]]))))

(deftest a-worker-model-is-checked-against-the-policy-and-a-replacement-keeps-it
  (let [fable "claude/claude-fable-5-2"
        start (fn [st args] (apply-cmd st :owner {:command :start-worker! :token-hash (str (random-uuid))
                                                  :policy {:workers 3 :worker-models [fable]}
                                                  :args (merge {:thread "T1" :workflow :change :brief "b" :repo "/r"} args)}))
        st0 (first (apply-cmd model/empty-state :owner {:command :thread! :args {:title "a"}}))
        [st err] (start st0 {:model fable})]
    (is (nil? err))
    (is (= fable (get-in st [:workers "W1" :model])))
    (is (not (contains? (get-in (first (start st0 {})) [:workers "W1"]) :model)) "no :model is the default")
    (is (= :invalid (second (start st0 {:model "claude/claude-fabel-5-2"}))))
    (is (re-find #"unknown model .*claude-fabel.*allowed: claude/claude-fable-5-2"
                 (try (model/decide st0 :owner {:command :start-worker! :token-hash "h" :policy {:worker-models [fable]}
                                                :args {:thread "T1" :workflow :change :brief "b" :repo "/r" :model "claude/claude-fabel-5-2"}})
                      "" (catch clojure.lang.ExceptionInfo e (ex-message e)))))
    (let [ended (first (apply-cmd (first (apply-cmd st :controller (second (running "W1")))) :controller {:command :health! :args {:worker "W1" :health {:classification :session-ended :process {} :jobs []}}}))]
      (is (= fable (get-in (first (start ended {:replaces "W1"})) [:workers "W2" :model])) ":replaces carries it over")
      (is (nil? (get-in (first (start ended {})) [:workers "W2" :model])) "a new Worker without :replaces gets the default"))))

(deftest a-worker-vents-a-harness-problem-into-a-log-the-router-reads
  (with-controller
    (fn [c dir _]
      (call dir {:command :thread! :args {:title "slow screenshots"}})
      (let [token (run-worker dir "T1")
            before (count (:ok (call dir {:command :events :args {:after 0}})))]
        (is (= :invalid (:error (call dir {:token token :command :vent! :args {:text "  "}}))))
        (is (= {:id "v1" :from "W1" :thread "T1" :text "the heavy slot held my screenshot for 20 minutes"}
               (dissoc (:ok (call dir {:token token :command :vent! :args {:text "the heavy slot held my screenshot for 20 minutes"}})) :at)))
        (call dir {:command :vent! :args {:text "from the owner"}})
        (is (= ["the heavy slot held my screenshot for 20 minutes" "from the owner"]
               (mapv :text (:ok (call dir {:command :vents :args {}})))))
        (is (= ["from the owner"] (mapv :text (:ok (call dir {:token token :command :vents :args {:limit 1}})))) "a Worker reads it too")
        (is (= before (count (:ok (call dir {:command :events :args {:after 0}})))) "it writes no event, so an older controller still folds the log")
        (is (fs/exists? (super/vents-file c)))))))


(deftest follow-ups-over-the-socket-from-a-workers-finish-to-the-worker-that-takes-them
  ;; T495: a Worker's finish names its follow-ups or is refused; they wait in
  ;; Needs you; accepting one starts a Worker on a new thread linked to it.
  (with-controller
    (fn [c dir _]
      (call dir {:command :thread! :args {:title "Bombadil in CI"}})
      (let [token (run-worker dir "T1")
            refused (call dir {:token token :command :finish-worker! :args {:state-after :done}})]
        (is (= :invalid (:error refused)))
        (is (str/includes? (:message refused) ":followups") "the refusal says how to finish")
        (is (= :working (get-in @(:state c) [:workers "W1" :state])) "a refused finish leaves the Worker running")
        (is (= "f1" (:ok (call dir {:token token :command :file-followup!
                                     :args {:title "Fuzz the segel socket" :why "no fuzzer covers it" :brief "add one" :severity "medium"}}))))
        (varv.workflow/abandon! (get-in @(:state c) [:workers "W1" :wf-run]) "its gates are not under test")
        (is (= "W1" (:ok (call dir {:token token :command :finish-worker!
                                     :args {:state-after :done :followups [{:title "Tern flake after macro replay" :why "1 in 20 runs"
                                                                            :brief "make it deterministic" :severity :high :evidence "/tmp/flake.log"}]}}))))
        (let [{:keys [badge needs-you sections]} (:ok (call dir {:command :sections}))]
          (is (= 2 badge))
          (is (= ["f2" "f1"] (map :id needs-you)) "most severe first")
          (is (= :followups (:section (first sections)))))
        (is (= :unauthorized (:error (call dir {:token token :command :file-followup! :args {:title "late" :why "w" :brief "b" :severity :low}})))
            "a finished Worker's token files nothing")
        (is (= ["T1"] (map :id (:ok (call dir {:command :threads})))) "nothing yet")
        (let [rt (:token (:ok (call dir {:command :register-router! :args {:conversation "router"}})))]
          (dotimes [_ 2]
            (is (= :invalid (:error (call dir {:token rt :command :accept-followups! :args {:ids ["f2"]}})))
                "the Router accepts only for a message it was sent (:for)"))
          (is (= ["T1"] (map :id (:ok (call dir {:command :threads})))) "a refused Router accept, retried, makes no thread"))
        (call dir {:command :thread! :args {:title "no Worker yet"}})
        (call dir {:command :file-followup! :args {:thread "T2" :title "t" :why "w" :brief "b" :severity :low}})
        (is (= :invalid (:error (call dir {:command :accept-followups! :args {:ids ["f3"] :workflow :investigation}})))
            "no repo known for a thread with no Worker")
        (is (= ["T1" "T2"] (map :id (:ok (call dir {:command :threads})))) "and that refusal makes no thread either")
        (call dir {:command :triage-followups! :args {:ids ["f3"] :to :dismissed :reason "probe"}})
        (let [resp (call dir {:command :accept-followups! :args {:ids ["f2"] :brief "Please look at this first"}})
              _ (is (:ok resp) (pr-str resp))
              r (:ok resp)
              t2 (:ok (call dir {:command :thread :args {:id (:thread r)}}))]
          (is (= "T3" (:thread r)))
          (is (= "T1" (:parent t2)))
          (is (= "Tern flake after macro replay" (:title t2)))
          (is (str/starts-with? (:brief (last (:workers t2))) "Please look at this first"))
          (is (str/includes? (:brief (last (:workers t2))) "Evidence: /tmp/flake.log"))
          (is (= {:thread "T3" :worker (:id r)} (get-in @(:state c) [:followups "f2" :into])))
          (is (= :investigation (:workflow (last (:workers t2)))) "no check known: the source's workflow, not a change that cannot run"))
        (is (= :invalid (:error (call dir {:command :accept-followups! :args {:ids ["f1"] :workflow :change}}))))
        (is (= ["T1" "T2" "T3"] (map :id (:ok (call dir {:command :threads})))) "a refused accept makes no thread")
        (is (= :already-triaged (:error (call dir {:command :triage-followups! :args {:ids ["f2"] :to :dismissed :reason "x"}}))))
        (is (= ["f1"] (:ok (call dir {:command :triage-followups! :args {:ids ["f1"] :to :deferred :after "T3"}}))))
        (is (empty? (:needs-you (:ok (call dir {:command :sections})))) "deferred, nothing waits")
        (is (= ["f1"] (map :id (:ok (call dir {:command :followups :args {:state :deferred}})))))))))

(deftest followups-cap-dedup-backlog-optional-dismiss-and-quick-workflow
  (let [repo (str (fs/create-temp-dir {:prefix "varv-fu-repo"}))
        pol {:workers 5 :worker-models ["claude/claude-sonnet-5-5"] :quick-model "claude/claude-sonnet-5-5"
             :projects {"p" {:repo repo :check "true"}}}
        dir (str (fs/create-temp-dir {:prefix "varv-fu-cap"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-fu-cap-conv"}))
        ws (str (fs/create-temp-dir {:prefix "varv-fu-cap-ws"}))
        opened (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :policy pol
                         :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                                  :open! (fn [spec] (swap! opened conj spec) (str "buf-" (:conversation spec)))
                                  :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)
                                  :wf-status (constantly :done)}})]
    (try
        (call dir {:command :thread! :args {:title "Big change"}})
        (call dir {:command :start-worker! :args {:thread "T1" :workflow :change :brief "b" :repo repo :check "true"}})
        (is (wait-for #(seq @opened)))
        (let [token (:token (first @opened))]
          (is (= "f1" (:ok (call dir {:token token :command :file-followup!
                                      :args {:title "Fix nit A" :why "w" :brief "b" :severity :low}}))))
          ;; Duplicate title (case/whitespace-insensitive) is refused.
          (is (= :duplicate (:error (call dir {:token token :command :file-followup!
                                               :args {:title "  fix  nit a " :why "w" :brief "b" :severity :medium}}))))
          (is (= "f2" (:ok (call dir {:token token :command :file-followup!
                                      :args {:title "Fix bug B" :why "w" :brief "b" :severity :medium}}))))
          ;; Finishing with 2 more would exceed cap of 3 (2 + 2 = 4).
          (is (= :invalid (:error (call dir {:token token :command :finish-worker!
                                             :args {:state-after :done
                                                    :followups [{:title "C" :why "w" :brief "b" :severity :high}
                                                                {:title "D" :why "w" :brief "b" :severity :low}]}}))))
          ;; Finishing with 1 more reaches 3 and succeeds.
          (is (= "W1" (:ok (call dir {:token token :command :finish-worker!
                                      :args {:state-after :done
                                             :followups [{:title "Fix crash C" :why "w" :brief "b" :severity :high}]}}))))
          ;; Low-severity f1 sits in :backlog, NOT :needs-you or :badge.
          (let [{:keys [badge needs-you backlog]} (:ok (call dir {:command :sections}))]
            (is (= 2 badge) "only :high and :medium count in badge")
            (is (= ["f3" "f2"] (map :id needs-you)))
            (is (= ["f1"] (map :id backlog))))
          ;; Archiving T1 does not surface :low f1 once f2/f3 are triaged.
          ;; Accepting :medium f2 defaults to :quick workflow when :check is present.
          (let [resp (call dir {:command :accept-followups! :args {:ids ["f2"]}})
                _ (is (:ok resp) (pr-str resp))
                r (:ok resp)
                w2 (get-in @(:state c) [:workers (:id r)])]
            (is (= :quick (:workflow w2)))
            (is (nil? (:model w2))))
          ;; Accepting :high f3 defaults to :change workflow.
          (let [resp (call dir {:command :accept-followups! :args {:ids ["f3"]}})
                _ (is (:ok resp) (pr-str resp))
                r (:ok resp)
                w3 (get-in @(:state c) [:workers (:id r)])]
            (is (= :change (:workflow w3))))
          ;; Accepting :low f1 defaults to :quick AND policy's :quick-model.
          (let [resp (call dir {:command :accept-followups! :args {:ids ["f1"]}})
                _ (is (:ok resp) (pr-str resp))
                r (:ok resp)
                w4 (get-in @(:state c) [:workers (:id r)])]
            (is (= :quick (:workflow w4)))
            (is (= "claude/claude-sonnet-5-5" (:model w4))))
          ;; Dismiss without :reason succeeds (1-click dismiss).
          (call dir {:command :file-followup! :args {:thread "T1" :title "Optional nit" :why "w" :brief "b" :severity :low}})
          (is (= ["f4"] (:ok (call dir {:command :triage-followups! :args {:ids ["f4"] :to :dismissed}}))))
          (is (= :dismissed (get-in @(:state c) [:followups "f4" :state]))))
      (finally (super/stop! c)))))

(deftest a-workers-done-waits-for-its-wf-run
  ;; f58: a Worker's super-done! landed while its wf run was still active, so
  ;; checks and review were advisory. It is refused until the run is done or
  ;; abandoned; the person may override with a reason.
  (with-controller
    (fn [c dir _]
      (call dir {:command :thread! :args {:title "a"}})
      (call dir {:command :thread! :args {:title "b"}})
      (let [token (run-worker dir "T1")
            run (get-in @(:state c) [:workers "W1" :wf-run])
            done! #(call dir {:token token :command :finish-worker! :args (merge {:state-after :done :followups []} %)})]
        (is (= :active (:status (varv.workflow/status run))))
        (let [r (done! {})]
          (is (= :wf-unfinished (:error r)) "refused while the run is active")
          (is (str/includes? (str (:message r)) run) "naming the run"))
        (is (= :working (get-in @(:state c) [:workers "W1" :state])) "the Worker runs on")
        (is (= :forbidden (:error (done! {:override "mine"}))) "a Worker cannot override its own gate")
        (varv.workflow/abandon! run "the person said so")
        (is (= {:ok "W1"} (done! {})) "an abandoned run lands")
        (let [token2 (run-worker dir "T2")]
          (is (= :wf-unfinished (:error (call dir {:token token2 :command :finish-worker! :args {:state-after :done :followups []}}))))
          (is (= {:ok "W2"} (call dir {:command :finish-worker! :args {:worker "W2" :state-after :done :override "checked by hand"}}))
              "the person overrides with a reason"))))))

(deftest split-sections-and-thread-events-fast-path
  ;; Split views fetch :sections {:final :none} without reading transcripts off
  ;; disk, keep :final-from so a detail placeholder shows while fetching the
  ;; selected thread, and fetch :thread {:id T :events true} in one call.
  (with-controller
    (fn [_ dir conversations]
      (call dir {:command :thread! :args {:title "Fast inbox"}})
      (let [token (run-worker dir "T1")
            transcript (str (fs/path conversations "super-W1" "messages.jsonl"))
            row (fn [args] (first (mapcat :threads (:sections (:ok (call dir {:command :sections :args args}))))))]
        (spit transcript (str (cheshire.core/generate-string {:role "assistant" :content "Detailed report."}) "\n"))
        (testing "working thread has no :final-from under :final :none"
          (is (nil? (:final-from (row {:final :none})))))
        (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done :override "test"}})
        (testing "finished thread under :final :none carries :final-from without :final or :final-preview"
          (let [r (row {:final :none})]
            (is (= "W1" (:final-from r)))
            (is (nil? (:final r)))
            (is (nil? (:final-preview r)))))
        (testing "pane/org-thread renders :final :loading as a Last message placeholder"
          (let [r (assoc (row {:final :none}) :final :loading)
                txt (pane/org-thread :new r)]
            (is (str/includes? txt "** Last message from W1\n   …"))))
        (testing ":thread with :events true returns both :final and :events in one call"
          (let [t (:ok (call dir {:command :thread :args {:id "T1" :events true}}))]
            (is (= "Detailed report." (:final t)))
            (is (= "W1" (:final-from t)))
            (is (seq (:events t)))
            (is (some #(= :worker-finished (:kind %)) (:events t)))))))))

(deftest internal-outbox-and-job-events-do-not-push-inbox-reloads
  ;; Outbox delivery ticks and job-exit bookkeeping do not change what Inbox
  ;; views show, so they must not fire notify-views! pushes.
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-push"}))
        convs (str (fs/create-temp-dir {:prefix "varv-super-push-conv"}))
        ws (str (fs/create-temp-dir {:prefix "varv-super-push-ws"}))
        pushes (atom 0)
        c (super/start! {:dir dir :conversations convs :scan-ms 60000
                         :notify-views! (fn [_] (swap! pushes inc))
                         :launch (stub-launch dir ws)})]
    (try
      (call dir {:command :thread! :args {:title "Quiet pushes"}})
      (let [before @pushes]
        (is (pos? before) "creating a thread notifies views")
        (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "go" :repo (str (fs/home))}})
        (call dir {:command :promote-worker! :args {:worker "W1"}})
        (call dir {:command :worker-running! :args {:worker "W1" :conversation "c1" :buffer "b1"}})
        (let [after-run @pushes
              o1 (first (keys (:outbox @(:state c))))]
          (is (> after-run before))
          (when o1
            (call dir {:command :outbox-sent! :args {:outbox o1 :message "m1"}})
            (call dir {:command :outbox-acked! :args {:outbox o1}}))
          (call dir {:command :job-exited! :args {:worker "W1" :job "j1" :exit 0 :log "/tmp/j1.log"}})
          (is (= after-run @pushes) "outbox and job-exited events must not push Inbox reloads")
          (call dir {:command :milestone! :args {:thread "T1" :text "Real progress"}})
          (is (> @pushes after-run) "a milestone still pushes a reload")))
      (finally (super/stop! c) (swap! opened dissoc dir)))))
