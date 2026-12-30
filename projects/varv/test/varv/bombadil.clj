(ns varv.bombadil
  "Bombadil drives Tern's varv Inbox in a real terminal (T174, T258). A
  throwaway controller in a temp root churns fake Workers, Tern shows its
  split Inbox, and Bombadil types into that PTY and checks the properties of
  test/bombadil/inbox-tern.ts on every screen.

    bb test:bombadil [--time 120] [--seed N] [--reproduce TRACE] [--keep]

  Nothing here reaches your live stack: HOME and the XDG dirs are a temp root
  (T75) and VARV_ and WF_ session variables are dropped. A failure prints the
  trace file and the seed, and --reproduce replays that trace's keys against
  a fixture churned from the same seed."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [clojure.string :as str]))

(def ^:private here (fs/parent (fs/parent (fs/absolutize *file*))))
(def ^:private checkout hermetic/guix-dir)
(def ^:private inside-var "VARV_BOMBADIL_ROOT")

(defn- parse [args]
  (loop [[a v & more :as args] args
         o {:time 120 :seed (rand-int 1000000) :keep false :rows 40 :columns 100}]
    (case a
      nil o
      "--time" (recur more (assoc o :time (parse-long v)))
      "--seed" (recur more (assoc o :seed (parse-long v)))
      "--reproduce" (recur more (assoc o :reproduce (str (fs/absolutize v))))
      "--keep" (recur (cons v more) (assoc o :keep true))
      (throw (ex-info (str "snabb test:bombadil: unknown argument " a) {})))))

(defn- mem-available-mb []
  (some->> (str/join "\n" (fs/read-all-lines "/proc/meminfo")) (re-find #"MemAvailable:\s+(\d+) kB") second parse-long (#(quot % 1024))))

(defn- bombadil-bin
  []
  (or (some-> (fs/which "bombadil") str)
      (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true :dir checkout}
                                            "guix" "build" "-L" "modules" "-e" "(@ (engstrand packages bombadil) bombadil)")]
        (when-not (zero? exit) (throw (ex-info (str "building bombadil failed: " err) {})))
        (str (fs/path (last (str/split-lines (str/trim out))) "bin" "bombadil")))))

(def ^:private words
  ["alder" "birch" "cedar" "dogwood" "elm" "fir" "ginkgo" "hazel" "ivy" "juniper" "larch" "maple"])

(defn- fixture!
  [root seed log]
  (let [super (requiring-resolve 'varv.super/start!)
        stop (requiring-resolve 'varv.super/stop!)
        call (requiring-resolve 'varv.super.client/call!)
        dir (str (fs/path root ".local" "share" "varv" "super"))
        conversations (str (fs/path root ".local" "share" "varv" "conversations"))
        tokens (atom {})
        c (super {:dir dir :conversations conversations :scan-ms 50
                  :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path root "ws" (str (:thread w) "-" (:generation w))))))
                           :open! (fn [spec] (swap! tokens assoc (:conversation spec) (:token spec)) "buf")
                           :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        rng (java.util.Random. seed)
        pick #(nth % (.nextInt rng (count %)))
        asks (atom 0)
        running (atom true)
        say (fn [& xs] (spit log (str (str/join " " xs) "\n") :append true))
        owner (fn [cmd args] (call dir {:command cmd :args args}))
        token-of (fn [w] (get @tokens (str "super-" w)))
        worker (fn [w cmd args] (call dir {:token (token-of w) :command cmd :args args}))
        live (fn [] (->> (:ok (owner :threads {}))
                         (keep (fn [t] (when (#{:working :waiting} (:execution t)) (:worker t))))
                         (filter token-of) vec))
        new-thread! (fn []
                      (let [rt (owner :thread! {:title (str "Fixture thread about " (pick words))})
                            t (:ok rt)
                            rw (owner :start-worker! {:thread t :workflow :investigation :brief "churn" :repo root})]
                        (say "thread" (pr-str rt) (pr-str rw))))
        ask! (fn [w]
               (let [n (swap! asks inc)
                     text (format "q%03d %s?" n (pick words))]
                 (say "ask" w text (worker w :ask! {:kind :question :text text :stopped (.nextBoolean rng)
                                                    :options [{:id "y" :label "Yes"} {:id "n" :label "No"}]
                                                    :recommended "y"}))))
        take-mail! (fn []
                     (doseq [f (fs/glob conversations "super-W*/mailbox/*.json")] (fs/delete-if-exists f)))
        tick! (fn []
                (take-mail!)
                (let [ws (live) r (.nextInt rng 10)]
                  (cond (or (< (count ws) 3) (and (< (count ws) 6) (< r 2))) (new-thread!)
                        (< r 6) (ask! (pick ws))
                        (< r 8) (let [w (pick ws)] (say "note" w (worker w :note! {:text (str "looking at " (pick words))})))
                        :else (let [w (pick ws)] (say "finish" w (worker w :finish-worker! {:state-after :done :reason "fixture" :followups []}))))))
        churn (doto (Thread. #(do (dotimes [_ 3] (try (tick!) (catch Exception e (say "error" (ex-message e)))))
                                  (while @running
                                    (try (tick!) (catch Exception e (say "error" (ex-message e))))
                                    (Thread/sleep (+ 800 (.nextInt rng 1700))))))
                (.setDaemon true) (.start))]
    (fn []
      (reset! running false)
      (.join churn 5000)
      (stop c))))

(defn- trace-keys
  [trace]
  (when (fs/exists? trace)
    (let [proc (p/process {:out :stream :err :string} (System/getenv "VARV_BOMBADIL_BIN") "trace" "--json" trace)]
      (with-open [r (clojure.java.io/reader (:out proc))]
        (mapv (fn [line] (second (re-find #"\"action\":\{\"TypeText\":\{\"text\":\"((?:[^\"\\]|\\.)*)\"" line)))
              (line-seq r))))))

(defn- key-name [k]
  (case k
    nil nil "\\u000e" "C-n" "\\u0003\\u0003" "C-c C-c" "\\u001b" "ESC" "\\u0007" "C-g" "\\t" "TAB" " " "SPC"
    "\\u0015" "C-u" "\\u0004" "C-d" "\\u0006" "C-f" "\\u0002" "C-b" "\\u0017k" "C-w k" "\\u0017j" "C-w j"
    "\\u001b[5~" "PgUp" "\\u001b[6~" "PgDn" "\\u001e" "WAIT" "\\u001bk" "M-k" "\\u001bj" "M-j"
    "\\u0003i" "C-c i" "\\u0003r" "C-c r" "\\r" "RET"
    (if (re-matches #"[a-z]{3,7}" k) "word" k)))

(defn- write-tern-init! [root]
  (let [cfg (fs/path root ".config" "tern")
        tern-clj (fs/path checkout "projects" "tern" "src" "clj" "tern")]
    (when (fs/exists? (fs/path tern-clj "mod" "varv.clj"))
      (fs/create-dirs cfg)
      (spit (str (fs/path cfg "init.clj"))
            (str "(load-file \"" (fs/path tern-clj "doc.clj") "\")\n"
                 "(load-file \"" (fs/path tern-clj "varv" "view.clj") "\")\n"
                 "(load-file \"" (fs/path tern-clj "mod" "varv.clj") "\")\n"
                 "(tern.mod.varv/bind-keys!)\n"
                 "(tern.api/add-hook! :after-command :tern.mod.varv/follow #(tern.api/post! tern.mod.varv/follow-list!))\n"
                 "(tern.api/every! :tern.mod.varv/follow 150 #(do (tern.mod.varv/follow-list!) (tern.mod.varv/tell-selection!) (tern.mod.varv/rewrap!)))\n")))))

(defn- run-bombadil! [{:keys [time seed reproduce keep rows columns]} root]
  (let [log (str (fs/path root "fixture.log"))
        trace (str (fs/path root "trace.bin"))
        _ (write-tern-init! root)
        stop (fixture! root seed log)]
    (try
      (let [cmd (concat [(System/getenv "VARV_BOMBADIL_BIN") "terminal" "test"
                         "--specification" (str (fs/path here "bombadil" "inbox-tern.ts"))
                         "--time-limit" (str time "s") "--exit-on-violation"
                         "--columns" (str columns) "--rows" (str rows)
                         "--quiescence-timeout-ms" "100"
                         "--output-path" trace "--output-path-overwrite"]
                        (when reproduce ["--reproduce" reproduce])
                        ["--" "timeout" (str (+ time 60)) "env" "TERN_VARV=inbox" "TERN_VARV_PANES=0" (System/getenv "VARV_BOMBADIL_TERN")])
            started (System/currentTimeMillis)
            {:keys [exit out err]} @(apply p/process {:out :string :err :string :in nil} cmd)
            secs (quot (- (System/currentTimeMillis) started) 1000)
            text (str out "\n" err)
            _ (spit (str (fs/path root "bombadil.log")) text)
            keys (trace-keys trace)]
        (println (str/join "\n" (take-last 120 (remove #(str/includes? % "\u001b[") (str/split-lines (str/trim text))))))
        (println (format "bombadil: exit %d after %d s, %s states, seed %d" exit secs (or (count keys) "?") seed))
        (println "keys:" (->> (frequencies (clojure.core/keep key-name keys))
                              (sort-by (comp - val)) (map (fn [[k n]] (str k " " n))) (str/join ", ")))
        (when (or keep (not (zero? exit)))
          (println "fixture log:" log)
          (println "trace:" trace))
        (when-not (zero? exit)
          (println (str "reproduce: snabb test:bombadil --seed " seed " --reproduce " trace " --keep")))
        exit)
      (finally (stop)))))

(defn- outside!
  [args]
  (let [o (parse args)
        need 1024
        available (mem-available-mb)
        _ (when (and available (< available need))
            (binding [*out* *err*] (println "snabb test:bombadil: only" available "MB available of" need "needed; wait for other checks"))
            (System/exit 75))
        root (str (fs/create-temp-dir {:prefix "varv-bombadil"}))
        home (System/getProperty "user.home")
        sqlite (str (fs/path home ".guix-home/profile/lib/libsqlite3.so.0"))
        env (merge (hermetic/env)
                   (hermetic/dirs root)
                   {inside-var root
                    "TERM" "xterm-256color"
                    "VARV_BOMBADIL_SEED" (str (:seed o))
                    "VARV_BOMBADIL_BIN" (bombadil-bin)
                    "VARV_BOMBADIL_TERN" (or (System/getenv "VARV_BOMBADIL_TERN") ((requiring-resolve 'varv.tern-e2e/tern-bin)) "tern")
                    "TERN_VARV_SRC" (str (fs/path hermetic/varv-dir "src"))
                    "PATH" (str (fs/path home ".guix-home/profile/bin") ":" (System/getenv "PATH"))}
                   (when (fs/exists? sqlite) {"VARV_SQLITE_LIB" sqlite})
                   (when (System/getenv "VARV_HEAVY_SLOT") {"VARV_HEAVY_SLOT" (System/getenv "VARV_HEAVY_SLOT")}))]
    (println "snabb test:bombadil: root" root "seed" (:seed o))
    (apply p/exec {:env env :dir (str here "/..")}
           "snabb" "--config" (str (fs/path here ".." "bb.edn")) (str "-Duser.home=" root)
           (str "-Djava.io.tmpdir=" root) "-m" "varv.bombadil"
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
        (throw (ex-info (str k " leaked into isolated bombadil process") {}))))
    (let [exit (run-bombadil! o root)]
      (when (and (zero? exit) (not (:keep o))) (fs/delete-tree root))
      (System/exit (if (zero? exit) 0 1)))))

(defn -main [& args]
  (if (System/getenv inside-var) (inside! args) (outside! args)))

(defn -main-args [args] (apply -main args))
