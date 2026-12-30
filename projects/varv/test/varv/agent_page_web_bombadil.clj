(ns varv.agent-page-web-bombadil
  "Bombadil drives the varv Agent Page web UI in headless Chrome at both iPhone
  (390x844 FT paper) and Desktop (1280x800 dark) against a throwaway
  multi-project controller and checks test/bombadil/agent-page-web.ts on every
  DOM state.

    bb test:agent-page-web-bombadil [--time 40] [--mode phone|desktop|both] [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [clojure.string :as str]
            [org.httpkit.server :as server]
            [varv.hermetic :as hermetic]
            [varv.perf :as perf]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.sysenv :as sysenv]
            [varv.web :as web]))

(def ^:private here (fs/parent (fs/parent (fs/absolutize *file*))))
(def ^:private login "owner@example.com")

(defn- parse [args]
  (loop [[a v & more] args o {:time 55 :mode "both" :keep false}]
    (case a
      nil o
      "--time" (recur more (assoc o :time (parse-long v)))
      "--mode" (recur more (assoc o :mode v))
      "--keep" (recur (cons v more) (assoc o :keep true))
      (throw (ex-info (str "test:agent-page-web-bombadil: unknown argument " a) {})))))

(defn- bombadil-bin []
  (or (some-> (fs/which "bombadil") str)
      (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true :dir hermetic/guix-dir}
                                            "guix" "build" "-L" "modules" "-e" "(@ (engstrand packages bombadil) bombadil)")]
        (when-not (zero? exit) (throw (ex-info (str "building bombadil failed: " err) {})))
        (str (fs/path (last (str/split-lines (str/trim out))) "bin" "bombadil")))))

(defn- free-port []
  (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))

(defn- init-jj-repo! [dir name]
  (let [r (str (fs/path dir name))]
    (fs/create-dirs r)
    (p/shell {:dir r :out :discard :err :discard} "jj" "git" "init")
    (spit (str (fs/path r "README.md")) (str "# " name "\ninitial\n"))
    (p/shell {:dir r :out :discard :err :discard} "jj" "commit" "-m" (str name ": init"))
    (spit (str (fs/path r "split.zig")) (str/join "\n" (for [i (range 37)] (str "// line " i))))
    (p/shell {:dir r :out :discard :err :discard} "jj" "commit" "-m" (str name ": vertical split"))
    (let [rev (str/trim (:out (p/shell {:dir r :out :string :err :string} "jj" "log" "-r" "@-" "--no-graph" "-T" "change_id.short()")))]
      {:repo r :rev rev})))

(defn- write-wf-journal! [wf-root run-id events]
  (let [d (fs/path wf-root run-id)]
    (fs/create-dirs (fs/path d "evidence"))
    (spit (str (fs/path d "evidence" "verify.md")) "# Verification\nAll passed.\n")
    (spit (str (fs/path d "journal.edn")) (str/join "\n" (map pr-str events)))))

(defn- seed-env! [root]
  (let [super-dir (str (fs/path root "super"))
        conv-dir (str (fs/path root "convs"))
        wf-root (str (fs/path root "wf"))
        repos-dir (str (fs/path root "repos"))
        _ (run! fs/create-dirs [super-dir conv-dir wf-root repos-dir])
        r-jjui (init-jj-repo! repos-dir "jjui")
        r-varv (init-jj-repo! repos-dir "varv")
        r-tern (init-jj-repo! repos-dir "tern")
        r-skal (init-jj-repo! repos-dir "skal")
        now (System/currentTimeMillis)
        ago (fn [mins] (str (java.time.Instant/ofEpochMilli (- now (* mins 60000)))))
        wf-seq (atom 0)
        srv (super/start!
             {:dir super-dir :conversations conv-dir :wf-root wf-root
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
              :sessions super/stub-session-io})
        do! (fn [cmd args]
              (let [r (client/call! super-dir {:command cmd :args args})]
                (when (:error r) (throw (ex-info (str "seed " cmd " failed: " r) r)))
                (:ok r)))]
    (do! :register-router! {:conversation "router"})
    (let [g1 (do! :goal! {:title "jjui: vertical split on wide panes" :done-when "Renders diff on right."})
          g2 (do! :goal! {:title "Phone page works offline" :done-when "Sends on reconnect."})
          g3 (do! :goal! {:title "Popup and editor ergonomics" :done-when "Cmd+I stays sharp."})
          t1 (do! :thread! {:title "cache layout widths" :goal g1})
          w1 (:id (do! :start-worker! {:thread t1 :workflow :quick :project "jjui" :brief "Cache"}))
          _ (do! :finish-worker! {:worker w1 :state-after :done})
          t2 (do! :thread! {:title "split is vertical on wide panes" :goal g1})
          w2 (do! :start-worker! {:thread t2 :workflow :change :project "jjui" :brief "Split"})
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
          t4 (do! :thread! {:title "queue sends while offline" :goal g2})
          _ (do! :start-worker! {:thread t4 :workflow :change :project "varv" :brief "Offline"})
          t5 (do! :thread! {:title "conflict rule" :goal g2})
          w5 (do! :start-worker! {:thread t5 :workflow :change :project "varv" :brief "Conflict"})
          _ (write-wf-journal! wf-root (:wf-run w5) [{:type :start :id (:wf-run w5) :workflow :change :phase :implement :check "true" :at (ago 20)}])
          _ (do! :ask! {:thread t5 :worker (:id w5) :kind :question :stopped true
                        :text "Which draft wins when both sides edited?"
                        :options [{:id "newest" :label "Newest edit wins"} {:id "both" :label "Keep both"}]
                        :recommended "newest"})
          f4 (do! :file-followup! {:goal g2 :project "varv" :after [t4 t5] :title "show queued badge" :why "UX" :brief "Badge" :severity :medium})
          _ (do! :file-followup! {:goal g2 :project "varv" :after [t4 f4 t5] :title "e2e slow phone" :why "E2E" :brief "Test" :severity :medium})
          t7 (do! :thread! {:title "focus-aware popup targeting" :goal g3})
          w7 (:id (do! :start-worker! {:thread t7 :workflow :change :project "tern" :brief "Popup"}))
          _ (super/run! srv :controller
                        {:id "lim-w7" :command :limit-hit!
                         :args {:subject w7 :at (- now 3600000) :until (+ now 7200000) :window :five-hour :text "5-hour limit"}})
          _ (do! :plan-goal! {:title "skal: fast tab completion"
                              :done-when "Tab completes subcommands in <5ms."
                              :items [{:ref "I1" :title "index grammar" :brief "Table" :project "skal" :workflow :quick}
                                      {:ref "I2" :title "fuzzy ranker" :brief "Zig" :project "skal" :workflow :quick}
                                      {:ref "I3" :title "menu widget" :brief "Popup" :after ["I1" "I2"] :project "skal" :workflow :change}]})]
      {:srv srv :super-dir super-dir :conv-dir conv-dir
       :repos {"jjui" (:repo r-jjui) "varv" (:repo r-varv) "tern" (:repo r-tern) "skal" (:repo r-skal)}})))

(defn- run-mode! [port root mode time]
  (let [devtools (hermetic/free-port)
        phone? (= "phone" mode)
        trace (str (fs/path root (str "trace-" mode ".bin")))
        chrome (apply perf/chrome! devtools
                      (when phone?
                        ["--blink-settings=primaryHoverType=1,availableHoverTypes=1,primaryPointerType=2,availablePointerTypes=2"]))]
    (try
      (let [cmd [(bombadil-bin) "browser" "test-external"
                 "--remote-debugger" (str "http://127.0.0.1:" devtools) "--create-target"
                 "--width" (if phone? "390" "1280")
                 "--height" (if phone? "844" "800")
                 "--device-scale-factor" (if phone? "2" "1")
                 "--allow-url" (str "http://127.0.0.1:" port "/*")
                 "--time-limit" (str time "s") "--exit-on-violation"
                 "--output-path" trace "--output-path-overwrite"
                 (str "http://127.0.0.1:" port "/#inbox")
                 (str (fs/path here "bombadil" "agent-page-web.ts"))]
            started (System/currentTimeMillis)
            {:keys [exit out err]} @(apply p/process {:out :string :err :string :in nil} cmd)
            secs (quot (- (System/currentTimeMillis) started) 1000)
            text (str out "\n" err)]
        (spit (str (fs/path root (str "bombadil-" mode ".log"))) text)
        (println (str "=== agent-page-web-bombadil [" mode "] ==="))
        (println (str/join "\n" (take-last 50 (str/split-lines (str/trim text)))))
        (println (format "agent-page-web-bombadil [%s]: exit %d after %d s" mode exit secs))
        exit)
      (finally (perf/stop! chrome)))))

(defn -main [& args]
  (let [{:keys [time mode keep]} (parse args)
        root (str (fs/create-temp-dir {:prefix "varv-ap-web-bombadil-"}))
        e (merge (hermetic/env) (hermetic/dirs root))]
    (with-redefs [sysenv/getenv (fn ([] e) ([k] (get e k)))] ; test-hygiene: ok, hermetic process env isolation
      (let [{:keys [srv super-dir conv-dir repos]} (seed-env! root)
            port (hermetic/free-port)
            h (web/handler conv-dir (constantly login) super-dir (constantly []) (constantly repos))
            stop-http (server/run-server
                       (fn [req]
                         (h (-> req
                                (assoc-in [:headers "tailscale-user-login"] login)
                                (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:"))))))
                       {:ip "127.0.0.1" :port port})
            modes (if (= "both" mode) ["phone" "desktop"] [mode])
            exits (atom [])]
        (try
          (doseq [m modes]
            (swap! exits conj (run-mode! port root m time)))
          (let [ok? (every? zero? @exits)]
            (when (or keep (not ok?)) (println "root:" root))
            (when (and ok? (not keep)) (fs/delete-tree root))
            (System/exit (if ok? 0 1)))
          (finally
            (stop-http)
            (super/stop! srv)))))))
