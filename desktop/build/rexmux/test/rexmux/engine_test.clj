(ns rexmux.engine-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [rexmux.props :refer [trials]]
            [rexmux.proto :as proto]
            [rexmux.engine :as sc]))

(def help (json/parse-string (slurp "test/fixtures/rex-api-rev18.json") true))
(def events (map #(json/parse-string % true) (remove str/blank? (str/split-lines (slurp "test/fixtures/events-blocked.ndjson")))))
(def io {:load-help (constantly help)
         :rex {:sessions (constantly [{:session_id "session:1" :label "work"}])
               :capture (constantly "line")}})
(def ctx {:session-id "session:1" :block-id "block:9"})

(defn run [msgs]
  (reduce (fn [[s out] m] (let [[s o] (if (= :rex/event (:op m)) (sc/deliver s io m) (sc/handle s io m))] [s (into out o)]))
          [(sc/initial-state sc/default-config) []] msgs))

(defn numbered [msgs] (map-indexed (fn [i m] (assoc m :seq (inc i))) msgs))

(deftest hello-sends-the-catalogue-and-keymap
  (let [[_ out] (run (numbered [{:op :hello :client-id "client:1" :ctx ctx}]))
        cat (first (filter #(= :commands/changed (:op %)) out))]
    (is (< 90 (count (:commands cat))))
    (is (= "mx" (get-in cat [:keymap :name])))
    (is (= [] (:conflicts cat)))
    (is (every? #(proto/op-ok? :to-client (:op %)) out))))

(deftest hello-before-rex-is-up-still-declares-the-local-commands
  (let [up? (atom false)
        io (assoc io :load-help (fn [_] (if @up? help (throw (ex-info "no server" {})))))
        step (fn [[s out] m] (let [[s o] (sc/handle s io m)] [s (into out o)]))
        [s out] (reduce step [(sc/initial-state sc/default-config) []] (numbered [{:op :hello :client-id "c" :ctx ctx}]))
        cat (first (filter #(= :commands/changed (:op %)) out))
        actions (set (map :name (:actions cat)))]
    (is (contains? actions "mx.tab.select_1") "the local commands are declared without Rex's help")
    (testing "a later message retries until Rex answers, then sends the full catalogue"
      (let [[s2 out2] (step [s []] {:op :context :ctx ctx :seq 2})]
        (is (not-any? #(= :commands/changed (:op %)) out2))
        (reset! up? true)
        (let [[_ out3] (step [s2 []] {:op :context :ctx ctx :seq 3})
              cat3 (first (filter #(= :commands/changed (:op %)) out3))]
          (is (< (count (:commands cat)) (count (:commands cat3))))
          (is (contains? (set (map :name (:actions cat3))) "mx.tab.select_1")))))))

(deftest invoke-replies-once-with-its-id
  (let [[_ out] (run (numbered [{:op :hello :ctx ctx}
                                {:op :commands/invoke :id 7 :command :rex/session.focus_direction :args {:direction "left"}}
                                {:op :commands/invoke :id 8 :command :session/switch :args {}}]))
        replies (filter #(= :reply (:op %)) out)]
    (is (= [7 8] (map :id replies)))
    (is (= [[:rex/call "session.focus_direction" {:session_id "session:1" :direction "left"}]]
           (:effects (first replies))))
    (is (= :ui/pick (ffirst (:effects (second replies)))))))

(deftest tabs-close-asks-only-for-live-work
  (let [effects (fn [c] (:effects (first (filter #(= :reply (:op %))
                                                (second (run (numbered [{:op :hello :ctx c}
                                                                        {:op :commands/invoke :id 1 :command :tab/close :args {} :ctx c}])))))))]
    (is (= [[:rex/call "session.close_window" {:session_id "session:1" :window_id "window:1"}]]
           (effects (assoc ctx :window-id "window:1" :window-live []))) "a plain tab closes at once")
    (let [[[kind pick]] (effects (assoc ctx :window-id "window:1" :window-live ["tern" "pi (working)"]))]
      (is (= :ui/pick kind))
      (is (= "Close this tab and end tern, pi (working)" (:title pick)))
      (is (= :tab/close-now (:then pick)))
      (is (= ["keep" "window:1"] (map :value (:items pick))) "Keep first, as the default"))
    (is (= [] (:effects (first (filter #(= :reply (:op %))
                                       (second (run (numbered [{:op :hello :ctx ctx}
                                                               {:op :commands/invoke :id 2 :command :tab/close-now :args {:window "keep"}}])))))))
        "Keep closes nothing")))

(deftest a-blocked-agent-event-reaches-the-window-and-next-blocked
  (let [[_ out] (run (concat (numbered [{:op :hello :ctx {:session-id "s"}}])
                             (for [e events] {:op :rex/event :event e :server "local"})
                             [{:op :commands/invoke :seq 2 :id 3 :command :agent/next-blocked}]))
        agents (last (filter #(= :agents (:op %)) out))
        reply (first (filter #(= :reply (:op %)) out))]
    (is (= ["blocked"] (map :state (:rows agents))))
    (is (= :focus/block (ffirst (:effects reply))))
    (is (= "local" (:server (second (first (:effects reply))))))))

(deftest hello-reads-the-agents-rex-already-has
  (let [io (assoc io :resync (constantly [{:session "s" :block "b7" :server "local" :record {:state "blocked" :app "pi"}}]))
        [_ out] (reduce (fn [[s o] m] (let [[s o2] (sc/handle s io m)] [s (into o o2)]))
                        [(sc/initial-state sc/default-config) []] (numbered [{:op :hello :ctx ctx}]))
        agents (first (filter #(= :agents (:op %)) out))]
    (is (= ["b7"] (:attention agents)))))

(def ^:private full-reg-ids
  (vec (keys (:registry (sc/build-registry help sc/default-config)))))

(defn- run-settled [io msgs]
  (reduce (fn [[s acc] m]
            (let [[s out] (sc/settle! io s #(if (= :rex/event (:op m)) (sc/deliver % io m) (sc/handle % io m)))]
              [s (into acc out)]))
          [(sc/initial-state sc/default-config) []] msgs))

(defn- gen-window-op []
  (gen/one-of
   [(gen/return [:ping])
    (gen/fmap (fn [i] [:context i]) (gen/choose 0 3))
    (gen/fmap (fn [id] [:invoke-valid id]) (gen/elements [:agent/next-blocked :agent/next-attention :session/switch :rex/server.status :rex/session.view]))
    (gen/fmap (fn [id] [:invoke-any id]) (gen/elements full-reg-ids))
    (gen/return [:invoke-invalid])
    (gen/return [:invoke-unknown])
    (gen/fmap (fn [i] [:event i]) (gen/choose 0 (dec (count events))))]))

(defn- build-window-msgs [ops]
  (cons {:op :hello :ctx ctx}
        (map-indexed
         (fn [i [kind arg]]
           (case kind
             :ping {:op :ping :id i}
             :context {:op :context :ctx (assoc ctx :block-id (str "block:" arg))}
             :invoke-valid {:op :commands/invoke :id i :command arg :args {}}
             :invoke-any {:op :commands/invoke :id i :command arg :args {}}
             :invoke-invalid {:op :commands/invoke :id i :command :rex/session.focus_direction :args {:direction "sideways"}}
             :invoke-unknown {:op :commands/invoke :id i :command :no/such-command :args {}}
             :event {:op :rex/event :event (nth events arg) :server "local"}))
         ops)))

(deftest every-invoke-gets-one-reply
  (let [seen (atom #{})
        test-io (assoc io :spawn! (fn [_] nil) :notify (fn [_ _] nil) :workspace! (fn [_ n] (str "/tmp/" n)))
        r (tc/quick-check
           (trials 120)
           (prop/for-all [ops (gen/vector (gen-window-op) 0 25)]
             (doseq [[k] ops] (swap! seen conj k))
             (let [msgs (build-window-msgs ops)
                   [_ out] (run-settled test-io msgs)
                   invokes (keep #(when (= :commands/invoke (:op %)) (:id %)) msgs)
                   pings (keep #(when (= :ping (:op %)) (:id %)) msgs)
                   replies (filter #(= :reply (:op %)) out)
                   pongs (filter #(= :pong (:op %)) out)]
               (and (every? #(proto/op-ok? :to-client (:op %)) out)
                    (not-any? #(sc/local-ops (:op %)) out)
                    (= invokes (map :id replies))
                    (= pings (map :id pongs))))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:ping :context :invoke-valid :invoke-any :invoke-invalid :invoke-unknown :event} @seen))))

(deftest the-shipped-config-loads-with-the-real-leader-and-no-key-conflicts
  (let [config (sc/read-config "../../configs/brygga/config.edn")
        {:keys [registry errors]} (with-redefs [babashka.fs/home (constantly (babashka.fs/path "../.."))]
                                    (sc/build-registry help (sc/read-config "../../configs/brygga/config.edn")))]
    (is (str/ends-with? (:leader-file config) "/.config/keybindings/leader.edn") "~ is expanded")
    (is (:term-nav config))
    (is (= ["shell" "varv" "jjui"] (map :label (get-in config [:startup :windows]))))
    (is (= ["varv" "inbox"] (get-in config [:startup :windows 1 :command])) "the varv tab is the Inbox, in Tern")
    (is (= "skal" (:shell config)) "blocks run skal (T274)")
    (doseq [id [:hints/open :pane/scrollback :pane/search :tab/rename :session/rename :session/last
                :session/project :clipboard/paste :pane/resize-left]]
      (is (contains? registry id) (str id " is in the registry")))
    (is (= [] errors))
    (is (= [] (rexmux.registry/key-conflicts registry)))
    (is (contains? registry :pane/term-nav-left))))

(deftest spawned-helpers-are-found-on-the-compositors-path
  (let [hypr "/gnu/profile/bin:/run/current-system/profile/bin"
        env (sc/spawn-env {"TERM_PROGRAM" "rex"} "unix:///tmp/r.sock" hypr)]
    (is (= (str hypr ":" rexmux.commands/bin-dir) (get env "PATH")))
    (is (= "unix:///tmp/r.sock" (get env "REX_SERVER")))
    (is (not (contains? (sc/spawn-env {} nil hypr) "REX_SERVER")))
    (doseq [helper ["keyleader" "palette"]]
      (is (= [(str (babashka.fs/path rexmux.commands/bin-dir helper)) "x"] (sc/resolve-argv [helper "x"] env))
          (str helper " resolves to desktop/bin")))
    (is (= ["/bin/sh" "-c"] (sc/resolve-argv ["/bin/sh" "-c"] env)) "a path stays as it is")
    (is (= ["no-such-program-w260"] (sc/resolve-argv ["no-such-program-w260"] env)))
    (is (= ["/run/current-system/profile/bin/ls"]
           (sc/resolve-argv ["ls"] (sc/spawn-env {} nil "/run/current-system/profile/bin")))
        "a program on the inherited PATH wins over desktop/bin")))

(deftest a-newly-blocked-agent-elsewhere-notifies-once
  (let [blocked (fn [a block] (rexmux.agents/report a {:session "s" :block block :id "1" :record {:state "blocked" :app "pi" :msg "approve?"}}))
        a1 (blocked rexmux.agents/empty-state "block:x")
        [note :as notes] (sc/attention-notes {:block-id "block:here"} rexmux.agents/empty-state a1)]
    (is (= 1 (count notes)))
    (is (= {:op :notify :summary "pi needs you"} (select-keys note [:op :summary])))
    (is (str/starts-with? (:body note) "approve?\nAlt+Space u goes there: "))
    (is (= [] (sc/attention-notes {:block-id "block:here"} a1 a1)) "still blocked is no news")
    (is (= [] (sc/attention-notes {:block-id "block:y"} a1 (blocked a1 "block:y"))) "not for the pane being looked at")
    (testing "a Rex event's notification is performed, not sent to the window"
      (let [sent (atom [])
            io (assoc io :notify (fn [s b] (swap! sent conj s)))
            [_ out] (run (concat (numbered [{:op :hello :ctx {:session-id "s"}}])
                                 (for [e events] {:op :rex/event :event e :server "local"})))
            [window] (sc/perform! io out)]
        (is (seq (filter #(= :notify (:op %)) out)))
        (is (= (count (filter #(= :notify (:op %)) out)) (count @sent)))
        (is (not-any? #(sc/local-ops (:op %)) window))
        (is (every? #(proto/op-ok? :to-client (:op %)) window))))))

(defn- invoke-spawns [command args ctx]
  (let [s (first (sc/handle (sc/initial-state (assoc sc/default-config :term-nav true)) io {:op :hello :seq 1 :ctx ctx}))
        [_ out] (sc/handle s io {:op :commands/invoke :seq 2 :id 5 :command command :args args :ctx ctx})]
    [(filterv #(= :spawn (:op %)) out) (first (filter #(= :reply (:op %)) out))]))

(deftest spawning-commands-return-their-argv-and-env-as-data
  (let [ctx {:session-id "session:1" :block-id "block:9" :server "far"}
        config {:servers [{:label "local" :address nil} {:label "far" :address "unix:///tmp/far.sock"}]}
        stubs (str (babashka.fs/create-temp-dir {:prefix "rexmux-path"}))
        _ (doseq [p ["keyleader" "varv"]]
            (spit (str stubs "/" p) "#!/bin/sh\n") (babashka.fs/set-posix-file-permissions (str stubs "/" p) "rwxr-xr-x"))
        hypr (str stubs ":/run/current-system/profile/bin")]
    (doseq [[command args argv env] [[:pane/term-nav-left {} ["keyleader" "term-nav" "left"]
                                      {"REX_BLOCK" "block:9" "REX_SESSION" "session:1" "TERM_PROGRAM" "rex"}]
                                     [:pane/term-nav-down {} ["keyleader" "term-nav" "down"]
                                      {"REX_BLOCK" "block:9" "REX_SESSION" "session:1" "TERM_PROGRAM" "rex"}]
                                     [:varv/say {:text "T12 go on"} ["varv" "say" "--from" "rex" "T12 go on"] {}]]]
      (let [[spawns reply] (invoke-spawns command args ctx)
            spec (sc/spawn-spec config (first spawns) hypr)]
        (is (= [{:op :spawn :server "far" :argv argv :env env :for 5}] spawns) (str command))
        (is (nil? (:seq (first spawns))) "a local op takes no number")
        (is (not-any? #(= :spawn (first %)) (:effects reply)))
        (is (= (into [(str stubs "/" (first argv))] (rest argv)) (:argv spec)) "found on the child's PATH, a test's stubs first")
        (is (= (merge env {"PATH" (str hypr ":" rexmux.commands/bin-dir) "REX_SERVER" "unix:///tmp/far.sock"}) (:env spec)))))
    (testing "without stubs, the helpers resolve to desktop/bin, which the compositor's PATH lacks"
      (let [[[spawn]] (invoke-spawns :pane/term-nav-left {} (dissoc ctx :server))
            spec (sc/spawn-spec config spawn "/run/current-system/profile/bin")]
        (is (= (str (babashka.fs/path rexmux.commands/bin-dir "keyleader")) (first (:argv spec))))
        (is (not (contains? (:env spec) "REX_SERVER")) "the first server, local, has no address")))
    (testing "perform! starts each spawn and passes the rest on"
      (let [started (atom [])
            [spawns reply] (invoke-spawns :pane/term-nav-left {} ctx)]
        (is (= [[reply] []] (sc/perform! {:spawn! #(swap! started conj (:argv %))} (conj spawns reply))))
        (is (= [["keyleader" "term-nav" "left"]] @started))))))

(deftest a-spawn-that-throws-answers-its-invoke-with-an-error-and-loses-nothing
  (let [logged (atom [])
        io (assoc io :log #(swap! logged conj %)
                  :spawn! (fn [_] (throw (java.io.IOException. "Cannot run program \"varv\"")))
                  :notify (fn [_ _] (throw (java.io.IOException. "Cannot run program \"notify-send\""))))
        steps (numbered [{:op :hello :ctx ctx}
                         {:op :commands/invoke :id 5 :command :varv/say :args {:text "T12 go on"} :ctx ctx}
                         {:op :ping :id 6}])
        [state window] (reduce (fn [[s acc] m] (let [[s out] (sc/settle! io s #(sc/handle % io m))] [s (into acc out)]))
                               [(sc/initial-state sc/default-config) []] steps)
        [_ more] (sc/settle! io state #(sc/deliver % io {:op :rex/event :event (first events) :server "local"}))
        window (into window more)
        reply (first (filter #(= 5 (:id %)) window))]
    (is (= {:op :reply :id 5} (select-keys reply [:op :id])) "the invoke is answered")
    (is (str/includes? (:error reply) "Cannot run program") "with the error, not Sent:")
    (is (not-any? #(= [:ui/message "Sent: T12 go on"] %) (:effects reply)))
    (is (some #(= :pong (:op %)) window) "a later message still arrives")
    (is (not-any? #(sc/local-ops (:op %)) window))
    (is (some #(str/includes? % "varv") @logged) "the failure is logged")))

(deftest a-new-worktree-is-an-effect-whose-result-answers-the-invoke
  (let [made (atom [])
        ctx (assoc ctx :cwd "/home/u/repo")
        hello (fn [io] (first (sc/settle! io (sc/initial-state sc/default-config) #(sc/handle % io {:op :hello :seq 1 :ctx ctx}))))
        invoke {:op :commands/invoke :seq 2 :id 9 :command :agent/new-worktree :args {:name "wt" :command "pi"} :ctx ctx}]
    (testing "interpreting the command makes no workspace: it is a local op"
      (let [[_ out] (sc/handle (hello io) io invoke)]
        (is (= [{:op :workspace/create :for 9 :cwd "/home/u/repo" :name "wt" :command "pi" :session "session:1"}] out)
            "and no reply yet")))
    (testing "settle! makes it, and its result answers with the new window"
      (let [io (assoc io :workspace! (fn [cwd n] (swap! made conj [cwd n]) (str "/home/u/" n)))
            [_ window] (sc/settle! io (hello io) #(sc/handle % io invoke))
            [reply :as replies] (filter #(= :reply (:op %)) window)]
        (is (= [["/home/u/repo" "wt"]] @made))
        (is (= 1 (count replies)) "one answer")
        (is (= 9 (:id reply)))
        (is (= "/home/u/wt" (get-in reply [:effects 0 2 :layout :block :options :cwd])))
        (is (= [:ui/message "Workspace /home/u/wt"] (get-in reply [:effects 1])))
        (is (not-any? #(sc/local-ops (:op %)) window))))
    (testing "a jj that fails answers with its error"
      (let [io (assoc io :workspace! (fn [_ _] (throw (ex-info "workspace exists" {}))))
            [_ window] (sc/settle! io (hello io) #(sc/handle % io invoke))
            reply (first (filter #(= :reply (:op %)) window))]
        (is (= 9 (:id reply)))
        (is (str/includes? (:error reply) "workspace exists"))))))
