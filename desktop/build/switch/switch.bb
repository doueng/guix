#!/usr/bin/env snabb
;; make switch (T288): evaluate the system once from a snapshot, check it, and
;; activate it only when it differs from the running one.
;;
;; The snapshot is a copy of this repo, so the system guix system build
;; checks is the one sudo guix system reconfigure activates, even when a
;; Worker lands a change mid-switch. Without it, the two evaluations could
;; differ: on 2 Dec the reconfigure built a second snabb (47 s) and activated
;; a system nobody had checked. The sibling checkouts the modules build from
;; need no snapshot: checkouts.lock pins each to a commit and tree hash,
;; and the evaluation reads them from the store (T463). The pins step says
;; which lag their line (desktop/bin/checkouts bump moves them), and a
;; checkout-dir VAR such as SEGEL_DIR builds a live checkout instead.
;;
;; The build saves provenance as reconfigure does; without it the two systems
;; differ in their provenance item, so reconfigure built a system of its own
;; and the check never saw the one it activated.
;;
;; Most landed changes leave the system as it is (docs, scripts and configs
;; that stow links), so when the built system is the running one and the
;; newest generation, there is nothing to activate: no second evaluation, no
;; sudo, no bootloader write. FORCE=1 reconfigures anyway.
;;
;; The system is evaluated once (T465): plan.scm prints its derivation and
;; that of a program doing what guix system reconfigure does after its own
;; build (new generation and activation, boot menu and bootloader, Shepherd
;; upgrade), and sudo runs that program; reconfigure evaluated the config a
;; second time (about 21 s). Home's activation, likewise, is activate-home.scm
;; on the built Home rather than guix home reconfigure.
;;
;; sudo asks for its password at most once, before the first long step
;; (T331): the system is evaluated to its derivation first (seconds), and
;; only when that derivation's output needs activating does sudo -v ask,
;; before the build, which can take an hour. A keep-alive then refreshes
;; sudo's timestamp until the switch ends, and every later sudo runs with
;; -n, so it fails rather than prompting halfway. A no-op or Home-only run
;; never asks.
;;
;; The system and Home then build at the same time (T388), so their packages
;; share guix-builder's two slots, and activate in turn once both are built.
;;
;; Each step records an obs span under make-switch: obs trace --name switch
;; --since 1d shows where a switch spent its time.
;;
;; Env, from the Makefile: GUIX, CONFIG, MODULES, JOBS, FORCE.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[obs.span :as span] '[survivors])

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
;; desktop/lib/stale/collect.clj reads system-verified here.
(def state-dir (str home "/.local/state/guix-switch"))
(def cache-root (str (env "XDG_CACHE_HOME" (str home "/.cache")) "/guix-switch"))
(def lock-file (str cache-root "/lock"))
(def snapshot-dir (str cache-root "/snapshot-" (.pid (java.lang.ProcessHandle/current))))
(def skip-sources? (some? (env "SKIP_SOURCES" nil)))

;;; Spans

(def trace (span/new-id))
(def root-id (span/new-id))
(def span-name (case mode :system "make-system" :home "make-home" "make-switch"))
(def failed-step (atom nil))

(defn step
  "Run F as span switch.NAME under this switch's trace, printing how long it took."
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
  "Run ARGV with the terminal; throw when it fails."
  [opts & argv]
  (let [{:keys [exit]} @(apply p/process (merge {:inherit true} opts) (map str argv))]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " argv) " failed with exit " exit) {:die true :exit exit})))))

(defn out!
  "Run ARGV, its stderr on the terminal; return its trimmed stdout or throw."
  [opts & argv]
  (let [{:keys [exit out]} @(apply p/process (merge {:out :string :err :inherit :in :inherit} opts) (map str argv))]
    (when-not (zero? exit) (die (str/join " " argv) "failed with exit" exit))
    (str/trim out)))

;;; Snapshot

(def skipped-names
  "Never read by the evaluation: VCS state, agent workspaces, build outputs and caches."
  #{".jj" ".jj-workspaces" ".git" ".zig-cache" "zig-out" "node_modules" "target" ".cpcache" "__pycache__"})

(defn dev-overrides
  "{VAR dir} of each checkout-dir VAR of MODULES-DIR set in ENV: a live checkout
  built instead of its pin (SEGEL_DIR=~/projects/segel make home)."
  [modules-dir env]
  (into (sorted-map)
        (for [f (fs/glob modules-dir "**.scm")
              [_ var] (re-seq #"\(checkout-dir\s+\"([A-Z_]+)\"" (slurp (str f)))
              :let [v (get env var)]
              :when (not (str/blank? v))]
          [var v])))

(defn tree
  "Relative dirs and files under ROOT, skipping skipped-names and, at the top,
  TOP-SKIP. Symlinks count as files and are not followed."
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
  "Copy SRC to DST as tree lists it: every dir, empty ones too, since local-file
  hashes them, and every file with its mode, sharing extents where the
  filesystem can."
  [src dst top-skip]
  (let [{:keys [dirs files]} (tree src top-skip)]
    (fs/create-dirs dst)
    (doseq [d dirs] (fs/create-dirs (fs/path dst d)))
    (doseq [batch (partition-all 500 files)]
      (apply sh! {:dir src :inherit false :err :inherit}
             "cp" "-a" "--reflink=auto" "--parents" "-t" (str dst) batch))))

(defn snapshot!
  "Copy the repo into DIR; return {:repo path :env {VAR dir}}, the dev
  overrides passed on to sudo. The sibling checkouts need no copy: the
  evaluation reads them from the store at their pins (checkouts.lock)."
  [dir]
  (when (fs/exists? dir) (fs/delete-tree dir))
  (let [repo-copy (str dir "/repo")
        overrides (dev-overrides (str repo "/" modules) (System/getenv))]
    ;; local/ is private and the evaluation never reads it.
    (copy-tree! repo repo-copy #{"local"})
    (doseq [[var dir] overrides]
      (binding [*out* *err*]
        (println (str "switch: " var "=" dir ": building that live checkout, not its pin"))))
    {:repo repo-copy :env overrides}))

(defn pins!
  "Say which pins lag their sibling's line; checkouts bump moves them. Never
  fails the switch: the pins are what it builds."
  []
  (let [{:keys [out]} @(p/process {:out :string :err :string} snabb (str repo "/desktop/bin/checkouts"))
        lagging (filter #(str/includes? % "line at") (str/split-lines (str out)))]
    (doseq [l lagging] (binding [*out* *err*] (println "switch: pin" (str/replace l #"\s+" " "))))
    {:lagging (count lagging)}))

;;; Steps

(defn channels-current! []
  (let [commits #(sort (re-seq #"\(commit \"[0-9a-f]*\"\)" %))
        pinned (commits (slurp (str repo "/channels.scm")))
        pulled (commits (out! {} guix "describe" "-f" "channels"))]
    (when-not (= pinned pulled)
      (die "channels.scm differs from the pulled Guix; run make pull"))))

(defn real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

(defn drv-output
  "The out path of the derivation file DRV."
  [drv]
  (or (second (re-find #"^Derive\(\[\(\"out\",\"([^\"]+)\"" (slurp drv)))
      (die "cannot read the output of" drv)))

;;; sudo, asked up front

(defn keep-sudo!
  "Refresh sudo's timestamp every minute, without prompting, until the
  returned fn is called or the process exits (a daemon thread, so Ctrl-C or
  an error ends it too)."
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
  "Get sudo's timestamp now, asking for the password if it is not cached, and
  keep it fresh until the switch ends. The one sudo here that may prompt."
  []
  (when-not @sudo-stop
    (step "ask-sudo"
          (fn []
            (binding [*out* *err*]
              (println "switch: the system changed; sudo asks for your password now, once, before the build"))
            (try (sh! {} "sudo" "-v")
                 (catch clojure.lang.ExceptionInfo _
                   (die "sudo did not authenticate; nothing was built or activated")))
            (reset! sudo-stop (keep-sudo!))))))

(defn sudo!
  "Run ARGV as root without prompting: sudo-up-front! has the timestamp."
  [opts & argv]
  (try (apply sh! opts "sudo" "-n" argv)
       (catch clojure.lang.ExceptionInfo e
         (die (ex-message e) "(if sudo's timestamp expired, run it again: the build is cached)"))))

(defn activate?
  "Whether BUILT needs activating: it is not both the running system and the
  newest generation."
  [built current latest]
  (not (and (= built current) (= built latest))))

(defn record-verified!
  "Note that PATH (system or home), the active one, matched a fresh build of
  the config, so stale counts the config as switched without a new generation."
  ([system] (record-verified! "system-verified" system))
  ([filename target]
   (fs/create-dirs state-dir)
   (spit (str state-dir "/" filename) target)))

(defn refresh-fonts!
  "Rebuild the user's font cache after an activation, so fonts it added are
  found; fontconfig kept a cache that missed a new profile directory
  (docs/fonts.html). A failure only warns."
  []
  (try (sh! {} "/run/current-system/profile/bin/fc-cache" "-f")
       (catch Exception e
         (binding [*out* *err*] (println "switch: warning: fc-cache:" (ex-message e))))))

(defn system-plan!
  "Facts and the system's derivation (seconds), and sudo's password now if
  it will be activated, before the builds start printing."
  [snap snap-modules eval-env]
  (let [snap-config (str snap "/" config)]
    (step "facts"
          #(sh! {:dir snap :extra-env (assoc (dissoc eval-env "GC_FREE_SPACE_DIVISOR")
                                             "HOME" "/var/empty"
                                             "XDG_CACHE_HOME" (env "XDG_CACHE_HOME" (str home "/.cache")))}
                guix "repl" "-L" snap-modules "--" "desktop/system-facts.scm"))
    ;; Evaluate only, once (plan.scm: the system and the program that activates
    ;; it), so whether root is needed is known before the build, which can
    ;; take an hour, and sudo can ask first.
    (let [{:strs [system activate]}
          (step "evaluate" #(->> (out! {:dir snap :extra-env eval-env} guix "repl" "-L" snap-modules "--"
                                       (str repo "/desktop/build/switch/plan.scm") snap-config)
                                 str/split-lines
                                 (keep (fn [l] (re-matches #"(system|activate) (/gnu/store/\S+\.drv)" l)))
                                 (into {} (map (fn [[_ k v]] [k v])))))
          _ (when-not (and system activate) (die "plan.scm printed no system and activate derivations"))
          planned (drv-output system)
          activate? (or force? (activate? planned (real "/run/current-system") (real "/var/guix/profiles/system")))]
      (when activate? (sudo-up-front!))
      {:drv system :activate-drv activate :planned planned :activate activate?})))

(defn system-build!
  "Build the planned system, and its activate program when it will be
  activated; {:system path :activate path}."
  [snap eval-env jobs-flag {:keys [drv activate-drv planned activate]}]
  (let [built (set (str/split-lines
                     (:out (step "build" #(let [s (apply out! {:dir snap :extra-env eval-env}
                                                          (concat [guix "build"] jobs-flag [drv] (when activate [activate-drv])))]
                                              (println s)
                                              {:out s})))))]
    (when-not (built planned)
      (die "the build made" (str/join " " built) "but the derivation's output is" planned))
    {:system planned :activate (when activate (drv-output activate-drv))}))

(defn system-activate!
  "Activate the built system as guix system reconfigure would, without its
  second evaluation: the activate program plan.scm made switches the
  generation, installs the bootloader and upgrades the Shepherd services."
  [{:keys [activate]} {:keys [system] program :activate}]
  (if-not activate
    (do (println "switch: the running system is this build; nothing to activate (FORCE=1 activates anyway)")
        (record-verified! "system-verified" system)
        (span/record! "switch.reconfigure" (System/currentTimeMillis) 0
                      {:trace trace :parent root-id :attrs {:skipped true}}))
    (do (step "reconfigure"
          (fn []
            (sudo! {} "rm" "-f" "/boot/efi/m1n1/boot.bin.old" "/boot/efi/m1n1/boot.bin.new")
            (sudo! {} program)
            (let [now (real "/run/current-system")]
              (when (not= now system)
                (binding [*out* *err*]
                  (println "switch: warning: the activated system" now "is not the checked build" system))))
            {:system system}))
        (step "fonts" refresh-fonts!))))

(defn home-build!
  "Build Home and check its Shepherd services; its store path."
  [snap snap-modules eval-env jobs-flag]
  (let [snap-home (str snap "/" home-config)
        built-home (:home (step "home-build" #(let [h (apply out! {:dir snap :extra-env eval-env}
                                                             (concat [guix "home" "build"] jobs-flag ["-L" snap-modules snap-home]))]
                                                (println h)
                                                {:home h})))]
    (step "home-check" #(sh! {} snabb (str repo "/desktop/build/home/check-shepherd.bb") built-home))
    built-home))

(defn home-activate!
  "Activate the built Home as guix home reconfigure would, without its second
  evaluation (activate-home.scm)."
  [built-home]
  (let [home-profile (str "/var/guix/profiles/per-user/" user-name "/guix-home")]
    (if (and (not force?)
             (not (activate? built-home (real (str home "/.guix-home")) (real home-profile))))
      (do (println "switch: the active Home is this build; nothing to activate (FORCE=1 activates anyway)")
          (record-verified! "home-verified" built-home)
          (span/record! "switch.home-reconfigure" (System/currentTimeMillis) 0
                        {:trace trace :parent root-id :attrs {:skipped true}}))
      (do (step "home-reconfigure"
            (fn []
              (sh! {} guix "repl" "--" (str repo "/desktop/build/switch/activate-home.scm") home-profile built-home)
              {:home built-home}))
          (step "fonts" refresh-fonts!)))
    (step "stow" #(sh! {} snabb (str repo "/desktop/stow-home")))))

;;; Sources

(defn source-status
  "URL's HTTP status after redirects: HEAD, else a one-byte GET for servers
  that refuse HEAD; :error when it can't be reached at all."
  [url]
  (let [req (fn [method headers]
              (:status (http/request {:uri url :method method :headers headers :throw false
                                      :timeout 20000 :client (http/client {:follow-redirects :normal})})))]
    (try (let [s (req :head {})]
           (if (#{403 405 501} s) (req :get {"Range" "bytes=0-0"}) s))
         (catch Exception _ :error))))

(defn missing-sources
  "[name url status] of LINES (\"NAME\\tURL[\\tCACHED]\" from sources.scm) whose
  uncached URL is gone. Only 404 and 410 count: a timeout or a flaky mirror
  shouldn't block a switch, and already-cached store items need no network."
  [lines status-of]
  (->> lines
       (keep #(let [[name url cached] (str/split % #"\t" 3)]
                (when (and url (not= cached "cached")) [name url])))
       (pmap (fn [[name url]] [name url (status-of url)]))
       (filter (fn [[_ _ s]] (#{404 410} s)))
       vec))

(defn sources!
  "Fail before any build when an uncached url-fetch origin of our modules is
  gone (T450): updates once bumped quint's evaluator to a tag that doesn't exist,
  and the Home build failed only after the system's hour-long build.
  Set SKIP_SOURCES=1 when switching offline."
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
  "Run F and G at once; their results, or the first one's exception."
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
  "Acquire an exclusive lock on lock-file while running F, so two switches
  never race over snapshots or activations."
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
        _ (step "sources" #(sources! snap snap-modules eval-env))]
    ;; The system and Home build side by side (T388): Home's Zig packages
    ;; and the system's own builds share guix-builder's two slots. Each
    ;; activates once both are built, the system first, as before.
    (let [system? (#{:both :system} mode)
          home? (#{:both :home} mode)
          plan (when system? (system-plan! snap snap-modules eval-env))
          [system built-home] (both #(when system? (system-build! snap eval-env jobs-flag plan))
                                    #(when home? (home-build! snap snap-modules eval-env jobs-flag)))]
      (when system? (system-activate! plan system))
      (when home? (home-activate! built-home)))
    (step "refresh" refresh!)
    ;; Nothing the person works in may go down (T292).
    (step "survive" #(when-not (survivors/report! running (survivors/await-problems running))
                       (die "the switch took down work in progress (above)")))))

(defn secondary-workspace?
  "Whether DIR is a jj workspace other than the repo's own checkout: there
  .jj/repo is a file naming the shared store, not the store itself."
  [dir]
  (fs/regular-file? (fs/path dir ".jj" "repo")))

(when (= *file* (System/getProperty "babashka.file"))
  ;; A switch from a Worker's workspace (T492) built and activated that
  ;; workspace's config, then stow refused the links ~/guix owns, leaving
  ;; Home half switched.  Land the change and switch from the main checkout.
  (when (secondary-workspace? repo)
    (binding [*out* *err*]
      (println (str "switch: " repo " is a jj workspace (a varv Worker's?), not the main checkout."))
      (println "switch: land its change, then run make switch in the main checkout (~/guix)."))
    (System/exit 2))
  ;; Marked open first, so a run killed before its end is recorded as
  ;; incomplete (no duration) by the next run or obs trace, not lost.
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
