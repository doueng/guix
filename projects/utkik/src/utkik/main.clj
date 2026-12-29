(ns utkik.main
  "CLI and interactive Terminal Desk for `utkik` — one Z3-verified Super-Agent Desk
   unifying agy, claude, varv, pi, and replay providers."
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [utkik.client :as client]
            [utkik.core :as core]
            [utkik.lanes :as lanes]
            [utkik.model :as model]
            [utkik.server :as server]
            [utkik.signal :as sig])
  (:import [java.io BufferedReader InputStreamReader]))

(def usage
  "utkik — one Super-Agent Desk for agy, claude, varv, pi, and replay

usage:
  utkik serve [--port N] [--data DIR] [--provider P]
                                            run HTTP + SSE daemon + Web UI
  utkik desk [--data DIR] [--provider P]    interactive Terminal Desk (embedded server)
  utkik inbox [--data DIR] [--repl]         open the two-window Super-Agent Desk in Tern
  utkik ask TEXT...                         send a natural-language message to the Desk
  utkik status                              fleet & policy overview
  utkik list [--source S] [--all]           list active missions (one row per intent)
  utkik show M1                             inspect a mission's runs, gate, queue, timeline
  utkik steer M1 TEXT...                    steer (or honestly queue) on M1
  utkik approve M1 [TEXT...]                one-move Z3-gated approval on M1
  utkik cancel M1                           immediately stop M1 (preempts slow providers)
  utkik mode off|observe|auto               switch inferred-signal accept mode
  utkik freeze | unfreeze                   freeze or unfreeze autonomous loops
  utkik loop run|list|stats                 run or inspect idea-forge v0 loop & scorecard
  utkik policy                              show policy mode and default providers
  utkik ingest [--source S] [--inferred] [--project P] [--severity S] ... TEXT
                                            ingest explicit or inferred trigger via Z3 policy gate
  utkik sync                                pull read-only snapshot from live agy/varv sensors
  utkik signals                             show recent causal Signal trace")

(def ^:private ansi-reset "\u001b[0m")
(def ^:private ansi-bold "\u001b[1m")
(def ^:private ansi-dim "\u001b[2m")
(def ^:private ansi-cyan "\u001b[36m")
(def ^:private ansi-green "\u001b[32m")
(def ^:private ansi-yellow "\u001b[33m")
(def ^:private ansi-red "\u001b[31m")

(defn- glyph [att]
  (case (keyword att)
    :needs-you (str ansi-yellow "●" ansi-reset)
    :stuck (str ansi-red "✖" ansi-reset)
    :working (str ansi-cyan "◐" ansi-reset)
    :quiet (str ansi-green "✓" ansi-reset)
    (str ansi-dim "▪" ansi-reset)))

(defn format-missions [missions]
  (if (empty? missions)
    "No missions yet. Just type what you want done."
    (str/join
     "\n"
     (for [m missions]
       (let [last-r (last (:runs m))
             ptag (if last-r (str "[" (name (keyword (:provider last-r))) "]") "[—]")
             q-cnt (count (:queue m))
             gate (:gate m)
             g-str (when (and gate (= "open" (name (keyword (:state gate)))))
                     (str "  " ansi-yellow "<- " (name (keyword (:kind gate))) ": " (:title gate) ansi-reset))]
         (format "  %s %-4s %-10s %-17s %s%s%s"
                 (glyph (:attention m))
                 (:id m)
                 ptag
                 (name (keyword (:phase m)))
                 (model/sanitize-mission-title (:title m))
                 (if (pos? q-cnt) (str " " ansi-dim "(+" q-cnt " queued)" ansi-reset) "")
                 (or g-str "")))))))

(defn format-mission-detail [m]
  (if-not m
    "Mission not found."
    (let [gate (:gate m)]
      (str/join
       "\n"
       (concat
        [(str ansi-bold (:id m) ansi-reset "  " (glyph (:attention m)) " " (:title m))
         (str ansi-dim "phase=" (name (keyword (:phase m)))
              "  runs=" (count (:runs m))
              "  queued=" (count (:queue m))
              (when (:project m) (str "  project=" (:project m)))
              ansi-reset)]
        (when (and gate (= "open" (name (keyword (:state gate)))))
          ["" (str ansi-yellow "OPEN GATE [" (name (keyword (:kind gate))) " v" (:version gate) "] " (:title gate) ansi-reset)
           (when (:details gate) (str "  " (:details gate)))
           (when (:spec gate) (str "  --- Plan ---\n  " (str/replace (:spec gate) "\n" "\n  ")))
           (when (seq (:options gate))
             (str "  Options: " (str/join " | " (map-indexed #(str (inc %1) ". " %2) (:options gate)))))])
        (when (seq (:runs m))
          (concat ["" (str ansi-bold "RUNS" ansi-reset)]
                  (for [r (:runs m)]
                    (str (format "  %-4s [%-6s · %-11s] %-9s %s"
                                 (:id r) (name (keyword (:provider r))) (name (keyword (:role r)))
                                 (name (keyword (:status r)))
                                 (or (:external-ref r) ""))
                         (when-not (str/blank? (str (:output r)))
                           (str "\n       " (str/replace (str/trim (str (:output r))) "\n" "\n       ")))
                         (when (:error r) (str "\n       " ansi-red "ERR: " (:error r) ansi-reset))))))
        (when (seq (:queue m))
          (concat ["" (str ansi-bold "QUEUED FOLLOW-UPS" ansi-reset)]
                  (for [q (:queue m)] (str "  · " (:text q)))))
        (when (seq (:timeline m))
          (concat ["" (str ansi-bold "TIMELINE" ansi-reset)]
                  (for [t (take-last 12 (:timeline m))]
                    (str "  " ansi-dim (name (keyword (:from t))) ansi-reset "  " (:text t))))))))))

(defn- format-banner [st url]
  (let [c (:counts st)
        p (:policy st)]
    (str ansi-bold "utkik" ansi-reset
         "  " (if (core/native-available?) (str ansi-green "Z3-Zig" ansi-reset) (str ansi-yellow "ref" ansi-reset))
         "  ● " (:needs-you c) " need you · ✖ " (:stuck c) " stuck · ◐ " (:working c) " working · ✓ " (:quiet c) " quiet"
         "  " ansi-dim "[mode:" (name (keyword (:accept-mode p)))
         " default:" (name (keyword (:default-provider p)))
         (when url (str " web:" url)) "]" ansi-reset)))

(defn run-desk-repl!
  [opts]
  (let [srv (server/start! {:data-dir (:data opts)
                            :port (or (:port opts) 0)
                            :initial-provider (:provider opts)})
        engine (:engine srv)
        out-lock (Object.)
        print-line! (fn [s] (locking out-lock (println s) (flush)))]
    (try
      (lanes/subscribe! engine :repl
                        (fn [{:keys [signal-type reply]}]
                          (when (and (string? reply)
                                     (contains? #{:run/settled :run/failed :sensor/fleet-sync} signal-type))
                            (print-line! (str "\n" ansi-cyan "↳ " ansi-reset reply))
                            (locking out-lock (print "you> ") (flush)))))
      (let [st0 {:counts (model/fleet-counts @(:state engine)) :policy (:policy @(:state engine))}]
        (print-line! (format-banner st0 (:url srv)))
        (print-line! (str ansi-dim "Talk naturally to your one Super-Agent. Commands: /status /missions /open M1 /sync /fleet /signals /help /quit" ansi-reset)))
      (let [rdr (BufferedReader. (InputStreamReader. System/in "UTF-8"))]
        (loop []
          (locking out-lock (print "you> ") (flush))
          (when-let [raw (.readLine rdr)]
            (let [line (str/trim raw)]
              (cond
                (str/blank? line) (recur)
                (contains? #{"/quit" "/q" "quit" "exit"} (str/lower-case line))
                (print-line! "Goodbye.")

                (= "/help" line)
                (do (print-line!
                     (str "Talk naturally:\n"
                          "  \"status\" / \"what's stuck?\"        -> instant Desk ops (zero missions spawned)\n"
                          "  \"restart all stuck\"               -> retries every failed Mission\n"
                          "  \"design then build <task>\"        -> 1 Mission: Architect Run -> Approval Gate -> Impl Run\n"
                          "  \"@claude <task>\" / \"@agy <task>\"  -> direct Mission on chosen provider\n"
                          "  \"M1 also check resize\"            -> live steer (or honest queue if provider lacks steer)\n"
                          "  \"show M1\" / \"approve M1\" / \"cancel M1\"\n"
                          "Slash shortcuts:\n"
                          "  /status  /missions  /open M1  /sync  /fleet  /signals  /anomaly <title>  /quit"))
                    (recur))

                (= "/status" line)
                (let [st @(:state engine)]
                  (print-line! (format-banner {:counts (model/fleet-counts st) :policy (:policy st)} (:url srv)))
                  (print-line! (format-missions (model/sorted-missions st)))
                  (recur))

                (= "/missions" line)
                (do (print-line! (format-missions (model/sorted-missions @(:state engine) {:include-archived true})))
                    (recur))

                (str/starts-with? line "/open ")
                (let [mid (str/upper-case (str/trim (subs line 6)))
                      m (get-in @(:state engine) [:missions mid])]
                  (print-line! (format-mission-detail (when m (merge m (model/mission-attention m)))))
                  (recur))

                (= "/sync" line)
                (do (let [res (lanes/dispatch-signal! engine (sig/make-signal {:type :sensor/request-sync :source :desk :actor :owner}))]
                      (print-line! (str ansi-green "│ " ansi-reset (:reply res))))
                    (recur))

                (= "/fleet" line)
                (let [snap (:fleet-snapshot (server/snapshot engine))]
                  (if-not (or (:updated-at snap) (seq (:agy snap)) (seq (:varv snap)))
                    (print-line! "No external fleet snapshot yet. Run /sync first.")
                    (print-line!
                     (str/join "\n"
                               (concat [(format "External Fleet Snapshot (agy:%d varv:%d)" (count (:agy snap)) (count (:varv snap)))]
                                       (for [item (take 14 (concat (:agy snap) (:varv snap)))]
                                         (format "  %-10s [%-5s] %-8s %s" (:handle item) (:source item) (:status item) (:title item)))))))
                  (recur))

                (= "/signals" line)
                (let [sigs (take-last 15 (:signals @(:state engine)))]
                  (print-line! (if (seq sigs) (str/join "\n" (map sig/summarize sigs)) "No signals yet."))
                  (recur))

                (str/starts-with? line "/anomaly ")
                (let [title (str/trim (subs line 9))]
                  (try
                    (let [res (lanes/dispatch-signal! engine (sig/make-signal {:type :sensor/anomaly :source :obs :actor :system :explicit? false
                                                                               :data {:title title :severity :high :details "Simulated obs anomaly"}}))]
                      (print-line! (str ansi-green "│ " ansi-reset (:reply res))))
                    (catch Throwable e (print-line! (str ansi-red "err: " (ex-message e) ansi-reset))))
                  (recur))

                :else
                (do
                  (try
                    (let [res (lanes/dispatch-signal! engine (sig/make-signal {:type :desk/message :source :desk :actor :owner :data {:text line}}))]
                      (doseq [l (str/split-lines (str (:reply res)))]
                        (print-line! (str ansi-green "│ " ansi-reset l))))
                    (catch Throwable e
                      (print-line! (str ansi-red "utkik error: " (ex-message e) ansi-reset))))
                  (recur)))))))
      (finally
        ((:stop! srv))))))

(defn- desktop-lib []
  (or (System/getenv "UTKIK_DESKTOP_LIB")
      (let [root (System/getProperty "utkik.root")
            cands [(when root (str (fs/path (fs/parent (fs/parent root)) "desktop" "lib")))
                   (str (fs/path (System/getProperty "user.home") "guix" "desktop" "lib"))]]
        (first (filter #(and % (fs/exists? (fs/path % "resume.clj"))) cands)))))

(defn inbox! [{:keys [data]}]
  (let [tern-bin (or (not-empty (System/getenv "UTKIK_TERN_BIN")) "tern")
        env (cond-> (assoc (into {} (System/getenv)) "TERN_UTKIK" "inbox")
              data (assoc "UTKIK_DATA_DIR" (str data)))]
    (if-let [lib (desktop-lib)]
      (do (classpath/add-classpath lib)
          ((requiring-resolve 'resume/exec!) {:argv [tern-bin] :env env :report {:argv ["utkik" "inbox"]} :arg0 "utkik"}))
      (proc/exec {:env env} tern-bin))))

(defn- parse-flags [args]
  (let [val-flags #{"--data" "--port" "--provider" "--url" "--source" "--actor" "--project"
                    "--severity" "--signature" "--evidence" "--fix" "--id" "--title" "--attachment"}]
    (loop [[x & more] args opts {} pos []]
      (cond
        (nil? x) [opts pos]
        (= "--all" x) (recur more (assoc opts :all true) pos)
        (= "--inferred" x) (recur more (assoc opts :inferred true) pos)
        (= "--async" x) (recur more (assoc opts :async true) pos)
        (= "--repl" x) (recur more (assoc opts :repl true) pos)
        (val-flags x) (let [k (keyword (subs x 2))]
                        (recur (rest more) (assoc opts k (first more)) pos))
        :else (recur more opts (conj pos x))))))

(defn -main [& args]
  (let [[opts pos] (parse-flags args)
        [cmd & rest-pos] pos
        copts {:dir (:data opts) :url (:url opts)}]
    (try
      (case (or cmd "help")
        ("help" "-h" "--help") (println usage)

        "desk" (run-desk-repl! (cond-> opts (:port opts) (update :port parse-long)))

        "inbox" (if (:repl opts)
                  (run-desk-repl! (cond-> opts (:port opts) (update :port parse-long)))
                  (inbox! opts))

        "serve"
        (let [srv (server/start! {:data-dir (:data opts)
                                  :port (or (some-> (:port opts) parse-long) 0)
                                  :initial-provider (:provider opts)})]
          (println (format "utkik serving %s at %s (core=%s)"
                           (:data-dir srv) (:url srv)
                           (if (core/native-available?) "Z3-Zig" "ref")))
          (flush)
          (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (:stop! srv)))
          @(promise))

        "status"
        (let [st (client/get-json "/api/state" copts)]
          (println (format-banner st (:url (client/endpoint (:data opts)))))
          (println (format-missions (remove #(= "archived" (name (keyword (:attention %)))) (:missions st)))))

        "list"
        (let [st (client/get-json "/api/state" copts)
              src (:source opts)]
          (cond
            (= "agy" src)
            (doseq [item (get-in st [:fleet-snapshot :agy])]
              (println (format "  %-10s %-6s %-8s %s" (:handle item) "agy" (:status item) (:title item))))
            (= "varv" src)
            (doseq [item (get-in st [:fleet-snapshot :varv])]
              (println (format "  %-10s %-6s %-8s %s" (:handle item) "varv" (:status item) (:title item))))
            :else
            (let [ms (if (:all opts) (:missions st)
                         (remove #(= "archived" (name (keyword (:attention %)))) (:missions st)))]
              (println (format-missions ms)))))

        "show"
        (let [mid (str/upper-case (str (first rest-pos)))
              st (client/get-json "/api/state" copts)
              m (some #(when (= mid (:id %)) %) (:missions st))]
          (println (format-mission-detail m)))

        "ask"
        (let [r (client/post-json "/api/desk" {:text (str/join " " rest-pos) :source "cli" :project (:project opts)} copts)]
          (println (:reply r)))

        "ingest"
        (let [txt (str/join " " rest-pos)
              r (client/post-json "/api/cmd"
                                  {:command "ingest!"
                                   :args (cond-> {:text txt
                                                  :source (or (:source opts) (if (:inferred opts) "obs" "cli"))
                                                  :kind (if (:inferred opts) "inferred" "explicit")}
                                           (:actor opts) (assoc :actor (:actor opts))
                                           (:project opts) (assoc :project (:project opts))
                                           (:severity opts) (assoc :severity (:severity opts))
                                           (:title opts) (assoc :title (:title opts)))}
                                  copts)]
          (prn (:ok r)))

        "steer"
        (let [[mid & txt] rest-pos
              r (client/post-json "/api/signal" {:type "mission/steer" :source "cli"
                                                 :subject (str/upper-case (str mid))
                                                 :data {:text (str/join " " txt)}} copts)]
          (println (:reply r)))

        "approve"
        (let [[mid & txt] rest-pos
              r (client/post-json "/api/signal" {:type "gate/resolve" :source "cli"
                                                 :subject (str/upper-case (str mid))
                                                 :data {:action "approve" :text (str/join " " txt)}} copts)]
          (println (:reply r)))

        "cancel"
        (let [mid (str/upper-case (str (first rest-pos)))
              r (client/post-json "/api/signal" {:type "mission/cancel" :source "cli" :subject mid} copts)]
          (println (:reply r)))

        "mode"
        (let [r (client/post-json "/api/signal" {:type "policy/set-mode" :source "cli" :data {:mode (first rest-pos)}} copts)]
          (println (:reply r)))

        "freeze"
        (let [r (client/post-json "/api/signal" {:type "policy/set-frozen" :source "cli" :data {:frozen true}} copts)]
          (println (:reply r)))

        "unfreeze"
        (let [r (client/post-json "/api/signal" {:type "policy/set-frozen" :source "cli" :data {:frozen false}} copts)]
          (println (:reply r)))

        "loop"
        (let [[sub & more] rest-pos]
          (case (or sub "list")
            "run"
            (let [r (client/post-json "/api/loops/run"
                                      (cond-> {:loop_kind (or (first more) "idea-forge")
                                               :source (or (:source opts) (if (:inferred opts) "second-brain" "cli"))
                                               :explicit (not (:inferred opts))}
                                        (:provider opts) (assoc :backend (:provider opts))
                                        (:title opts) (assoc :title (:title opts)))
                                      copts)]
              (println (:reply r)))
            "stats"
            (let [{:keys [scorecard frozen]} (client/get-json "/api/loops" copts)]
              (println (format "Loops: total=%d  pitched=%d  dropped=%d  retry-exhausted=%d  frozen-stopped=%d  failed=%d"
                               (:total scorecard 0) (:pitched scorecard 0) (:dropped scorecard 0)
                               (:retry-exhausted scorecard 0) (:frozen-stopped scorecard 0) (:failed scorecard 0)))
              (println (format "Gates: accepted=%d  parked=%d  dismissed=%d  acceptance=%s  today=%d/%d  frozen=%s"
                               (:gate-accepted scorecard 0) (:gate-parked scorecard 0) (:gate-dismissed scorecard 0)
                               (if-let [ar (:acceptance-rate scorecard)] (format "%.0f%%" (* 100.0 (double ar))) "n/a")
                               (:today-count scorecard 0) (:daily-cap scorecard 12) (boolean frozen))))
            (let [{:keys [loops]} (client/get-json "/api/loops" copts)]
              (if (empty? loops)
                (println "No loop runs yet. Run `utkik loop run idea-forge`.")
                (doseq [l loops]
                  (println (format "  %-4s %-11s %-13s steps=%d active=%dms %s"
                                   (:id l) (:kind l) (:status l) (count (:steps l))
                                   (long (or (:active-ms l) 0))
                                   (or (:pitch-title l) (:reason l) (:title l) ""))))))))

        "policy"
        (let [p (client/get-json "/api/policy" copts)]
          (println (format "accept-mode=%s  frozen=%s  daily-cap=%s  default=%s  architect=%s  implementer=%s"
                           (:accept-mode p) (boolean (:frozen p)) (:daily-loop-cap p)
                           (:default-provider p) (:architect-provider p) (:implementer-provider p))))

        "sync"
        (let [r (client/post-json "/api/signal" {:type "sensor/request-sync" :source "cli"} copts)]
          (println (:reply r)))

        "signals"
        (let [st (client/get-json "/api/state" copts)]
          (doseq [s (:signals st)]
            (println (sig/summarize (update s :type keyword)))))

        (do (binding [*out* *err*] (println (str "utkik: unknown command " cmd "\n" usage)))
            (System/exit 1)))
      (catch clojure.lang.ExceptionInfo e
        (binding [*out* *err*] (println (ex-message e)))
        (System/exit (or (:exit (ex-data e)) 1))))))
