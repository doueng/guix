(ns varv.super-test
  "Real process, socket, SQLite, filesystem, and jj boundary smoke tests for varv.super.
  State-machine rules live in super_property_test.clj, *_mbt_test.clj, and
  deterministic controller restart/outbox/pause/deadline/resume scenarios live in sim_test.clj."
  (:require [varv.hermetic :as hermetic :refer [wait-for]]
            [babashka.fs :as fs]
            [babashka.process]
            [cheshire.core]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]
            [varv.sqlite :as sq]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.super.model :as model]
            [varv.super.pane :as pane]
            [varv.super.process :as process]
            [varv.super.sandbox :as sandbox]
            [varv.super.store :as store]
            [varv.super.workspace :as workspace]))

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

;;; ---- SQLite transaction & schema-evolution boundaries ----

(deftest a-command-that-fails-after-its-events-leaves-no-row
  ;; Real SQLite TEMP TRIGGER aborts the 2nd event insert inside store/commit!
  ;; (:start-worker! writes :worker-started then :token-issued), proving rollback.
  (let [db (store/open nil)]
    (try
      (let [st (:state (store/commit! db (store/replay db) :owner
                                      {:id "t1" :command :thread! :args {:title "x"}}))]
        (sq/execute! db "create temp trigger fail_third before insert on events when new.seq = 3 begin select raise(abort, 'injected'); end")
        (is (thrown? Exception
                     (store/commit! db st :owner
                                    {:id "s1" :command :start-worker! :token-hash "h1" :requires []
                                     :policy {:workers 2}
                                     :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}})))
        (is (= 1 (count (store/events db))) "partial event was rolled back")
        (is (= st (store/replay db)))
        (sq/execute! db "drop trigger fail_third")
        (is (= "W1" (:id (:result (store/commit! db st :owner
                                                 {:id "s1" :command :start-worker! :token-hash "h1" :requires []
                                                  :policy {:workers 2}
                                                  :args {:thread "T1" :workflow :change :brief "b" :repo "/r"}}))))
            "the command id is free again, so a retry runs"))
      (finally (store/close! db)))))

(deftest a-retired-event-kind-folds-to-nothing-and-an-unknown-one-throws
  (let [state (model/fold model/empty-state {:seq 1 :at "t" :kind :thread-created :thread "T1" :data {:id "T1" :title "x"}})]
    (is (= state (model/fold state {:seq 2 :at "t" :kind :message-routed :thread nil :data {:outbox "o1"}})))
    (is (= :unknown-event (:error (ex-data (try (model/fold state {:seq 3 :at "t" :kind :no-such-kind :data {}})
                                                (catch Exception e e))))))))

;;; ---- Real concurrency, socket, lock, HTTP, and filesystem boundaries ----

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

(deftest a-silent-client-does-not-block-the-controller
  (with-controller
    (fn [_ dir _]
      (with-open [_ (java.net.Socket. "127.0.0.1" (int (parse-long (clojure.string/trim (slurp (str (fs/path dir "port")))))))]
        (is (= {:ok []} (deref (future (call dir {:command :threads})) 3000 :blocked)))))))

(deftest the-owner-token-file-is-never-readable-by-others
  (with-controller
    (fn [_ dir _]
      (is (= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString (fs/posix-file-permissions (fs/path dir "token"))))))))

(deftest the-router-sandbox-never-falls-back-to-the-owner-token
  (is (= [:unauthorized "varv super: no Router token"]
         (try (sandbox/eval-in (sandbox/context sandbox/bindings) "(super-threads)")
              (catch clojure.lang.ExceptionInfo e [(:error (ex-data e)) (ex-message e)])))))

(deftest no-host-is-an-error-that-says-so
  (let [e (try (varv.super.host/call! (str (fs/create-temp-dir {:prefix "varv-no-host"})) :open {}) nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :no-host (:error (ex-data e))))
    (is (clojure.string/includes? (ex-message e) "varv host is not running"))))

(deftest a-controller-on-a-stub-launch-leaves-the-machines-sessions-alone
  ;; T265: tern_e2e's controller swept the live session host on its health
  ;; pass (refused only by a Worker's guard) and listed the machine's sessions.
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-stub-io"}))
        c (super/start! {:dir dir :conversations (str (fs/create-temp-dir {:prefix "varv-super-stub-conv"})) :scan-ms 10
                         :launch (stub-launch dir (str (fs/create-temp-dir {:prefix "varv-super-stub-ws"})))})]
    (try
      (is (nil? (:sweep! (:sessions c))) "no host sweep")
      (is (= [] ((:live (:sessions c)))) "none of the machine's sessions are its own")
      (is (map? (super/observe-machine! c)) "its health pass still reports")
      (finally (super/stop! c) (swap! opened dissoc dir)))))

(deftest the-split-view-lists-a-line-per-thread-and-the-selected-threads-progress
  ;; Wire format contract (#+thread: / #+progress: tab-delimited lines parsed by Tern/Emacs).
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

;;; ---- Real detached process, /proc identity, SIGKILL, and loopback nREPL boundaries ----

(deftest a-sleeping-controller-hears-of-a-job-exit-from-the-job
  ;; scan-ms and health-ms longer than the test: only the job's poke can make it look.
  ;; Runs varv.tools/job in a real subprocess with XDG_DATA_HOME + VARV_PORT_FILE (no mocks).
  (let [root (fs/create-temp-dir {:prefix "varv-super-poke"})
        xdg (str (fs/path root "xdg"))
        dir (str (fs/path xdg "varv" "super"))
        conversations (str (fs/path root "conversations"))
        c (super/start! {:dir dir :conversations conversations :scan-ms 600000 :health-ms 600000
                         :launch (stub-launch dir (str (fs/path root "workspaces")))})
        port-file (str (fs/path conversations "super-W1" "repl.port"))]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "poke"}})
      (run-worker dir "T1")
      (is (= :working (get-in @(:state c) [:workers "W1" :state])) "a commit delivers the brief at once")
      (fs/create-dirs (fs/parent port-file))
      (spit port-file "0")
      (let [{:keys [exit err]} (babashka.process/shell
                                {:dir hermetic/varv-dir :out :string :err :string :continue true
                                 :env (assoc (hermetic/env) "XDG_DATA_HOME" xdg "VARV_PORT_FILE" port-file)}
                                "snabb" "-cp" "src" "-e" "(require 'varv.tools) (varv.tools/job \"exit 3\")")]
        (is (zero? exit) err))
      (is (wait-for #(some (fn [o] (re-find #"Job \S+ exited with status 3" (:text o))) (vals (:outbox @(:state c)))))
          "the job's exit reaches its Worker without waiting for a scan")
      (finally (super/stop! c) (swap! controllers dissoc dir) (swap! opened dissoc dir) (fs/delete-tree root)))))

(defn- mailed-exits
  "Run STEPS, a vector of :sh, :sh-timeout and :job, with varv.tools in a real
  Worker's REPL process while its controller looks at the jobs every 10 ms. Step
  I's command exits with status 10 + I. An :sh-timeout's sh gives up on the
  command, which then ends. Returns {:child exit, :mailed the sorted statuses
  mailed to the Worker} once a last job's exit is mailed."
  [steps]
  (let [root (fs/create-temp-dir {:prefix "varv-super-mail"})
        xdg (str (fs/path root "xdg"))
        dir (str (fs/path xdg "varv" "super"))
        conversations (str (fs/path root "conversations"))
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :launch (stub-launch dir (str (fs/path root "workspaces")))})
        port-file (str (fs/path conversations "super-W1" "repl.port"))
        go (str (fs/path root "go"))
        mailed (fn [] (sort (keep #(some->> (:text %) (re-find #"Job \S+ exited with status (\d+)") second parse-long)
                                  (vals (:outbox @(:state c))))))
        last-exit (+ 10 (count steps))
        form (fn [i step]
               (let [end (str "exit " (+ 10 i))]
                 (case step
                   :sh `(varv.tools/sh ~end)
                   :sh-timeout `(do (reset! varv.tools/eval-deadline (+ (System/currentTimeMillis) varv.tools/deadline-margin-ms 200))
                                    (assert (:timeout (varv.tools/sh ~(str "until [ -e '" go i "' ]; do sleep 0.02; done; " end))))
                                    (reset! varv.tools/eval-deadline nil)
                                    (spit ~(str go i) ""))
                   :job `(varv.tools/job ~end))))]
    (swap! controllers assoc dir c)
    (try
      (call dir {:command :thread! :args {:title "mail"}})
      (run-worker dir "T1")
      (fs/create-dirs (fs/parent port-file))
      (spit port-file "0")
      (let [{:keys [exit err]} (babashka.process/shell
                                {:dir hermetic/varv-dir :out :string :err :string :continue true
                                 :env (assoc (hermetic/env) "XDG_DATA_HOME" xdg "VARV_PORT_FILE" port-file)}
                                "snabb" "-cp" "src" "-e"
                                (str/join " " (cons "(require 'varv.tools)" (map pr-str (map-indexed form (conj steps :job))))))
            due (inc (count (remove #{:sh} steps)))]
        (some true? (repeatedly 5 (fn [] (wait-for #(and (some #{last-exit} (mailed)) (<= due (count (mailed))))))))
        {:child (if (zero? exit) 0 err) :mailed (mailed)})
      (finally (super/stop! c) (swap! controllers dissoc dir) (swap! opened dissoc dir) (fs/delete-tree root)))))

(deftest ^:prop property-only-a-job-the-worker-no-longer-waits-for-mails-its-exit
  (props/check "job exit mail" 3
               (prop/for-all [steps (gen/let [more (gen/vector (gen/elements [:sh :sh-timeout :job]) 0 4)]
                                      (gen/shuffle (into [:sh :sh :sh :sh-timeout :job] more)))]
                 (= {:child 0 :mailed (concat (keep-indexed #(when-not (= :sh %2) (+ 10 %1)) steps) [(+ 10 (count steps))])}
                    (mailed-exits steps)))
               :explain mailed-exits
               :fast 1))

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
        (swap! opened dissoc dir) (swap! controllers dissoc dir)
        (fs/delete-tree root)))))

(deftest read-job-tail-strips-embedded-nul-bytes
  (let [f (str (fs/create-temp-file {:prefix "varv-job-tail-" :suffix ".log"}))]
    (try
      (spit f "ok   before\n\u0000\u0000\u0000ok   after\n")
      (is (= "ok   before\nok   after" (#'super/read-job-tail f 8 2800)))
      (finally (fs/delete-if-exists f)))))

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

(deftest sigkill-controller-rediscovers-a-running-job-without-relaunch
  (let [root (fs/create-temp-dir {:prefix "super-sigkill"})
        dir (str (fs/path root "controller"))
        conversations (str (fs/path root "conversations"))
        opts {:dir dir :conversations conversations :scan-ms 10}
        proc (babashka.process/process
              {:out :string :err :string :env (hermetic/env)}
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

(deftest this-boots-time-is-read-so-an-old-job-without-a-boot-id-is-rebooted
  (let [root (str (fs/create-temp-dir {:prefix "varv-super-boot"}))]
    (job-files! root "ancient" nil)
    (fs/set-last-modified-time (fs/path root "jobs" "ancient.cmd") (fs/millis->file-time 1000))
    (is (= [:rebooted] (mapv :state (process/jobs root))))))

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

;;; ---- Real jj workspace, landing, advance, retire, and process-reaping boundaries ----

(deftest a-worker-on-a-missing-repository-starts-a-new-project
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-new"}))
        repo (str (fs/path dir "projects" "game"))
        path (workspace/workspace! dir {:repo repo :thread "T1" :generation 1})]
    (is (fs/exists? (fs/path repo ".jj")))
    (is (fs/exists? (fs/path path ".jj")))))

(deftest workspace-seeds-zig-cache-and-deps-isolated-from-source-repo
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-seed"}))
        repo (str (fs/path dir "repo"))
        dep-target (str (fs/create-dirs (fs/path dir "dep-virke")))]
    (fs/create-dirs repo)
    (spit (str (fs/path repo ".gitignore")) ".zig-cache/\ndeps/\n")
    (spit (str (fs/path repo "README")) "hi\n")
    (doseq [args [["git" "init"] ["commit" "-m" "init"]]]
      (let [{:keys [exit err]} (apply babashka.process/shell {:dir repo :out :string :err :string :continue true} "jj" args)]
        (when-not (zero? exit) (throw (ex-info (str "jj " args ": " err) {})))))
    (fs/create-dirs (fs/path repo ".zig-cache" "o"))
    (spit (str (fs/path repo ".zig-cache" "o" "artifact")) "warm")
    (fs/create-dirs (fs/path repo "deps"))
    (fs/create-sym-link (fs/path repo "deps" "virke") dep-target)
    (let [ws (workspace/workspace! dir {:repo repo :thread "T1" :id "W1" :title "t" :generation 1})]
      (is (= "warm" (slurp (str (fs/path ws ".zig-cache" "o" "artifact")))))
      (is (fs/sym-link? (fs/path ws "deps" "virke")))
      (is (= dep-target (str (fs/read-link (fs/path ws "deps" "virke")))))
      (spit (str (fs/path ws ".zig-cache" "o" "artifact")) "mutated")
      (is (= "warm" (slurp (str (fs/path repo ".zig-cache" "o" "artifact"))))
          "writes in the workspace cache must not mutate the source checkout's cache"))))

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
  its dir, the repo and the atom of launches. POLICY, or what it returns for
  the repo, adds to the policy."
  ([f] (with-workers {} f))
  ([policy f]
   (let [dir (str (fs/create-temp-dir {:prefix "varv-super-w"}))
         conversations (str (fs/create-temp-dir {:prefix "varv-super-wconv"}))
         repo (jj-repo)
         launches (atom [])
         c (super/start! {:dir dir :conversations conversations :scan-ms 10
                          :policy (merge {:workers 2} (if (fn? policy) (policy repo) policy))
                          :launch {:wf-start! (fn [_ w] (str "run-" (:id w)))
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

(deftest retired-standalone-repo-migrates-followups-and-refuses-explicit
  (let [root (str (fs/create-temp-dir {:prefix "varv-super-mono"}))
        monorepo (str (fs/create-dirs (fs/path root "guix")))
        legacy (str (fs/create-dirs (fs/path root "projects" "segel")))
        dir (str (fs/create-temp-dir {:prefix "varv-super-m"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-mconv"}))
        ws (str (fs/create-temp-dir {:prefix "varv-super-mws"}))
        opened (atom [])
        launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                :open! (fn [spec] (swap! opened conj spec) (str "buf-" (:conversation spec)))
                :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)
                :wf-status (constantly :done)}
        c1 (super/start! {:dir dir :conversations conversations :scan-ms 10
                          :policy {:workers 4 :projects {"segel" {:repo legacy :check "./check.sh --fast"}}}
                          :launch launch})]
    (try
      ;; Pre-migration Worker runs in legacy ~/projects/segel and files a follow-up.
      (call dir {:command :thread! :args {:title "pre-migration"}})
      (call dir {:command :start-worker! :args {:thread "T1" :workflow :change :brief "b" :project "segel"}})
      (is (wait-for #(seq @opened)))
      (let [token (:token (first @opened))]
        (is (= "f1" (:ok (call dir {:token token :command :file-followup!
                                    :args {:title "Post-migration follow-up" :why "w" :brief "b" :severity :medium}}))))
        (let [fin (call dir {:token token :command :finish-worker! :args {:state-after :done :followups []}})]
          (is (= "W1" (:ok fin)) (pr-str fin))))
      (finally (super/stop! c1)))
    ;; After monorepo migration, policy points "segel" at monorepo + subdir "projects/segel",
    ;; while the old legacy checkout still exists on disk.
    (let [c2 (super/start! {:dir dir :conversations conversations :scan-ms 10
                            :policy {:workers 4
                                     :projects {"segel" {:repo monorepo :subdir "projects/segel"
                                                         :check "desktop/bin/bazel-runner test --config=fast //projects/segel/..."}}}
                            :launch launch})]
      (try
        (is (= monorepo (get-in (:ok (call dir {:command :projects})) ["segel" :repo]))
            "projects lists the monorepo, not the retired standalone checkout")
        (call dir {:command :thread! :args {:title "explicit-legacy"}})
        (is (= :retired-repo
               (:error (call dir {:command :start-worker!
                                  :args {:thread "T2" :workflow :change :brief "b" :repo legacy :check "true"}})))
            "explicitly targeting a retired standalone checkout is refused")
        ;; Accepting a follow-up from the pre-migration thread automatically migrates to the monorepo.
        (let [resp (call dir {:command :accept-followups! :args {:ids ["f1"]}})
              _ (is (:ok resp) (pr-str resp))
              w2 (get-in @(:state c2) [:workers (:id (:ok resp))])]
          (is (= [monorepo "desktop/bin/bazel-runner test --config=fast //projects/segel/..."]
                 ((juxt :repo :check) w2))))
        ;; Continuing the pre-migration thread also migrates to the monorepo.
        (let [resp (call dir {:command :start-worker! :args {:thread "T1" :workflow :quick :brief "continue"}})
              _ (is (:ok resp) (pr-str resp))
              w3 (get-in @(:state c2) [:workers (:id (:ok resp))])]
          (is (= [monorepo "desktop/bin/bazel-runner test --config=fast //projects/segel/..."]
                 ((juxt :repo :check) w3))))
        (finally (super/stop! c2))))))

(deftest investigation-workflow-defaults-to-quick-model
  (with-workers {:workers 4 :quick-model "claude/claude-sonnet-5-5"
                 :worker-models ["claude/claude-sonnet-5-5" "claude/claude-fable-5-2"]}
    (fn [c dir repo _]
      (dotimes [_ 4] (call dir {:command :thread! :args {:title "m"}}))
      (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "b" :repo repo}})
      (call dir {:command :start-worker! :args {:thread "T2" :workflow :change :brief "b" :repo repo :check "true"}})
      (call dir {:command :start-worker! :args {:thread "T3" :workflow :quick :brief "b" :repo repo :check "true"}})
      (call dir {:command :start-worker! :args {:thread "T4" :workflow :investigation :brief "b" :repo repo :model "claude/claude-fable-5-2"}})
      (is (= "claude/claude-sonnet-5-5" (get-in @(:state c) [:workers "W1" :model])))
      (is (nil? (get-in @(:state c) [:workers "W2" :model])))
      (is (= "claude/claude-sonnet-5-5" (get-in @(:state c) [:workers "W3" :model])))
      (is (= "claude/claude-fable-5-2" (get-in @(:state c) [:workers "W4" :model]))))))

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
               (set (map #(first (clojure.string/split % #"[: ]")) (clojure.string/split-lines (:out (babashka.process/shell {:dir repo :out :string} "jj" "workspace" "list")))))))
        (is (= ["T1 first" "T2 second"] (map #(str (:thread %) " " (:title %)) @launches)))
        (is (every? #(re-matches #"[0-9a-f]{48}" (:token %)) @launches) "each buffer gets its Worker's token")
        (is (= "super-W1" (:conversation (first @launches))))
        (is (fs/exists? (fs/path (:conversations c) "super-W1")))
        (let [t (:ok (call dir {:command :thread :args {:id "T1"}}))]
          (is (= "W1" (:worker t)))
          (is (= :working (:execution t))))))))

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
          (is (= :stale (:error (approve {}))) "edited evidence invalidates the review")
          (let [a2 (:ok (ask! {:revision "c068de12" :supersedes [a1]}))
                sha2 (:evidence-sha (get-in @(:state c) [:asks a2]))]
            (is (= :stale (:error (approve {}))) "a superseded review cannot be approved")
            (let [r (:ok (call dir {:command :approve! :args {:thread "T1" :ask a2 :revision "c068de12" :evidence-sha sha2}}))]
              (is (= :sent (get-in @(:state c) [:asks a2 :state])))
              (is (clojure.string/includes? (:text (get-in @(:state c) [:outbox (get-in @(:state c) [:replies r :outbox])]))
                                            (str "Approved " a2 " at revision c068de12 (evidence " (subs sha2 0 8) ")")))))))
      (finally (super/stop! c)))))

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

(defn- wip-changes [repo]
  (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "description(regex:\"^(.T[0-9]+. )?wip\")" "-T" "description.first_line() ++ \"\\n\""))

(defn- parent-of-default [repo]
  (jj-in repo "log" "--no-graph" "--ignore-working-copy" "-r" "default@-" "-T" "change_id"))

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
              (is (some? (:todo (:ok r))) "it returns resolution instructions"))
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
          (is (str/includes? (get-in @(:state c) [:threads "T2" :summary]) "jj rebase -r @ -d")
              "the thread tells how to take the work"))))))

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
        (is (str/includes? (workspace/kept-milestone {:worker "W9" :repo repo :tip tip2} r) "jj new"))))))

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

;;; ---- Socket boundaries: vents, follow-ups, wf-run gate, and transcript fast-path ----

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
        (is (= :duplicate (:error (call dir {:token token :command :file-followup!
                                             :args {:title "  fix  nit a " :why "w" :brief "b" :severity :medium}}))))
        (is (= "f2" (:ok (call dir {:token token :command :file-followup!
                                    :args {:title "Fix bug B" :why "w" :brief "b" :severity :medium}}))))
        (is (= :invalid (:error (call dir {:token token :command :finish-worker!
                                           :args {:state-after :done
                                                  :followups [{:title "C" :why "w" :brief "b" :severity :high}
                                                              {:title "D" :why "w" :brief "b" :severity :low}]}}))))
        (is (= "W1" (:ok (call dir {:token token :command :finish-worker!
                                    :args {:state-after :done
                                           :followups [{:title "Fix crash C" :why "w" :brief "b" :severity :high}]}}))))
        (let [{:keys [badge needs-you backlog]} (:ok (call dir {:command :sections}))]
          (is (= 2 badge) "only :high and :medium count in badge")
          (is (= ["f3" "f2"] (map :id needs-you)))
          (is (= ["f1"] (map :id backlog))))
        (let [resp (call dir {:command :accept-followups! :args {:ids ["f2"]}})
              _ (is (:ok resp) (pr-str resp))
              r (:ok resp)
              w2 (get-in @(:state c) [:workers (:id r)])]
          (is (= :quick (:workflow w2)))
          (is (= "claude/claude-sonnet-5-5" (:model w2))))
        (let [resp (call dir {:command :accept-followups! :args {:ids ["f3"]}})
              _ (is (:ok resp) (pr-str resp))
              r (:ok resp)
              w3 (get-in @(:state c) [:workers (:id r)])]
          (is (= :change (:workflow w3))))
        (let [resp (call dir {:command :accept-followups! :args {:ids ["f1"]}})
              _ (is (:ok resp) (pr-str resp))
              r (:ok resp)
              w4 (get-in @(:state c) [:workers (:id r)])]
          (is (= :quick (:workflow w4)))
          (is (= "claude/claude-sonnet-5-5" (:model w4))))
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

(deftest a-landing-that-waits-for-a-merge-check-does-not-hold-its-caller
  ;; v114: super-done! waited for the check past the REPL's deadline, which killed the Worker's REPL.
  (let [gate (str (fs/create-temp-dir {:prefix "varv-super-gate"}))
        go (str (fs/path gate "go"))
        long-wait (fn [pred] (some true? (repeatedly 20 #(wait-for pred))))]
    (with-workers
      (fn [repo] {:workers 4
                  :projects {"demo" {:repo repo :merge-check (str "while [ ! -e " go " ]; do sleep 0.02; done; test ! -f bad.flag")}}})
      (fn [c dir repo launches]
        (jj-in repo "bookmark" "set" "main" "-r" "@-")
        (doseq [t ["one" "two" "three"]] (call dir {:command :thread! :args {:title t}}))
        (let [[w1 w2 w3] (mapv #(:ok (start-worker dir % :repo repo)) ["T1" "T2" "T3"])
              token (into {} (map (juxt :thread :token)) @launches)
              done! (fn [t] (call dir {:token (token t) :command :finish-worker!
                                       :args {:state-after :done :followups [{:title (str "after " t) :why "w" :brief "b" :severity :high}]}}))
              worker #(get-in @(:state c) [:workers %])
              mail (fn [w] (filter #(and (= (str "super-" w) (:conversation %)) (str/starts-with? (:text %) "[Not landed]")) (vals (:outbox @(:state c)))))
              landed-files #(set (str/split-lines (jj-in repo "file" "list" "--ignore-working-copy" "-r" "main")))]
          (commit-file (:workspace w1) "one" "1\n" "one")
          (commit-file (:workspace w2) "bad.flag" "2\n" "two")
          (commit-file (:workspace w3) "three" "3\n" "three")
          (spit (str (fs/path (:workspace w1) "draft")) "x")
          (is (= :in-progress (:error (done! "T1"))) "what the Worker must mend is still refused at once")
          (fs/delete (fs/path (:workspace w1) "draft"))
          (testing "the finish returns while the check cannot end, and a repeat queues nothing more"
            (let [r (done! "T1")
                  seq1 (get-in (worker "W1") [:landing :seq])]
              (is (= :queued (:landing (:ok r))) (pr-str r))
              (is (= r (done! "T1")))
              (is (= [:working seq1] [(:state (worker "W1")) (get-in (worker "W1") [:landing :seq])]))
              (is (int? seq1))
              (is (not (contains? (landed-files) "one")))))
          (is (= :queued (:landing (:ok (done! "T2")))))
          (is (= :queued (:landing (:ok (done! "T3")))))
          (is (:ok (call dir {:command :cancel! :args {:thread "T3" :reason "not wanted"}})))
          (spit go "")
          (is (long-wait #(= :done (:state (worker "W1")))) "the check passed, so W1 is done")
          (is (long-wait #(seq (mail "W2"))) "the check failed, so W2 hears of it")
          (is (long-wait #(zero? @(:in-flight c))))
          (is (= [:working nil 1] [(:state (worker "W2")) (:landing (worker "W2")) (count (mail "W2"))]))
          (is (= [true false false] (map #(contains? (landed-files) %) ["one" "bad.flag" "three"]))
              "a failed check and a cancelled Worker land nothing")
          (is (= ["after T1"] (map :title (vals (:followups @(:state c))))) "only what landed files its follow-ups")
          (testing "a clash with the line comes back as mail too, and mending it lands"
            (fs/delete (fs/path (:workspace w2) "bad.flag"))
            (spit (str (fs/path (:workspace w2) "one")) "clash\n")
            (jj-in (:workspace w2) "squash")
            (is (= :queued (:landing (:ok (done! "T2")))))
            (is (long-wait #(= 2 (count (mail "W2")))))
            (is (str/includes? (str (:text (last (sort-by (comp model/id-order :id) (mail "W2"))))) "conflict"))
            (is (long-wait #(zero? @(:in-flight c))))
            (jj-in (:workspace w2) "rebase" "-b" "@" "-d" "main")
            (spit (str (fs/path (:workspace w2) "one")) "both\n")
            (jj-in (:workspace w2) "squash")
            (is (= :queued (:landing (:ok (done! "T2")))))
            (is (long-wait #(= :done (:state (worker "W2")))))
            (is (= "both" (jj-in repo "file" "show" "--ignore-working-copy" "-r" "main" "one")))))))))

(deftest a-queued-landing-outlives-its-controller
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super-q"}))
        repo (jj-repo)
        start (fn [check] (super/start! {:dir dir :conversations (str dir "-conv") :scan-ms 10
                                         :policy {:workers 2 :projects {"demo" {:repo repo :merge-check check}}}
                                         :launch {:wf-start! (fn [_ w] (str "run-" (:id w))) :open! (fn [_] "buf") :release! (constantly nil)}}))
        worker (fn [c] (get-in @(:state c) [:workers "W1"]))
        stopping (str (fs/path (fs/create-temp-dir {:prefix "varv-super-gate"}) "stopping"))
        ;; Fails once the first controller stops, as a check killed with it would.
        c (start (str "while [ ! -e " stopping " ]; do sleep 0.02; done; false"))]
    (call dir {:command :thread! :args {:title "one"}})
    (let [w1 (:ok (start-worker dir "T1" :repo repo))]
      (commit-file (:workspace w1) "one" "1\n" "one")
      (is (= :queued (:landing (:ok (call dir {:command :finish-worker! :args {:worker "W1" :state-after :done}})))))
      (let [stop (future (super/stop! c))]
        (is (wait-for #(deref (:stopped c))))
        (spit stopping "")
        @stop)
      (is (= :working (:state (worker c))))
      (let [c2 (start "true")]
        (try (is (some true? (repeatedly 20 (fn [] (wait-for #(= :done (:state (worker c2))))))) "the next controller lands it")
             (is (= ["[T1] one" "start"] (line-of repo (landed c2 "W1"))))
             (finally (super/stop! c2)))))))

(deftest property-a-view-that-is-gone-stops-no-notice
  ;; v23: a listener file deleted between the listing and the read threw out of super-milestone!.
  (props/check "notify views" 200
    (prop/for-all [views (gen/vector (gen/tuple (gen/frequency [[4 (gen/return :live)] [1 (gen/return :refuses)] [1 (gen/return :garbage)]])
                                                (gen/vector (gen/choose 0 7) 0 3))
                                     0 8)]
      (let [dir (str (fs/create-temp-dir {:prefix "varv-super-views"}))
            file (fn [i] (fs/path (client/listeners-dir dir) (str (+ 5000 i))))
            told (atom [])]
        (try
          (fs/create-dirs (client/listeners-dir dir))
          (doseq [[i [kind _]] (map-indexed vector views)]
            (spit (str (file i)) (if (= :garbage kind) "" (str (+ 5000 i)))))
          (super/notify-views! dir (fn [port _]
                                     (let [i (- port 5000) [kind forgets] (nth views i)]
                                       (swap! told conj i)
                                       (doseq [j forgets] (fs/delete-if-exists (file j)))
                                       (when (= :refuses kind) (throw (java.net.ConnectException. "refused"))))))
          ;; A view is told exactly when nobody told before it had it forgotten.
          (let [[want gone] (reduce (fn [[want gone] [i [kind forgets]]]
                                      (if (or (gone i) (= :garbage kind))
                                        [want gone]
                                        [(conj want i) (cond-> (into gone forgets) (= :refuses kind) (conj i))]))
                                    [[] #{}] (map-indexed vector views))]
            (props/reached! :gone-between-listing-and-read (some #(and (gone %) (not (some #{%} want))) (range (count views))))
            (props/reached! :refused-then-told-the-next (some (fn [[a b]] (and (= :refuses (first (nth views a))) b)) (partition 2 1 want)))
            (and (= want @told)
                 (= (set (remove gone (range (count views))))
                    (set (map #(- (parse-long (fs/file-name %)) 5000) (fs/list-dir (client/listeners-dir dir)))))))
          (finally (fs/delete-tree dir)))))
    :reach #{:gone-between-listing-and-read :refused-then-told-the-next}))

(deftest split-sections-and-thread-events-fast-path
  ;; Split views fetch :sections {:final :none} without reading transcripts off
  ;; disk, keep :final-from so a detail placeholder shows while fetching the
  ;; selected thread, and fetch :thread {:id T :events true} in one call.
  (with-controller
    (fn [_ dir conversations]
      (call dir {:command :thread! :args {:title "Fast inbox"}})
      (let [_ (run-worker dir "T1")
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
