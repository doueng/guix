(ns varv.agent-page-bombadil
  "Bombadil stress-tests the 3-column Agent Page in live Tern (140x40 PTY)
  against a throwaway multi-project controller (jjui, varv, tern, skal) with
  real jj repos, real wf journals, Goals, after-links, usage-limit pauses, and
  Desk plans, checking test/bombadil/agent-page-tern.ts on every screen.

    bb test:agent-page-bombadil [--time 45] [--seed N] [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [varv.hermetic :as hermetic]))

(def ^:private here (fs/parent (fs/parent (fs/absolutize *file*))))
(def ^:private ws-root (str (fs/parent (fs/parent (fs/parent here)))))
(def ^:private inside-var "VARV_AP_BOMBADIL_ROOT")

(defn- parse [args]
  (loop [[a v & more] args
         o {:time 55 :seed (rand-int 1000000) :keep false :rows 40 :columns 140}]
    (case a
      nil o
      "--time" (recur more (assoc o :time (parse-long v)))
      "--seed" (recur more (assoc o :seed (parse-long v)))
      "--reproduce" (recur more (assoc o :reproduce (str (fs/absolutize v))))
      "--keep" (recur (cons v more) (assoc o :keep true))
      (throw (ex-info (str "test:agent-page-bombadil: unknown argument " a) {})))))

(defn- bombadil-bin []
  (or (some-> (fs/which "bombadil") str)
      (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true :dir hermetic/guix-dir}
                                            "guix" "build" "-L" "modules" "-e" "(@ (engstrand packages bombadil) bombadil)")]
        (when-not (zero? exit) (throw (ex-info (str "building bombadil failed: " err) {})))
        (str (fs/path (last (str/split-lines (str/trim out))) "bin" "bombadil")))))

(defn- init-jj-repo! [dir name]
  (let [r (str (fs/path dir name))]
    (fs/create-dirs r)
    (p/shell {:dir r :out :discard :err :discard} "jj" "git" "init")
    (spit (str (fs/path r "README.md")) (str "# " name "\ninitial\n"))
    (p/shell {:dir r :out :discard :err :discard} "jj" "commit" "-m" (str name ": init"))
    (spit (str (fs/path r "split.zig")) (str/join "\n" (for [i (range 37)] (str "// line " i))))
    (p/shell {:dir r :out :discard :err :discard} "jj" "commit" "-m" (str name ": vertical split on wide panes"))
    (let [rev (str/trim (:out (p/shell {:dir r :out :string :err :string} "jj" "log" "-r" "@-" "--no-graph" "-T" "change_id.short()")))]
      {:repo r :rev rev})))

(defn- write-wf-journal! [wf-root run-id events]
  (let [d (fs/path wf-root run-id)]
    (fs/create-dirs (fs/path d "evidence"))
    (spit (str (fs/path d "evidence" "verify.md")) "# Verification\nAll cases passed.\n")
    (spit (str (fs/path d "journal.edn")) (str/join "\n" (map pr-str events)))))

(defn- seed-fixture! [root seed]
  (let [super-start (requiring-resolve 'varv.super/start!)
        super-stop (requiring-resolve 'varv.super/stop!)
        super-run (requiring-resolve 'varv.super/run!)
        call (requiring-resolve 'varv.super.client/call!)
        super-dir (str (fs/path root ".local" "share" "varv" "super"))
        conv-dir (str (fs/path root ".local" "share" "varv" "conversations"))
        wf-root (str (fs/path root ".local" "share" "varv" "wf"))
        repos-dir (str (fs/path root "repos"))
        _ (run! fs/create-dirs [super-dir conv-dir wf-root repos-dir])
        r-jjui (init-jj-repo! repos-dir "jjui")
        r-varv (init-jj-repo! repos-dir "varv")
        r-tern (init-jj-repo! repos-dir "tern")
        r-skal (init-jj-repo! repos-dir "skal")
        now (System/currentTimeMillis)
        ago (fn [mins] (str (java.time.Instant/ofEpochMilli (- now (* mins 60000)))))
        wf-seq (atom 0)
        c (super-start
           {:dir super-dir :conversations conv-dir :wf-root wf-root :scan-ms 100
            :policy {:router-enabled true
                     :projects {"jjui" {:repo (:repo r-jjui) :check "true"}
                                "varv" {:repo (:repo r-varv) :check "true"}
                                "tern" {:repo (:repo r-tern) :check "true"}
                                "skal" {:repo (:repo r-skal) :check "true"}}}
            :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path root "ws" (:id w)))))
                     :wf-start! (fn [_ w] (str "wf-" (:id w) "-" (swap! wf-seq inc)))
                     :open! (fn [m] (str "buf-" (:worker m)))
                     :land! (fn [_] {:landed "wr3qpl0x9988"})
                     :advance! (fn [_] {:moved true})
                     :retire! (constantly nil) :release! (constantly nil)
                     :wf-status (constantly :done) :wf-close! (constantly nil)
                     :host-up? (constantly true)}
            :sessions @(requiring-resolve 'varv.super/stub-session-io)})
        do! (fn [cmd args]
              (let [r (call super-dir {:command cmd :args args})]
                (when (:error r) (throw (ex-info (str "seed " cmd " failed: " r) r)))
                (:ok r)))]
    (do! :register-router! {:conversation "router"})
    (let [g1 (do! :goal! {:title "jjui: vertical split on wide panes"
                          :done-when "On >= 120 cols jjui renders diff on the right."})
          g2 (do! :goal! {:title "Phone page works offline"
                          :done-when "In airplane mode an ask sends on reconnect."})
          g3 (do! :goal! {:title "Popup and editor ergonomics"
                          :done-when "Cmd+I stays fast and sharp."})
          t1 (do! :thread! {:title "cache layout widths" :goal g1})
          w1 (:id (do! :start-worker! {:thread t1 :workflow :quick :project "jjui" :brief "Cache widths"}))
          _ (do! :finish-worker! {:worker w1 :state-after :done})
          t2 (do! :thread! {:title "split is vertical on wide panes" :goal g1})
          w2 (do! :start-worker! {:thread t2 :workflow :change :project "jjui" :brief "Vertical split"})
          _ (write-wf-journal! wf-root (:wf-run w2)
                               [{:type :start :id (:wf-run w2) :workflow :change :phase :implement :check "true" :at (ago 50)}
                                {:type :attest :phase :implement :visit 1
                                 :results [{:kind :command :cmd "true" :pass? true}
                                           {:kind :artifact :file "verify.md" :pass? true}]}
                                {:type :verdict :phase :review :visit 1 :verdict :pass :at (ago 5)}])
          _ (do! :ask! {:thread t2 :worker (:id w2) :kind :review
                        :text (str "Review " (:rev r-jjui) ": split is vertical on wide panes")
                        :revision (:rev r-jjui)
                        :evidence (str (fs/path wf-root (:wf-run w2) "evidence" "verify.md"))})
          _ (do! :file-followup! {:thread t2 :goal g1 :project "jjui" :title "Document split keys" :why "Docs" :brief "README" :severity :low})
          t3 (do! :thread! {:title "cache the shell" :goal g2})
          w3 (:id (do! :start-worker! {:thread t3 :workflow :quick :project "varv" :brief "Cache shell"}))
          _ (do! :finish-worker! {:worker w3 :state-after :done})
          t4 (do! :thread! {:title "queue sends while offline" :goal g2})
          _ (do! :start-worker! {:thread t4 :workflow :change :project "varv" :brief "Queue offline"})
          t5 (do! :thread! {:title "conflict rule" :goal g2})
          w5 (do! :start-worker! {:thread t5 :workflow :change :project "varv" :brief "Conflict rule"})
          _ (write-wf-journal! wf-root (:wf-run w5) [{:type :start :id (:wf-run w5) :workflow :change :phase :implement :check "true" :at (ago 20)}])
          _ (do! :ask! {:thread t5 :worker (:id w5) :kind :question :stopped true
                        :text "Which draft wins when both sides edited?"
                        :options [{:id "newest" :label "Newest edit wins"} {:id "both" :label "Keep both"}]
                        :recommended "newest"})
          f4 (do! :file-followup! {:goal g2 :project "varv" :after [t4 t5] :title "show queued badge" :why "UX" :brief "Badge" :severity :medium})
          _ (do! :file-followup! {:goal g2 :project "varv" :after [t4 f4 t5] :title "e2e slow phone" :why "E2E" :brief "Test" :severity :medium})
          t6 (do! :thread! {:title "keep status bar snappy" :goal g3})
          _ (do! :start-worker! {:thread t6 :workflow :quick :project "tern" :brief "Status redraw"})
          t7 (do! :thread! {:title "focus-aware popup targeting" :goal g3})
          w7 (:id (do! :start-worker! {:thread t7 :workflow :change :project "tern" :brief "Popup"}))
          _ (super-run c :controller
                       {:id "lim-w7" :command :limit-hit!
                        :args {:subject w7 :at (- now 3600000) :until (+ now 7200000) :window :five-hour :text "5-hour limit"}})
          _ (do! :plan-goal! {:title "skal: fast tab completion"
                              :done-when "Tab completes subcommands in <5ms."
                              :items [{:ref "I1" :title "index grammar" :brief "Table" :project "skal" :workflow :quick}
                                      {:ref "I2" :title "fuzzy ranker" :brief "Zig" :project "skal" :workflow :quick}
                                      {:ref "I3" :title "menu widget" :brief "Popup" :after ["I1" "I2"] :project "skal" :workflow :change}]})
          t8 (do! :thread! {:title "why is voice_property_test red"})
          _ (do! :start-worker! {:thread t8 :workflow :investigation :project "varv" :brief "Investigate"})
          t9 (do! :thread! {:title "old notes on earlyoom thresholds"})
          _ (do! :read! {:threads [t9] :read true})
          latch (java.util.concurrent.CountDownLatch. 1)
          rng (java.util.Random. seed)
          churn (doto (Thread. #(while (not (.await latch (+ 1500 (.nextInt rng 2000)) java.util.concurrent.TimeUnit/MILLISECONDS))
                                  (try
                                    (do! :note! {:thread t4 :text (str "implement · tick " (.nextInt rng 999))})
                                    (catch Exception _ nil))))
                  (.setDaemon true) (.start))]
      (fn []
        (.countDown latch)
        (.join churn 2000)
        (super-stop c)))))

(defn- write-tern-init! [root]
  (let [cfg (fs/path root ".config" "tern")]
    (fs/create-dirs cfg)
    (spit (str (fs/path cfg "init.clj"))
          (str "(load-file \"" (fs/path ws-root "projects/tern/src/clj/tern/doc.clj") "\")\n"
               "(load-file \"" (fs/path ws-root "projects/tern/src/clj/tern/varv/view.clj") "\")\n"
               "(load-file \"" (fs/path ws-root "projects/tern/src/clj/tern/mod/varv.clj") "\")\n"
               "(tern.mod.varv/bind-keys!)\n"
               "(tern.api/add-hook! :after-command :tern.mod.varv/follow #(tern.api/post! tern.mod.varv/follow-list!))\n"
               "(tern.api/every! :tern.mod.varv/follow 150 #(do (tern.mod.varv/follow-list!) (tern.mod.varv/tell-selection!) (tern.mod.varv/rewrap!)))\n"
               "(swap! tern.mod.varv/config merge {:map-cols 26 :three-col-min-cols 110})\n"))))

(defn- run-bombadil! [{:keys [time seed reproduce keep rows columns]} root]
  (let [trace (str (fs/path root "trace.bin"))
        _ (write-tern-init! root)
        stop (seed-fixture! root seed)]
    (try
      (let [cmd (concat [(System/getenv "VARV_BOMBADIL_BIN") "terminal" "test"
                         "--specification" (str (fs/path here "bombadil" "agent-page-tern.ts"))
                         "--time-limit" (str time "s") "--exit-on-violation"
                         "--columns" (str columns) "--rows" (str rows)
                         "--quiescence-timeout-ms" "120"
                         "--output-path" trace "--output-path-overwrite"]
                        (when reproduce ["--reproduce" reproduce])
                        ["--" "timeout" (str (+ time 45)) "env" "TERN_VARV=inbox" "TERN_VARV_PANES=0"
                         (System/getenv "VARV_BOMBADIL_TERN")])
            started (System/currentTimeMillis)
            {:keys [exit out err]} @(apply p/process {:out :string :err :string :in nil} cmd)
            secs (quot (- (System/currentTimeMillis) started) 1000)
            text (str out "\n" err)]
        (spit (str (fs/path root "bombadil.log")) text)
        (println (str/join "\n" (take-last 80 (remove #(str/includes? % "\u001b[") (str/split-lines (str/trim text))))))
        (println (format "agent-page-bombadil: exit %d after %d s, seed %d" exit secs seed))
        (when (or keep (not (zero? exit)))
          (println "root:" root "trace:" trace))
        exit)
      (finally (stop)))))

(defn- outside! [args]
  (let [o (parse args)
        root (str (fs/create-temp-dir {:prefix "varv-ap-bombadil-"}))
        home (System/getProperty "user.home")
        env (merge (hermetic/env)
                   (hermetic/dirs root)
                   {inside-var root
                    "TERM" "xterm-256color"
                    "VARV_BOMBADIL_BIN" (bombadil-bin)
                    "VARV_BOMBADIL_TERN" (or (System/getenv "VARV_BOMBADIL_TERN") (some-> (fs/which "tern") str) "tern")
                    "TERN_VARV_SRC" (str (fs/path ws-root "projects/varv/src"))
                    "PATH" (str (fs/path home ".guix-home/profile/bin") ":" (System/getenv "PATH"))})]
    (println "agent-page-bombadil: root" root "seed" (:seed o))
    (apply p/exec {:env env :dir (str (fs/parent here))}
           "snabb" "--config" (str (fs/path (fs/parent here) "bb.edn"))
           (str "-Duser.home=" root) (str "-Djava.io.tmpdir=" root)
           "-m" "varv.agent-page-bombadil"
           "--seed" (str (:seed o)) "--time" (str (:time o))
           (concat (when (:reproduce o) ["--reproduce" (:reproduce o)])
                   (when (:keep o) ["--keep"])))))

(defn- inside! [args]
  (let [root (System/getenv inside-var)
        o (parse args)]
    (doseq [k ["HOME" "XDG_DATA_HOME" "XDG_STATE_HOME" "XDG_CONFIG_HOME" "XDG_RUNTIME_DIR"]]
      (when-not (str/starts-with? (str (System/getenv k)) root)
        (throw (ex-info (str k " is not under the temp root " root) {}))))
    (doseq [k ["KAJ_PANE" "KAJ_SOCKET" "KAJ_NATIVE_FD" "KAJ_PROFILE" "SEGEL_SOCKET" "SGTG2_SOCKET" "WAYLAND_DISPLAY" "DISPLAY"]]
      (when (System/getenv k)
        (throw (ex-info (str k " leaked into isolated agent-page-bombadil process") {}))))
    (let [exit (run-bombadil! o root)]
      (when (and (zero? exit) (not (:keep o))) (fs/delete-tree root))
      (System/exit (if (zero? exit) 0 1)))))

(defn -main [& args]
  (if (System/getenv inside-var) (inside! args) (outside! args)))
