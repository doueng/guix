#!/usr/bin/env bb
;; make switch (T288): evaluate the system once from a snapshot, check it, and
;; activate it only when it differs from the running one.
;;
;; The snapshot is a copy of this repo and of the sibling checkouts the
;; modules build from (checkout-dir in modules/engstrand/packages), so the
;; system guix system build checks is the one sudo guix system reconfigure
;; activates, even when a Worker lands a change or a checkout is edited
;; mid-switch. Without it, the two evaluations could differ: on 2 Dec the
;; reconfigure built a second fastbb (47 s) and activated a system nobody
;; had checked.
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
;; Each step records an obs span under make-switch: obs trace --name switch
;; --since 1d shows where a switch spent its time.
;;
;; Env, from the Makefile: GUIX, CONFIG, MODULES, JOBS, RECONFIGURE_FLAGS, FORCE.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[obs.span :as span] '[survivors])

(defn env [k default] (let [v (System/getenv k)] (if (str/blank? v) default v)))

(def home (System/getProperty "user.home"))
(def guix (env "GUIX" (str home "/.config/guix/current/bin/guix")))
(def bb (env "BB" (str home "/.guix-home/profile/bin/bb")))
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

(defn step
  "Run F as span switch.NAME under this switch's trace, printing how long it took."
  [name f]
  (let [start (System/currentTimeMillis) t0 (System/nanoTime)
        done (fn [status attrs]
               (let [ms (quot (- (System/nanoTime) t0) 1000000)]
                 (span/record! (str "switch." name) start ms
                               {:status status :trace trace :parent root-id :attrs attrs})
                 (binding [*out* *err*] (println (format "switch: %s %.1f s" name (/ ms 1000.0))))))]
    (try (let [r (f)] (done "ok" (when (map? r) (select-keys r [:skipped :system]))) r)
         (catch Throwable e (done "error" {:error (ex-message e)}) (throw e)))))

(defn die [& msg]
  (throw (ex-info (str/join " " msg) {:die true})))

(defn sh!
  "Run ARGV with the terminal; throw when it fails."
  [opts & argv]
  (let [{:keys [exit]} @(apply p/process (merge {:inherit true} opts) (map str argv))]
    (when-not (zero? exit) (die (str/join " " argv) "failed with exit" exit))))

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
  snapshot path) at the snapshot instead, so a link such as editor/deps/fastbb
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

(defn snapshot!
  "Copy the repo and the checkouts into DIR; return {:repo path :env {VAR path}}."
  [dir]
  (when (fs/exists? dir) (fs/delete-tree dir))
  (let [repo-copy (str dir "/repo")
        found (for [[var name] (checkouts (str repo "/" modules))
                    :let [src (checkout-source var name)]
                    :when (fs/directory? src)]
                {:var var :src (str (fs/real-path src)) :dst (str dir "/checkouts/" name)})
        ;; local/ is private and the evaluation never reads it.
        _ (copy-tree! repo repo-copy #{"local"})
        _ (doseq [{:keys [src dst]} found] (copy-tree! src dst #{}))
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

(defn system-side! [snap snap-modules eval-env jobs-flag]
  (let [snap-config (str snap "/" config)]
    (step "facts"
          #(sh! {:dir snap :extra-env (assoc (dissoc eval-env "GC_FREE_SPACE_DIVISOR")
                                             "HOME" "/var/empty"
                                             "XDG_CACHE_HOME" (env "XDG_CACHE_HOME" (str home "/.cache")))}
                guix "repl" "-L" snap-modules "--" "desktop/system-facts.scm"))
    (let [built (step "build" #(let [s (apply out! {:dir snap :extra-env eval-env}
                                              (concat [guix "system" "build" "--save-provenance"] jobs-flag ["-L" snap-modules snap-config]))]
                                 (println s)
                                 {:system s}))
          system (:system built)]
      (if (and (not force?)
               (not (activate? system (real "/run/current-system") (real "/var/guix/profiles/system"))))
        (do (println "switch: the running system is this build; nothing to activate (FORCE=1 reconfigures anyway)")
            (record-verified! "system-verified" system)
            (span/record! "switch.reconfigure" (System/currentTimeMillis) 0
                          {:trace trace :parent root-id :attrs {:skipped true}}))
        (step "reconfigure"
              (fn []
                (sh! {} "sudo" "rm" "-f" "/boot/efi/m1n1/boot.bin.old" "/boot/efi/m1n1/boot.bin.new")
                (apply sh! {:dir snap}
                       "sudo" "env" (concat (for [[k v] eval-env] (str k "=" v))
                                            [guix "system" "reconfigure"] reconfigure-flags jobs-flag
                                            ["-L" snap-modules snap-config]))
                (let [now (real "/run/current-system")]
                  (when (not= now system)
                    (binding [*out* *err*]
                      (println "switch: warning: the activated system" now "is not the checked build" system))))
                {:system system}))))))

(defn home-side! [snap snap-modules eval-env jobs-flag]
  (let [snap-home (str snap "/" home-config)
        built (step "home-build" #(let [h (apply out! {:dir snap :extra-env eval-env}
                                                 (concat [guix "home" "build"] jobs-flag ["-L" snap-modules snap-home]))]
                                    (println h)
                                    {:home h}))
        built-home (:home built)
        home-profile (str "/var/guix/profiles/per-user/" user-name "/guix-home")]
    (step "home-check" #(sh! {} bb (str repo "/desktop/build/home/check-shepherd.bb") built-home))
    (if (and (not force?)
             (not (activate? built-home (real (str home "/.guix-home")) (real home-profile))))
      (do (println "switch: the active Home is this build; nothing to activate (FORCE=1 reconfigures anyway)")
          (record-verified! "home-verified" built-home)
          (span/record! "switch.home-reconfigure" (System/currentTimeMillis) 0
                        {:trace trace :parent root-id :attrs {:skipped true}}))
      (step "home-reconfigure"
            (fn []
              (apply sh! {:dir snap :extra-env eval-env}
                     (concat [guix "home" "reconfigure"] jobs-flag ["-L" snap-modules snap-home]))
              {:home built-home})))
    (step "stow" #(sh! {} bb (str repo "/desktop/stow-home")))))

(declare switch)

(defn main []
  (try (switch) (finally (when (fs/exists? snapshot-dir) (fs/delete-tree snapshot-dir)))))

(defn switch []
  (when-not (#{:both :system :home} mode)
    (die "unknown MODE" (name mode) "(expected both, system or home)"))
  (let [running (survivors/snapshot)
        jobs-flag (when jobs [(str "--max-jobs=" jobs)])
        _ (step "channels" channels-current!)
        {snap :repo snap-env :env} (step "snapshot" #(snapshot! snapshot-dir))
        eval-env (assoc snap-env "GC_FREE_SPACE_DIVISOR" (env "GC_FREE_SPACE_DIVISOR" "1"))
        snap-modules (str snap "/" modules)]
    (when (#{:both :system} mode)
      (system-side! snap snap-modules eval-env jobs-flag))
    (when (#{:both :home} mode)
      (home-side! snap snap-modules eval-env jobs-flag))
    (step "refresh" #(let [{:keys [exit]} @(p/process {:inherit true} bb (str repo "/desktop/bin/stale") "refresh")]
                       (when-not (zero? exit)
                         (binding [*out* *err*] (println "switch: stale refresh exited" exit)))))
    ;; Nothing the person works in may go down (T292).
    (step "survive" #(when-not (survivors/report! running (survivors/await-problems running))
                       (die "the switch took down work in progress (above)")))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [span-name (case mode :system "make-system" :home "make-home" "make-switch")
        start (System/currentTimeMillis)
        status (try (main) "ok"
                    (catch clojure.lang.ExceptionInfo e
                      (if (:die (ex-data e))
                        (do (binding [*out* *err*] (println "switch:" (ex-message e))) "error")
                        (throw e))))]
    (span/record! span-name start (- (System/currentTimeMillis) start)
                  {:status status :trace trace :id root-id})
    (System/exit (if (= status "ok") 0 1))))
