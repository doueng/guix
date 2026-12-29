#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[builder] '[checkouts] '[obs.span :as span] '[survivors])

(defn env [k default] (let [v (System/getenv k)] (if (str/blank? v) default v)))

(def home (System/getProperty "user.home"))
(def guix (env "GUIX" (str home "/.config/guix/current/bin/guix")))
(def snabb (env "BB" (str home "/.guix-home/profile/bin/snabb")))
(def config (env "CONFIG" "desktop/system.scm"))
(def home-config (env "HOME_CONFIG" "desktop/home.scm"))
(def modules (env "MODULES" "modules"))
(def jobs (env "JOBS" nil))
(def force? (some? (env "FORCE" nil)))
(def mode (keyword (env "MODE" "both")))
(def user-name (System/getProperty "user.name"))
(def state-dir (str home "/.local/state/guix-switch"))
(def cache-root (str (env "XDG_CACHE_HOME" (str home "/.cache")) "/guix-switch"))
(def lock-file (str cache-root "/lock"))
(def roots-dir (str cache-root "/roots"))
(def snapshot-dir (str cache-root "/snapshot"))
(def skip-sources? (some? (env "SKIP_SOURCES" nil)))
(def skip-pin-sync? (some? (env "SKIP_PIN_SYNC" nil)))
(def projects-dir (env "CHECKOUTS_PROJECTS" (str home "/projects")))
(def biogate-bin (env "BIOGATE" "/run/current-system/profile/bin/biogate"))
(def use-sudo? (some? (env "USE_SUDO" nil)))
(def skip-kaj-smoke? (some? (env "SKIP_KAJ_SMOKE" nil)))

(defn biogate-ready?
  []
  (and (not use-sudo?)
       (fs/executable? biogate-bin)
       (fs/exists? "/run/biogate/req.sock")
       (fs/exists? "/run/biogate/pubkey")
       (fs/exists? "/run/cap-execd/socket")))

(def trace (span/new-id))
(def root-id (span/new-id))
(def span-name (case mode :system "make-system" :home "make-home" "make-switch"))
(def failed-step (atom nil))

(defn step
  [name f]
  (span/step! span-name name)
  (let [start (System/currentTimeMillis) t0 (System/nanoTime)
        done (fn [status attrs]
               (let [ms (quot (- (System/nanoTime) t0) 1000000)]
                 (span/record! (str "switch." name) start ms
                               {:status status :trace trace :parent root-id :attrs attrs})
                 (binding [*out* *err*] (println (format "switch: %s %.1f s" name (/ ms 1000.0))))))]
    (try (let [r (f)] (done "ok" (when (map? r) (select-keys r [:skipped :system]))) r)
         (catch Throwable e
           (swap! failed-step #(or % name))
           (done "error" (cond-> {:error (ex-message e)} (:exit (ex-data e)) (assoc :exit (:exit (ex-data e)))))
           (throw e)))))

(defn die [& msg]
  (throw (ex-info (str/join " " msg) {:die true})))

(defn sh!
  [opts & argv]
  (let [{:keys [exit]} @(apply p/process (merge {:inherit true} opts) (map str argv))]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " argv) " failed with exit " exit) {:die true :exit exit})))))

(defn out!
  [opts & argv]
  (let [{:keys [exit out]} @(apply p/process (merge {:out :string :err :inherit :in :inherit} opts) (map str argv))]
    (when-not (zero? exit) (die (str/join " " argv) "failed with exit" exit))
    (str/trim out)))

(def skipped-names
  #{".jj" ".jj-workspaces" ".git" ".zig-cache" "zig-out" "node_modules" "target" ".cpcache" "__pycache__"})

(defn dev-overrides
  [modules-dir env]
  (into (sorted-map)
        (for [f (fs/glob modules-dir "**.scm")
              [_ var] (re-seq #"\(checkout-dir\s+\"([A-Z_]+)\"" (slurp (str f)))
              :let [v (get env var)]
              :when (not (str/blank? v))]
          [var v])))

(defn tree
  [root top-skip]
  (let [dirs (volatile! []) files (volatile! [])]
    (letfn [(walk [d rel]
              (doseq [f (sort (fs/list-dir d))
                      :let [n (str (fs/file-name f)) r (if rel (str rel "/" n) n)]
                      :when (not (or (skipped-names n) (and (nil? rel) (top-skip n))))]
                (if (and (fs/directory? f {:nofollow-links true}))
                  (do (vswap! dirs conj r) (walk f r))
                  (vswap! files conj r))))]
      (walk (fs/path root) nil))
    {:dirs @dirs :files @files}))

(defn copy-tree!
  [src dst top-skip]
  (let [{:keys [dirs files]} (tree src top-skip)]
    (fs/create-dirs dst)
    (doseq [d dirs] (fs/create-dirs (fs/path dst d)))
    (doseq [batch (partition-all 500 files)]
      (apply sh! {:dir src :inherit false :err :inherit}
             "cp" "-a" "--reflink=auto" "--parents" "-t" (str dst) batch))))

(defn snapshot!
  [dir]
  (when (fs/exists? dir) (fs/delete-tree dir))
  (let [repo-copy (str dir "/repo")
        overrides (dev-overrides (str repo "/" modules) (System/getenv))]
    (copy-tree! repo repo-copy #{"local"})
    (doseq [[var dir] overrides]
      (binding [*out* *err*]
        (println (str "switch: " var "=" dir ": building that live checkout, not its pin"))))
    {:repo repo-copy :env overrides}))

(defn fetch-built-pins []
  (try
    (let [{:keys [exit out]} @(apply p/process {:out :string :err :string}
                                     (builder/ssh builder/deploy-key "prebuild" "prebuild" "built-pins"))]
      (when (and (zero? exit) (not (str/blank? out)))
        (let [parsed (checkouts/parse out)]
          (when (seq parsed) parsed))))
    (catch Exception _ nil)))

(defn sync-built-pins!
  "Fetch newest green pins built by guix-builder and batch them into one jj
  change on master before snapshotting/building. Skips gracefully when offline,
  when SKIP_PIN_SYNC=1, or when checkouts.lock has local edits in default@."
  [repo-dir fetch-fn ancestor-fn & [{:keys [skip?]}]]
  (if skip?
    {:status :skipped}
    (if-let [built (fetch-fn)]
      (checkouts/land-for-switch!
       repo-dir
       (fn [ws]
         (let [cur (checkouts/read-lock ws)
               {:keys [pins moved]} (checkouts/merge-built-pins cur built ancestor-fn)]
           (when (seq moved)
             (spit (str ws "/" checkouts/lock-name) (checkouts/render pins))
             (checkouts/describe-moves moved)))))
      {:status :unreachable})))

(defn pins!
  []
  (if (empty? (checkouts/read-lock repo))
    {:status :monorepo :lagging 0}
    (let [res (sync-built-pins! repo fetch-built-pins
                                (fn [name from to] (checkouts/ancestor? (str projects-dir "/" name) from to))
                                {:skip? skip-pin-sync?})]
      (case (:status res)
        :landed (binding [*out* *err*]
                  (println "switch: batched built pins from builder:" (:message res) (str "(" (subs (:commit res) 0 12) ")")))
        :local-edits (binding [*out* *err*]
                       (println "switch: checkouts.lock has local edits; skipping builder pin sync"))
        :multi-head (binding [*out* *err*]
                      (println "switch: repo line has multiple heads; skipping builder pin sync"))
        nil)
      (let [{:keys [out]} @(p/process {:out :string :err :string} snabb (str repo "/desktop/bin/checkouts"))
            lagging (filter #(str/includes? % "line at") (str/split-lines (str out)))]
        (doseq [l lagging] (binding [*out* *err*] (println "switch: pin" (str/replace l #"\s+" " "))))
        (assoc res :lagging (count lagging))))))

(defn channels-current! []
  (let [commits #(sort (re-seq #"\(commit \"[0-9a-f]*\"\)" %))
        pinned (commits (slurp (str repo "/channels.scm")))
        pulled (commits (out! {} guix "describe" "-f" "channels"))]
    (when-not (= pinned pulled)
      (die "channels.scm differs from the pulled Guix; run make pull"))))

(defn real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

(defn drv-output
  [drv]
  (or (second (re-find #"^Derive\(\[\(\"out\",\"([^\"]+)\"" (slurp drv)))
      (die "cannot read the output of" drv)))

;; mcron's hourly guix gc deletes a build that has no root, even while Touch ID or sudo waits for the person.
(defn fresh-root!
  "The GC root path for NAME, with what an earlier switch left there removed: guix refuses an existing link."
  [name]
  (fs/create-dirs roots-dir)
  (doseq [f (fs/list-dir roots-dir)
          :when (re-matches (re-pattern (str name "(-\\d+)?")) (fs/file-name f))]
    (fs/delete f))
  (str roots-dir "/" name))

(defn release-roots!
  [& names]
  (run! fresh-root! names))

(defn keep-sudo!
  []
  (let [stop (promise)]
    (doto (Thread. ^Runnable
                   (fn []
                     (loop []
                       (when (= ::wait (deref stop 60000 ::wait))
                         (try @(p/process {:out :string :err :string} "sudo" "-n" "-v")
                              (catch Exception _ nil))
                         (recur)))))
      (.setDaemon true)
      (.start))
    #(deliver stop true)))

(def sudo-stop (atom nil))

(defn sudo-up-front!
  []
  (when-not @sudo-stop
    (step "ask-sudo"
          (fn []
            (binding [*out* *err*]
              (println "switch: the system changed; sudo asks for your password now, once"))
            (try (sh! {} "sudo" "-v")
                 (catch clojure.lang.ExceptionInfo _
                   (die "sudo did not authenticate; nothing was activated")))
            (reset! sudo-stop (keep-sudo!))))))

(defn sudo!
  [opts & argv]
  (try (apply sh! opts "sudo" "-n" argv)
       (catch clojure.lang.ExceptionInfo e
         (die (ex-message e) "(if sudo's timestamp expired, run it again: the build is cached)"))))

(defn activate?
  [built current latest]
  (not (and (= built current) (= built latest))))

(defn record-verified!
  ([system] (record-verified! "system-verified" system))
  ([filename target]
   (fs/create-dirs state-dir)
   (spit (str state-dir "/" filename) target)))

(defn fonts-fingerprint
  "Fingerprint resolved font directories and fontconfig files so fc-cache -f
  only runs when font packages, fontconfig rules, or cache presence changed."
  ([] (fonts-fingerprint ["/run/current-system/profile/share/fonts"
                          (str home "/.guix-home/profile/share/fonts")
                          "/run/current-system/profile/etc/fonts"
                          (str home "/.config/fontconfig")
                          (str home "/.var/app/com.google.Chrome/config/fontconfig/fonts.conf")]
                         (str (env "XDG_CACHE_HOME" (str home "/.cache")) "/fontconfig")))
  ([paths cache-dir]
   (when (and (fs/directory? cache-dir)
              (seq (fs/glob cache-dir "*.cache-*")))
     (str/join "\n"
               (for [p paths
                     :let [r (real p)]
                     :when r]
                 (str p "=" r ":" (try (.toMillis (fs/last-modified-time r)) (catch Exception _ 0))))))))

;; fontconfig's cache misses newly activated Guix profile dirs until rebuilt.
(defn refresh-fonts!
  []
  (let [fp-file (str state-dir "/fonts-fingerprint")
        fp (fonts-fingerprint)
        saved (when (fs/regular-file? fp-file) (try (str/trim (slurp fp-file)) (catch Exception _ nil)))]
    (if (and (not force?) fp (= fp saved))
      {:skipped true}
      (try
        (sh! {} "/run/current-system/profile/bin/fc-cache" "-f")
        (when-let [after-fp (fonts-fingerprint)]
          (fs/create-dirs state-dir)
          (spit fp-file (str after-fp "\n")))
        {:skipped false}
        (catch Exception e
          (binding [*out* *err*] (println "switch: warning: fc-cache:" (ex-message e))))))))

(defn system-plan!
  [snap snap-modules eval-env]
  (let [snap-config (str snap "/" config)]
    (step "facts"
          #(sh! {:dir snap :extra-env (assoc (dissoc eval-env "GC_FREE_SPACE_DIVISOR")
                                             "HOME" "/var/empty"
                                             "XDG_CACHE_HOME" (env "XDG_CACHE_HOME" (str home "/.cache")))}
                guix "repl" "-L" snap-modules "--" "desktop/system-facts.scm"))
    (let [{:strs [system activate]}
          (step "evaluate" #(->> (out! {:dir snap :extra-env eval-env} guix "repl" "-L" snap-modules "--"
                                       (str repo "/desktop/build/switch/plan.scm") snap-config (fresh-root! "plan"))
                                 str/split-lines
                                 (keep (fn [l] (re-matches #"(system|activate) (/gnu/store/\S+\.drv)" l)))
                                 (into {} (map (fn [[_ k v]] [k v])))))
          _ (when-not (and system activate) (die "plan.scm printed no system and activate derivations"))
          planned (drv-output system)
          activate? (or force? (activate? planned (real "/run/current-system") (real "/var/guix/profiles/system")))]
      (when (and activate? (not (biogate-ready?))) (sudo-up-front!))
      {:drv system :activate-drv activate :planned planned :activate activate?})))

(defn system-build!
  [snap eval-env jobs-flag {:keys [drv activate-drv planned activate]}]
  (let [built (set (str/split-lines
                     (:out (step "build" #(let [s (apply out! {:dir snap :extra-env eval-env}
                                                          (let [root (fresh-root! "build")]
                                                            ;; guix build gives each derivation its own --root; one flag would leave the second unheld.
                                                            (concat [guix "build" (str "--root=" root "-0")] jobs-flag [drv]
                                                                    (when activate [(str "--root=" root "-1") activate-drv]))))]
                                              (println s)
                                              {:out s})))))]
    (when-not (built planned)
      (die "the build made" (str/join " " built) "but the derivation's output is" planned))
    {:system planned :activate (when activate (drv-output activate-drv))}))

(defn activate-via-sudo!
  [program]
  (sudo-up-front!)
  (sudo! {} "rm" "-f" "/boot/efi/m1n1/boot.bin.old" "/boot/efi/m1n1/boot.bin.new")
  (sudo! {} program))

(defn store-hash [path] (subs path 11 43))

(def legacy-cap-execd-refusal "refused: invalid /gnu/store/...-(system|activate-system.scm) path")

(defn activate-via-biogate!
  [program system]
  (binding [*out* *err*]
    (println "switch: activating" system)
    (println "switch: via" program)
    (println (str "switch: the Touch ID prompt must read \"Switch system: " (store-hash program)
                  "\"; if it shows anything else, press Esc"))
    (println "switch: touch the power button to approve"))
  (let [proc (p/process {:in :inherit :err :inherit :out :stream}
                        biogate-bin "exec"
                        "--action" "root_system_switch"
                        "--args" (str program " " system))
        last-line (with-open [r (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))]
                    (reduce (fn [_ l] (println l) l) nil (line-seq r)))
        {:keys [exit]} @proc]
    (cond
      (zero? exit) :ok
      (= 2 exit) (do (binding [*out* *err*]
                       (println "switch: Touch ID did not approve; falling back to sudo (Ctrl-C to cancel)"))
                     (activate-via-sudo! program))
      (= legacy-cap-execd-refusal last-line)
      (do (binding [*out* *err*]
            (println "switch: the running biogate/cap-execd predate system-bound tokens; falling back to sudo")
            (println "switch: run 'sudo herd restart biogate cap-execd' (or reboot) to use Touch ID next time"))
          (activate-via-sudo! program))
      :else (die "system activation via cap-execd failed with exit" exit))))

(defn j313-verify!
  "Run the kernel verifier on a system's j313-schedd (--verify loads without attaching),
  so a rejection fails the switch instead of Shepherd crash-looping and disabling the
  service. Under sudo this runs pre-activation on the built store path; under biogate
  pre-activation is skipped (no sudo timestamp for unactivated paths) and a post-activation
  check runs on /run/current-system via the NOPASSWD sudoers rule."
  [system]
  (let [bin (str system "/profile/bin/j313-schedd")
        {:keys [exit err]} (when (fs/exists? bin) @(p/process {:out :string :err :string} "sudo" "-n" bin "--verify"))]
    (case exit
      nil {:skipped :no-j313-schedd}
      0 {:verified bin}
      78 (die "j313-verify: the kernel verifier rejected" bin "(Shepherd would crash-loop j313-schedd):" err)
      (do (binding [*out* *err*] (println "switch: warning: j313-verify could not run" bin (str "(exit " exit "):") (str/trim err)))
          {:unverified exit}))))

(def restarts-file (env "SWITCH_RESTARTS_FILE" "/run/switch-restarts.edn"))

(defn service-restarts!
  "Wait until the activation's own restarts of old system services are done or
  wait for segel, so the report after it shows how they went. A failed one is
  no failed switch: the system is active, and make status names it."
  []
  (let [end (+ (System/currentTimeMillis) 90000)
        {:keys [state services]}
        (loop []
          (let [{:keys [state] :as r} (try (clojure.edn/read-string (slurp restarts-file)) (catch Exception _ nil))]
            (if (and (= :running state) (< (System/currentTimeMillis) end))
              (do (Thread/sleep 500) (recur)) ; test-hygiene: ok, polls a file root writes
              r)))
        by-result (group-by #(case (val %) "ok" :ok nil :waiting :failed) services)
        names #(str/join ", " (map key %))]
    (binding [*out* *err*]
      (when-let [ok (seq (:ok by-result))] (println "switch: restarted on the new build:" (names ok)))
      (when-let [w (seq (:waiting by-result))]
        (println (str "switch: " (names w) (if (= :waiting state) ": restart by themselves once segel restarts" ": still restarting after 90 s"))))
      (doseq [[name why] (:failed by-result)] (println (str "switch: warning: " name " did not restart: " why))))
    {:restarts (into {} (map (fn [[k v]] [k (count v)])) by-result)}))

(defn system-activate!
  [{:keys [activate]} {:keys [system] program :activate}]
  (if-not activate
    (do (println "switch: the running system is this build; nothing to activate (FORCE=1 activates anyway)")
        (record-verified! "system-verified" system)
        (span/record! "switch.reconfigure" (System/currentTimeMillis) 0
                      {:trace trace :parent root-id :attrs {:skipped true}}))
    (do (if (biogate-ready?)
          (do (binding [*out* *err*]
                (println "switch: skipping pre-activation j313-verify under biogate (no sudo timestamp for unactivated store path); will verify /run/current-system after activation"))
              (span/record! "switch.j313-verify" (System/currentTimeMillis) 0
                            {:trace trace :parent root-id :attrs {:skipped :biogate}}))
          (step "j313-verify" #(j313-verify! system)))
        (step "reconfigure"
          (fn []
            (if (biogate-ready?)
              (activate-via-biogate! program system)
              (activate-via-sudo! program))
            (let [now (real "/run/current-system")]
              (when (not= now system)
                (binding [*out* *err*]
                  (println "switch: warning: the activated system" now "is not the checked build" system))))
            {:system system}))
        (step "service-restarts" service-restarts!)
        (when (biogate-ready?) (step "j313-verify-post" #(j313-verify! "/run/current-system")))
        true)))

(defn home-build!
  [snap snap-modules eval-env jobs-flag]
  (let [snap-home (str snap "/" home-config)
        built-home (:home (step "home-build" #(let [h (apply out! {:dir snap :extra-env eval-env}
                                                             (concat [guix "home" "build"] jobs-flag ["-L" snap-modules snap-home]))]
                                                (sh! {} guix "repl" "--" (str repo "/desktop/build/switch/hold.scm") (fresh-root! "home") h)
                                                (println h)
                                                {:home h})))]
    (step "home-check" #(sh! {} snabb (str repo "/desktop/build/home/check-shepherd.bb") built-home))
    built-home))

(defn home-activate!
  [built-home]
  (let [home-profile (str "/var/guix/profiles/per-user/" user-name "/guix-home")
        activated? (if (and (not force?)
                            (not (activate? built-home (real (str home "/.guix-home")) (real home-profile))))
                     (do (println "switch: the active Home is this build; nothing to activate (FORCE=1 activates anyway)")
                         (record-verified! "home-verified" built-home)
                         (span/record! "switch.home-reconfigure" (System/currentTimeMillis) 0
                                       {:trace trace :parent root-id :attrs {:skipped true}})
                         false)
                     (do (step "home-reconfigure"
                           (fn []
                             (sh! {} guix "repl" "--" (str repo "/desktop/build/switch/activate-home.scm") home-profile built-home)
                             {:home built-home}))
                         true))]
    (step "stow" #(sh! {} snabb (str repo "/desktop/stow-home")))
    activated?))

(defn kaj-smoke!
  "Before activating, the kaj and segel about to be installed must open a Kaj pane window
  (desktop/build/kaj/launch-smoke.bb, a headless segel in a scratch runtime dir)."
  [system built-home]
  (let [kaj (str (or built-home (str home "/.guix-home")) "/profile/bin/kaj")
        segel (str (or system "/run/current-system") "/profile/bin/segel")]
    (cond
      skip-kaj-smoke? {:skipped true}
      (not (and (fs/exists? kaj) (fs/exists? segel))) (die "kaj-smoke: the build has no" (if (fs/exists? kaj) segel kaj) "(SKIP_KAJ_SMOKE=1 to switch anyway)")
      :else (sh! {} snabb (str repo "/desktop/build/kaj/launch-smoke.bb") "--kaj" kaj "--segel" segel))))

(defn source-status
  [url]
  (let [req (fn [method headers]
              (:status (http/request {:uri url :method method :headers headers :throw false
                                      :timeout 20000 :client (http/client {:follow-redirects :normal})})))]
    (try (let [s (req :head {})]
           (if (#{403 405 501} s) (req :get {"Range" "bytes=0-0"}) s))
         (catch Exception _ :error))))

(defn missing-sources
  [lines status-of]
  (->> lines
       (keep #(let [[name url cached] (str/split % #"\t" 3)]
                (when (and url (not= cached "cached")) [name url])))
       (pmap (fn [[name url]] [name url (status-of url)]))
       (filter (fn [[_ _ s]] (#{404 410} s)))
       vec))

(defn sources!
  [snap snap-modules eval-env]
  (if skip-sources?
    {:checked 0 :skipped true}
    (let [lines (str/split-lines (out! {:dir snap :extra-env eval-env} guix "repl" "-L" snap-modules "--"
                                       (str repo "/desktop/build/switch/sources.scm") snap-modules))
          missing (missing-sources lines source-status)]
      (when (seq missing)
        (doseq [[name url status] missing]
          (binding [*out* *err*] (println (str "switch: " name ": " url " answers " status))))
        (die "source URLs are gone (above); fix their versions before switching"))
      {:checked (count lines)})))

(defn both
  [f g]
  (let [later (future (g))
        now (try (f)
                 (catch Throwable e
                   (let [g-err (try @later nil
                                    (catch java.util.concurrent.ExecutionException ge (.getCause ge))
                                    (catch Throwable ge ge))]
                     (when g-err
                       (binding [*out* *err*] (println "switch: parallel step also failed:" (ex-message g-err))))
                     (throw e))))]
    [now (try @later (catch java.util.concurrent.ExecutionException e (throw (.getCause e))))]))

(declare switch)

(defn refresh! []
  (let [{:keys [exit]} @(p/process {:inherit true} snabb (str repo "/desktop/bin/stale") "refresh")]
    (when-not (zero? exit)
      (binding [*out* *err*] (println "switch: stale refresh exited" exit)))))

(defn with-switch-lock
  [f]
  (fs/create-dirs cache-root)
  (with-open [ch (java.nio.channels.FileChannel/open
                  (fs/path lock-file)
                  (into-array java.nio.file.OpenOption
                              [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))]
    (let [fl (.tryLock ch)]
      (when-not fl (die "another make switch/home/system is already running (" lock-file ")"))
      (try (f) (finally (.release fl))))))

(defn main []
  (with-switch-lock
    (fn []
      (try (switch)
           (finally
             (when-let [stop @sudo-stop] (stop) (reset! sudo-stop nil))
             (when (fs/exists? snapshot-dir) (fs/delete-tree snapshot-dir)))))))

(defn switch []
  (when-not (#{:both :system :home} mode)
    (die "unknown MODE" (name mode) "(expected both, system or home)"))
  (let [running (survivors/snapshot)
        jobs-flag (when jobs [(str "--max-jobs=" jobs)])
        _ (step "channels" channels-current!)
        _ (step "pins" pins!)
        {snap :repo snap-env :env} (step "snapshot" #(snapshot! snapshot-dir))
        eval-env (assoc snap-env "GC_FREE_SPACE_DIVISOR" (env "GC_FREE_SPACE_DIVISOR" "1"))
        snap-modules (str snap "/" modules)
        system? (#{:both :system} mode)
        home? (#{:both :home} mode)
        unwrap (fn [fut]
                 (try @fut
                      (catch java.util.concurrent.ExecutionException e (throw (.getCause e)))))
        sources-fut (future (step "sources" #(sources! snap snap-modules eval-env)))
        home-fut (when home? (future (home-build! snap snap-modules eval-env jobs-flag)))
        [plan system built-home]
        (try
          (let [plan (when system? (system-plan! snap snap-modules eval-env))
                _ (unwrap sources-fut)
                system (when system? (system-build! snap eval-env jobs-flag plan))
                built-home (when home-fut (unwrap home-fut))]
            [plan system built-home])
          (catch Throwable e
            (doseq [f [sources-fut home-fut] :when f]
              (let [err (try @f nil
                             (catch java.util.concurrent.ExecutionException ge (.getCause ge))
                             (catch Throwable ge ge))]
                (when err
                  (binding [*out* *err*] (println "switch: parallel step also failed:" (ex-message err))))))
            (throw e)))]
    (step "kaj-smoke" #(kaj-smoke! (:system system) built-home))
    (let [sys-act? (when system?
                     (let [a (system-activate! plan system)]
                       (release-roots! "plan" "build")
                       a))
          home-act? (when home?
                      (let [a (home-activate! built-home)]
                        (release-roots! "home")
                        a))]
      (when (or sys-act? home-act?)
        (step "fonts" refresh-fonts!)))
    (step "refresh" refresh!)
    (step "survive" #(when-not (survivors/report! running (survivors/await-problems running))
                       (die "the switch took down work in progress (above)")))))

(defn secondary-workspace?
  [dir]
  (fs/regular-file? (fs/path dir ".jj" "repo")))

(when (= *file* (System/getProperty "babashka.file"))
  (when (secondary-workspace? repo)
    (binding [*out* *err*]
      (println (str "switch: " repo " is a jj workspace (a varv Worker's?), not the main checkout."))
      (println "switch: land its change, then run make switch in the main checkout (~/guix)."))
    (System/exit 2))
  (span/open! span-name {:trace trace :id root-id})
  (let [error (atom nil)
        status (try (main) "ok"
                    (catch clojure.lang.ExceptionInfo e
                      (reset! error e)
                      (if (:die (ex-data e))
                        (do (binding [*out* *err*] (println "switch:" (ex-message e))) "error")
                        (do (span/close! span-name "error" {:failed-step @failed-step :error (ex-message e)})
                            (throw e))))
                    (catch Throwable e
                      (span/close! span-name "error" {:failed-step @failed-step :error (or (ex-message e) (str e))})
                      (throw e)))]
    (span/close! span-name status
                 (when-let [e @error]
                   (cond-> {:error (ex-message e)}
                     @failed-step (assoc :failed-step @failed-step)
                     (:exit (ex-data e)) (assoc :exit (:exit (ex-data e))))))
    (System/exit (if (= status "ok") 0 1))))
