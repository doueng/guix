#!/usr/bin/env snabb
;; make switch (T288): evaluate the system once from a snapshot, check it, and
;; activate it only when it differs from the running one.
;;
;; The snapshot is a copy of this repo and of the sibling checkouts the
;; modules build from (checkout-dir in modules/engstrand/packages), so the
;; system guix system build checks is the one sudo guix system reconfigure
;; activates, even when a Worker lands a change or a checkout is edited
;; mid-switch. Without it, the two evaluations could differ: on 2 Dec the
;; reconfigure built a second snabb (47 s) and activated a system nobody
;; had checked.
;;
;; A sibling checkout goes into the snapshot as committed, not as its working
;; copy: a checkout's working copy holds whatever some task is in the middle
;; of, and on 3 Dec an unrelated make home built bb from snabb's unfinished
;; JIT, which panicked in every varv process (varv-super crash-looped). The
;; committed revision is the working-copy commit when it has a description,
;; else its parent; ignored files are kept as they are. This repo itself
;; keeps its working copy, since make home is how its edits are tried.
;; A checkout that only lags its trunk (an empty, undescribed working-copy
;; change on a commit main has moved past, as after a Worker lands there from
;; a workspace of its own) builds main: on 10 Dec the system got a segel
;; without the work landed on main two hours before (T415).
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
;; Env, from the Makefile: GUIX, CONFIG, MODULES, JOBS, RECONFIGURE_FLAGS, FORCE.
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
(def reconfigure-flags (str/split (env "RECONFIGURE_FLAGS" "--no-kexec") #"\s+"))
(def user-name (System/getProperty "user.name"))
;; desktop/lib/stale/collect.clj reads system-verified here.
(def state-dir (str home "/.local/state/guix-switch"))
(def snapshot-dir (str (env "XDG_CACHE_HOME" (str home "/.cache")) "/guix-switch/snapshot"))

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
  "Never read by the evaluation: VCS state, build outputs and caches."
  #{".jj" ".git" ".zig-cache" "zig-out" "node_modules" "target" ".cpcache" "__pycache__"})

(defn checkouts
  "[[VAR name] ...] of each (checkout-dir \"VAR\" \"name\") in MODULES-DIR."
  [modules-dir]
  (->> (fs/glob modules-dir "**.scm")
       (mapcat #(re-seq #"\(checkout-dir\s+\"([A-Z_]+)\"\s+\"([^\"]+)\"\)" (slurp (str %))))
       (map (fn [[_ var name]] [var name]))
       distinct sort vec))

(defn checkout-source
  "Where checkout-dir finds NAME: VAR, else ~/projects/NAME of the repo's owner."
  [var name]
  (or (System/getenv var) (str home "/projects/" name)))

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

(defn retarget-links!
  "Point absolute symlinks under DST that lead into one of ROOTS (source path to
  snapshot path) at the snapshot instead, so a link such as editor/deps/snabb
  does not read the live checkout."
  [dst roots]
  (doseq [f (fs/glob dst "**" {:hidden true :follow-links false})
          :when (fs/sym-link? f)
          :let [target (str (fs/read-link f))]
          :when (str/starts-with? target "/")
          [from to] roots
          :when (or (= target from) (str/starts-with? target (str from "/")))]
    (fs/delete f)
    (fs/create-sym-link f (str to (subs target (count from))))))

(defn- jj-out
  "Run jj ARGS in the checkout SRC; return its stdout or throw."
  [src & args]
  (let [{:keys [exit out err]} @(apply p/process {:dir src :out :string :err :string} "jj" "--no-pager" args)]
    (when-not (zero? exit) (die "jj" (str/join " " args) "in" src "failed:" (str/trim err)))
    out))

(def ^:private shipped-rev "coalesce(@ ~ description(exact:\"\"), @-)")

;; The checkout's trunk, main else master.
(def ^:private trunk-rev "coalesce(bookmarks(exact:\"main\"), bookmarks(exact:\"master\"))")

(defn- one-rev [src revset]
  (first (remove str/blank? (str/split-lines (jj-out src "log" "--no-graph" "-r" revset "-T" "commit_id ++ \"\\n\"")))))

(defn- lagging-trunk
  "The trunk commit to build instead of SHIPPED, the committed revision of the
  checkout SRC, when SRC only lags it: its working-copy change is empty and
  undescribed, on SHIPPED, and the trunk has moved past SHIPPED. Else nil.
  A Worker that lands in a checkout from a workspace of its own moves the
  trunk but not the user's working copy, and switch built segel from the old
  parent while main had the work (T415: Tern's pair tiled beside its owner)."
  [src shipped]
  (let [trunk (one-rev src trunk-rev)]
    (when (and trunk (not= trunk shipped)
               (one-rev src (str "@ & empty() & description(exact:\"\") & children(" shipped ")"))
               (one-rev src (str shipped " & ::" trunk)))
      trunk)))

(defn- tracked
  "{path {:type file|symlink|... :exec? bool}} of revision REV in SRC."
  [src rev]
  (into {} (for [l (str/split-lines (jj-out src "file" "list" "-r" rev "-T"
                                             "path ++ \"\\t\" ++ file_type ++ \"\\t\" ++ executable ++ \"\\n\""))
                 :when (not (str/blank? l))
                 :let [[path type exec] (str/split l #"\t")]]
             [path {:type type :exec? (= "true" exec)}])))

(defn- fileset [path] (str "root-file:\"" (str/replace path #"[\\\"]" #(str "\\" %)) "\""))

(defn- prune-empty-parents! [root f]
  (loop [d (fs/parent f)]
    (when (and d (not= (str d) (str root)) (fs/directory? d) (empty? (fs/list-dir d)))
      (fs/delete d) (recur (fs/parent d)))))

(defn keep-committed!
  "Make DST, a copy-tree! of the jj checkout SRC, hold SRC's committed tree:
  the working-copy commit when it has a description, else its parent. A path
  the working copy changed gets its committed content back, one it added is
  removed, and one it stopped tracking comes back unless something (an
  ignored file) is there now. Untouched and ignored files stay as copied.
  When the checkout only lags its trunk (lagging-trunk), the trunk is the
  committed tree instead, and :behind is the revision it replaced.
  Returns {:rev short-id :left-out n :behind short-id-or-nil}, or nil when SRC
  is not a jj checkout."
  [src dst]
  (when (fs/exists? (fs/path src ".jj"))
    (let [revs (str/split-lines (str/trim (jj-out src "log" "--no-graph" "-r" shipped-rev "-T" "commit_id ++ \"\\n\"")))
          _ (when (not= 1 (count revs))
              (die src ": the working copy is an undescribed merge; describe it (jj describe) or resolve it, so one revision is the committed one"))
          shipped (first revs)
          trunk (lagging-trunk src shipped)
          rev (or trunk shipped)
          changed (->> (str/split-lines (jj-out src "diff" "--from" rev "--to" "@" "--name-only"))
                       (remove str/blank?)
                       (remove #(some skipped-names (str/split % #"/"))))
          left-out (volatile! 0)]
      (when (seq changed)
        (let [at-rev (tracked src rev) at-wc (tracked src "@")]
          (doseq [path changed
                  :let [target (fs/path dst path) was (at-rev path)]]
            (cond
              (and was (or (at-wc path) (not (fs/exists? target {:nofollow-links true}))))
              (do (vswap! left-out inc)
                  (when (fs/exists? target {:nofollow-links true})
                    (if (fs/directory? target {:nofollow-links true}) (fs/delete-tree target) (fs/delete target)))
                  (fs/create-dirs (fs/parent target))
                  (case (:type was)
                    "file" (do (let [{:keys [exit err]} @(p/process {:dir src :out :write :out-file (fs/file target) :err :string}
                                                                    "jj" "--no-pager" "file" "show" "-r" rev (fileset path))]
                                 (when-not (zero? exit) (die "jj file show" path "in" src "failed:" (str/trim err))))
                               (fs/set-posix-file-permissions target (if (:exec? was) "rwxr-xr-x" "rw-r--r--")))
                    "symlink" (if (fs/exists? (fs/path src ".git"))
                                  (let [{:keys [exit out]} @(p/process {:dir src :out :string :err :string}
                                                                       "git" "cat-file" "blob" (str rev ":" path))]
                                    (when-not (zero? exit) (die "git cat-file" path "in" src "failed"))
                                    (fs/create-sym-link target out))
                                  (die src ": cannot restore the committed symlink" path "without git; commit or revert it"))
                    (die src ": cannot restore committed" (:type was) path "; commit or revert it")))
              was nil ; no longer tracked and an ignored file is there: keep it
              (at-wc path)
              (when (fs/exists? target {:nofollow-links true})
                (vswap! left-out inc)
                (if (fs/directory? target {:nofollow-links true}) (fs/delete-tree target) (fs/delete target))
                (prune-empty-parents! dst target))))))
      {:rev (subs rev 0 12) :left-out (if trunk 0 @left-out) :behind (when trunk (subs shipped 0 12))})))

(defn snapshot!
  "Copy the repo and the checkouts into DIR; return {:repo path :env {VAR path}}.
  Each checkout is copied as committed (keep-committed!)."
  [dir]
  (when (fs/exists? dir) (fs/delete-tree dir))
  (let [repo-copy (str dir "/repo")
        found (for [[var name] (checkouts (str repo "/" modules))
                    :let [src (checkout-source var name)]
                    :when (fs/directory? src)]
                {:var var :src (str (fs/real-path src)) :dst (str dir "/checkouts/" name)})
        ;; local/ is private and the evaluation never reads it.
        _ (copy-tree! repo repo-copy #{"local"})
        _ (doseq [{:keys [src dst]} found]
            (copy-tree! src dst #{})
            (when-let [{:keys [rev left-out behind]} (keep-committed! src dst)]
              (when behind
                (binding [*out* *err*]
                  (println (str "switch: " (fs/file-name src) ": its working copy is behind its trunk, so built the trunk (" rev
                                ") rather than " behind "; jj new " rev " there to check it out"))))
              (when (pos? left-out)
                (binding [*out* *err*]
                  (println (str "switch: " (fs/file-name src) ": built as committed (" rev "), leaving out " left-out
                                " uncommitted path" (when (> left-out 1) "s") "; jj describe its working copy to build that"))))))
        roots (cons [(str (fs/real-path repo)) repo-copy] (map (juxt :src :dst) found))]
    (doseq [[_ to] roots] (retarget-links! to roots))
    {:repo repo-copy :env (into {} (map (juxt :var :dst) found))}))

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
    ;; Evaluate only (seconds), so whether root is needed is known before the
    ;; build, which can take an hour, and sudo can ask first.
    (let [drv (:drv (step "evaluate" #(hash-map :drv (apply out! {:dir snap :extra-env eval-env}
                                                             (concat [guix "system" "build" "-d" "--save-provenance"]
                                                                     ["-L" snap-modules snap-config])))))
          planned (drv-output drv)
          activate (or force? (activate? planned (real "/run/current-system") (real "/var/guix/profiles/system")))]
      (when activate (sudo-up-front!))
      {:drv drv :planned planned :activate activate})))

(defn system-build!
  "Build the planned system; its store path."
  [snap eval-env jobs-flag {:keys [drv planned]}]
  (let [system (:system (step "build" #(let [s (apply out! {:dir snap :extra-env eval-env}
                                                        (concat [guix "build"] jobs-flag [drv]))]
                                           (println s)
                                           {:system s})))]
    (when (not= system planned)
      (die "the build made" system "but the derivation's output is" planned))
    system))

(defn system-activate! [snap snap-modules eval-env jobs-flag {:keys [activate]} system]
  (let [snap-config (str snap "/" config)]
    (if-not activate
      (do (println "switch: the running system is this build; nothing to activate (FORCE=1 reconfigures anyway)")
          (record-verified! "system-verified" system)
          (span/record! "switch.reconfigure" (System/currentTimeMillis) 0
                        {:trace trace :parent root-id :attrs {:skipped true}}))
      (do (step "reconfigure"
            (fn []
              (sudo! {} "rm" "-f" "/boot/efi/m1n1/boot.bin.old" "/boot/efi/m1n1/boot.bin.new")
              (apply sudo! {:dir snap}
                     "env" (concat (for [[k v] eval-env] (str k "=" v))
                                   [guix "system" "reconfigure"] reconfigure-flags jobs-flag
                                   ["-L" snap-modules snap-config]))
              (let [now (real "/run/current-system")]
                (when (not= now system)
                  (binding [*out* *err*]
                    (println "switch: warning: the activated system" now "is not the checked build" system))))
              {:system system}))
          (step "fonts" refresh-fonts!)))))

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

(defn home-activate! [snap snap-modules eval-env jobs-flag built-home]
  (let [snap-home (str snap "/" home-config)
        home-profile (str "/var/guix/profiles/per-user/" user-name "/guix-home")]
    (if (and (not force?)
             (not (activate? built-home (real (str home "/.guix-home")) (real home-profile))))
      (do (println "switch: the active Home is this build; nothing to activate (FORCE=1 reconfigures anyway)")
          (record-verified! "home-verified" built-home)
          (span/record! "switch.home-reconfigure" (System/currentTimeMillis) 0
                        {:trace trace :parent root-id :attrs {:skipped true}}))
      (do (step "home-reconfigure"
            (fn []
              (apply sh! {:dir snap :extra-env eval-env}
                     (concat [guix "home" "reconfigure"] jobs-flag ["-L" snap-modules snap-home]))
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
  "[name url status] of LINES (\"NAME\\tURL\" from sources.scm) whose URL is gone.
  Only 404 and 410 count: a timeout or a flaky mirror shouldn't block a switch,
  and Guix's mirrors may still have what an origin's own server lost."
  [lines status-of]
  (->> lines
       (keep #(let [[name url] (str/split % #"\t" 2)] (when url [name url])))
       (pmap (fn [[name url]] [name url (status-of url)]))
       (filter (fn [[_ _ s]] (#{404 410} s)))
       vec))

(defn sources!
  "Fail before any build when a url-fetch origin of our modules is gone (T450):
  updates once bumped quint's evaluator to a tag that doesn't exist, and the
  Home build failed only after the system's hour-long build."
  [snap snap-modules eval-env]
  (let [lines (str/split-lines (out! {:dir snap :extra-env eval-env} guix "repl" "-L" snap-modules "--"
                                     (str repo "/desktop/build/switch/sources.scm") snap-modules))
        missing (missing-sources lines source-status)]
    (when (seq missing)
      (doseq [[name url status] missing]
        (binding [*out* *err*] (println (str "switch: " name ": " url " answers " status))))
      (die "source URLs are gone (above); fix their versions before switching"))
    {:checked (count lines)}))

(defn both
  "Run F and G at once; their results, or the first one's exception."
  [f g]
  (let [later (future (g))
        now (try (f) (catch Throwable e (try @later (catch Throwable _)) (throw e)))]
    [now (try @later (catch java.util.concurrent.ExecutionException e (throw (.getCause e))))]))

(declare switch)

(defn refresh! []
  (let [{:keys [exit]} @(p/process {:inherit true} snabb (str repo "/desktop/bin/stale") "refresh")]
    (when-not (zero? exit)
      (binding [*out* *err*] (println "switch: stale refresh exited" exit)))))

(defn main []
  (try (switch)
       (finally
         (when-let [stop @sudo-stop] (stop) (reset! sudo-stop nil))
         (when (fs/exists? snapshot-dir) (fs/delete-tree snapshot-dir)))))

(defn switch []
  (when-not (#{:both :system :home} mode)
    (die "unknown MODE" (name mode) "(expected both, system or home)"))
  (let [running (survivors/snapshot)
        jobs-flag (when jobs [(str "--max-jobs=" jobs)])
        _ (step "channels" channels-current!)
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
      (when system? (system-activate! snap snap-modules eval-env jobs-flag plan system))
      (when home? (home-activate! snap snap-modules eval-env jobs-flag built-home)))
    (step "refresh" refresh!)
    ;; Nothing the person works in may go down (T292).
    (step "survive" #(when-not (survivors/report! running (survivors/await-problems running))
                       (die "the switch took down work in progress (above)")))))

(when (= *file* (System/getProperty "babashka.file"))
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
                            (throw e)))))]
    (span/close! span-name status
                 (when-let [e @error]
                   (cond-> {:error (ex-message e)}
                     @failed-step (assoc :failed-step @failed-step)
                     (:exit (ex-data e)) (assoc :exit (:exit (ex-data e))))))
    (System/exit (if (= status "ok") 0 1))))
