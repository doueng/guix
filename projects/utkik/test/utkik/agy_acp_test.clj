(ns utkik.agy-acp-test
  "The :agy connector's ACP path at its real boundary: utkik serve with the
  agy connector driving the scripted fake `agy acp` (fake_acp_server.clj)
  over real pipes, a fixture /proc and a recording Kaj paster. Waits follow
  the daemon's own events (:wait) or the connector's status atom, never a
  clock. It never runs agy or reads ~/.gemini."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [utkik.acp :as acp]
            [utkik.agy-conn-test :as act]
            [utkik.conn.agy :as agy]
            [utkik.server :as server]))

(defn- temp-dir [prefix] (str (fs/create-temp-dir {:prefix prefix})))

(defn- u [ctx command args] (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- ok [ctx command args]
  (let [r (u ctx command args)]
    (when (:error r) (throw (ex-info (str command " refused: " (:message r)) r)))
    (:ok r)))

(defn- thread [ctx tid] (ok ctx :thread {:id tid}))

(defn- wait-until
  "Waits until (PRED) holds, re-checking after each daemon event, at most MS.
  Returns whether it held."
  [ctx ms pred]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [s (:seq (ok ctx :ping {}))]
        (cond (try (pred) (catch Exception _ false)) true
              (< (System/currentTimeMillis) deadline) (do (u ctx :wait {:after s :timeout-s 1}) (recur))
              :else false)))))

(defn- start-daemon
  "utkik serve with only the agy connector, on the fake agy acp under FAKE."
  ([fake extra] (start-daemon (temp-dir "utkik-acp-test") fake extra))
  ([dir fake extra]
   (server/start! {:dir dir :connectors [:agy]
                   :connector-opts {:agy (merge (act/fake-acp-opts fake)
                                                {:background false :brain-dir (temp-dir "utkik-acp-brain")
                                                 :proc-dir (temp-dir "utkik-acp-proc") :debounce-ms 0}
                                                extra)}})))

(defmacro ^:private with-fake [[ctx fake extra] & body]
  `(let [~fake (temp-dir "utkik-acp-fake")
         ~ctx (start-daemon ~fake ~extra)]
     (try ~@body (finally (server/stop! ~ctx)))))

(defn- calls [fake method] (filterv #(= method (:method %)) (act/fake-log fake)))

(defn- texts [msgs] (mapv #(str/join " " (keep :text (get-in % [:params :prompt]))) msgs))

(defn- new-agy! [ctx body & {:as more}]
  (ok ctx :new-thread! (merge {:source :agy :cwd (temp-dir "utkik-acp-cwd") :title "Owner title" :body body} more)))

(defn- live-cards [ctx tid] (filterv #(= :open (:state %)) (:cards (thread ctx tid))))

(deftest initialize-settles-before-session-list
  (with-fake [ctx fake {}]
    (spit (str (fs/path fake "sessions.json"))
          "[{\"sessionId\":\"00509bf5-5381-4259-9cb3-284e57bebcea\",\"cwd\":\"/home/me/guix\",\"title\":\"Integrating Agy\",\"updatedAt\":\"2026-12-20T17:29:05Z\"}]")
    (agy/poll-once! (get-in ctx [:connectors :agy]))
    (let [log (act/fake-log fake)
          init (first log)]
      (is (= "initialize" (:method init)))
      (is (= acp/client-capabilities (get-in init [:params :clientCapabilities])) "no fs, no terminal")
      (is (= "session/list" (:method (second log))) "session/list only after initialize was answered"))
    (is (= {:title "Integrating Agy" :project "guix"
            :jump {:kind :agy :conversation "00509bf5-5381-4259-9cb3-284e57bebcea" :cwd "/home/me/guix"}}
           (select-keys (thread ctx "agy:00509bf5-5381-4259-9cb3-284e57bebcea") [:title :project :jump])))))

(deftest new-thread-starts-a-session-and-streams-its-turn
  (with-fake [ctx fake {}]
    (testing "a cwd that is no directory is refused before any session starts"
      (is (= :invalid (:error (u ctx :new-thread! {:source :agy :cwd "/no/such/dir" :title "x"}))))
      (is (empty? (calls fake "session/new"))))
    (let [cwd (temp-dir "utkik-acp-cwd")
          tid (new-agy! ctx "hi" :cwd cwd :model "gemini-x" :effort "high" :mode "auto")]
      (is (wait-until ctx 10000 #(= :idle (:work-state (thread ctx tid)))))
      (let [t (thread ctx tid)]
        (is (= "Hello world" (:final t)) "the streamed chunks are the final")
        (is (= "Owner title" (:title t)) "agy's session title does not replace the owner's")
        (is (= {:owner :acp :model "gemini-x" :effort "high" :mode "auto" :usage {:inputTokens 3 :outputTokens 2}}
               (get-in t [:meta :agy])))
        (is (= ["hi"] (mapv :text (filter #(= :owner (:from %)) (:messages t)))) "the body is the owner's first message"))
      (is (= [(str (fs/canonicalize cwd))] (mapv #(get-in % [:params :cwd]) (calls fake "session/new"))))
      (is (= [["model" "gemini-x"] ["thought_level" "high"] ["mode" "auto"]]
             (mapv #(vector (get-in % [:params :configId]) (get-in % [:params :value])) (calls fake "session/set_config_option"))))
      (is (= ["hi"] (texts (calls fake "session/prompt"))))
      (is (empty? (calls fake "session/load")) "a session utkik started is attached already"))))

(deftest steering-joins-the-running-turn-and-cancel-stops-it
  (with-fake [ctx fake {}]
    (let [tid (new-agy! ctx "work HOLD")]
      (ok ctx :note! {:thread tid :text "more"})
      (is (= ["more"] (texts (calls fake "_session/steering"))) "a note mid-turn steers it")
      (is (wait-until ctx 10000 #(= "steered:more" (:preview (thread ctx tid)))) "the stream shows as the preview")
      (is (= :working (:work-state (thread ctx tid))))
      (testing "steering that finds the turn over starts the next one"
        (ok ctx :note! {:thread tid :text "LATE HOLD"})
        (is (= ["work HOLD" "LATE HOLD"] (texts (calls fake "session/prompt")))))
      (ok ctx :cancel! {:thread tid})
      (is (= 1 (count (calls fake "session/cancel"))))
      (is (wait-until ctx 10000 #(= :cancelled (:work-state (thread ctx tid))))))))

(deftest permissions-become-cards-answered-once
  (with-fake [ctx fake {}]
    (let [tid (new-agy! ctx "PERMIT")]
      (is (wait-until ctx 10000 #(seq (live-cards ctx tid))))
      (let [c (first (live-cards ctx tid))]
        (is (= [:approval "agy asks to run: rm -rf build"] [(:kind c) (:text c)])))
      (ok ctx :approve! {:thread tid})
      (is (wait-until ctx 10000 #(= "permission:ao" (:final (thread ctx tid)))) "approve is allow_once")
      (is (= [:resolved] (mapv :state (:cards (thread ctx tid)))))
      (ok ctx :note! {:thread tid :text "PERMIT again"})
      (is (wait-until ctx 10000 #(seq (live-cards ctx tid))))
      (ok ctx :dismiss! {:thread tid})
      (is (wait-until ctx 10000 #(= "permission:ro" (:final (thread ctx tid)))) "dismiss is reject_once")
      (is (= [:resolved :dismissed] (mapv :state (:cards (thread ctx tid)))))
      (testing "each request got one answer, never an always option"
        (let [answers (filter #(and (nil? (:method %)) (get-in % [:result :outcome])) (act/fake-log fake))]
          (is (= ["ao" "ro"] (mapv #(get-in % [:result :outcome :optionId]) answers)))))
      (testing "fs/* is refused with method-not-found"
        (ok ctx :note! {:thread tid :text "FS"})
        (is (wait-until ctx 10000 #(= "fs-error:-32601" (:final (thread ctx tid)))))))))

(deftest open-closes-the-acp-session-before-the-jump
  (with-fake [ctx fake {}]
    (let [tid (new-agy! ctx "HOLD")
          sid (agy/conversation-id tid)
          r (ok ctx :open! {:thread tid})]
      (is (= sid (get-in r [:jump :conversation])))
      (testing "when open! answers, ACP has cancelled the turn and closed the session"
        (is (= ["session/cancel" "session/close"]
               (filterv #{"session/cancel" "session/close"} (map :method (act/fake-log fake)))))
        (is (= :cancelled (:work-state (thread ctx tid)))))
      (testing "a later note loads the session again"
        (ok ctx :note! {:thread tid :text "back HOLD"})
        (is (= [sid] (mapv #(get-in % [:params :sessionId]) (calls fake "session/load"))))
        (is (= ["HOLD" "back HOLD"] (texts (calls fake "session/prompt"))))))))

(deftest a-crash-fails-its-turns-and-restarts-and-a-restart-sweeps-cards
  (let [fake (temp-dir "utkik-acp-fake")
        dir (temp-dir "utkik-acp-test")
        ctx (start-daemon dir fake {})
        h (get-in ctx [:connectors :agy])
        asking (new-agy! ctx "PERMIT")]
    (try
      (is (wait-until ctx 10000 #(seq (live-cards ctx asking))))
      (let [crashing (new-agy! ctx "CRASH")]
        (is (wait-until ctx 10000 #(= :failed (:work-state (thread ctx crashing)))))
        (is (str/includes? (str (:trouble (thread ctx crashing))) "crashing on request") "the trouble shows agy's stderr")
        (is (wait-until ctx 10000 #(empty? (live-cards ctx asking))) "the dead process's card is dismissed")
        (is (= :failed (:work-state (thread ctx asking)))))
      (is (act/await! (:sup-status h) 10000 #(<= 2 (:starts @(:sup-status h)))) "agy acp was started again")
      (let [again (new-agy! ctx "PERMIT")]
        (is (wait-until ctx 10000 #(seq (live-cards ctx again))))
        (server/stop! ctx)
        (let [ctx2 (start-daemon dir fake {})]
          (try
            (is (empty? (live-cards ctx2 again)) "the next daemon dismisses a card no live agy can answer")
            (is (= [:dismissed] (mapv :state (:cards (thread ctx2 again)))))
            (finally (server/stop! ctx2)))))
      (finally (try (server/stop! ctx) (catch Exception _ nil))))))

(deftest a-bare-kaj-agy-keeps-acp-away
  (let [proc (temp-dir "utkik-acp-proc")
        pastes (atom [])
        sid "7a2b9c4d-0000-4000-8000-000000000001"
        tid (str "agy:" sid)
        write-stat! (fn [start] (spit (str (fs/path proc "4242" "stat")) (str "4242 (agy) S 1 1 1 0 -1 0 0 0 0 0 0 0 0 0 20 0 1 0 " start " 0 0\n")))]
    (fs/create-dirs (fs/path proc "4242"))
    (spit (str (fs/path proc "4242" "cmdline")) "/gnu/store/x-antigravity-cli/libexec/antigravity-cli/agy\u0000")
    (spit (str (fs/path proc "4242" "environ")) "KAJ_PANE=9\u0000OSC7577_TOKEN=tok-9\u0000")
    (write-stat! 777)
    (with-fake [ctx fake {:proc-dir proc :paster (fn [pane text] (swap! pastes conj [pane text]))}]
      (ok ctx :upsert-thread! {:id tid :jump {:kind :agy :conversation sid :cwd "/tmp" :kaj-token "tok-9" :kaj-pane "9"
                                              :agy-pid 4242 :agy-start 777}})
      (ok ctx :note! {:thread tid :text "hello"})
      (is (= [["9" "hello"]] @pastes) "bare agy, found by the pid and start its hook recorded")
      (is (= :kaj (get-in (thread ctx tid) [:meta :agy :owner])))
      (is (empty? (filter #(= sid (get-in % [:params :sessionId])) (act/fake-log fake))) "ACP never touched it")
      (testing "the pid now names another process: ACP may write"
        (write-stat! 778)
        (ok ctx :note! {:thread tid :text "again HOLD"})
        (is (= 1 (count @pastes)))
        (is (= [sid] (mapv #(get-in % [:params :sessionId]) (calls fake "session/load"))))))))

(deftest an-agy-without-sign-in-is-reported-then-recovers
  (let [fake (temp-dir "utkik-acp-fake")
        _ (spit (str (fs/path fake "auth-fail")) "")
        ctx (server/start! {:dir (temp-dir "utkik-acp-test") :connectors [:agy]
                            :connector-opts {:agy (merge (act/fake-acp-opts fake)
                                                         {:interval-ms 20 :brain-dir (temp-dir "utkik-acp-brain")
                                                          :proc-dir (temp-dir "utkik-acp-proc")})}})
        {:keys [status]} (get-in ctx [:connectors :agy])]
    (try
      (is (act/await! status 10000 #(:auth @status)))
      (is (= "Antigravity CLI not signed in — run: agy acp --login" (:auth @status)))
      (is (= 0 (:polls @status)))
      (testing "signed in, the poller lists again and clears the report"
        (fs/delete (fs/path fake "auth-fail"))
        (is (act/await! status 10000 #(and (pos? (:polls @status)) (nil? (:auth @status))))))
      (finally (server/stop! ctx)))))
