;; What runs stale after a change in ~/guix, and the command that refreshes it.
;; desktop/bin/stale collects facts (profiles, Shepherd services, processes, file
;; times) into one map; assess turns them into rows without touching the system,
;; so desktop/build/stale/test.bb can feed it made-up profiles and processes.
(ns stale
  (:require [clojure.string :as str]
            [dusk.reload]))

(def manual-home-services
  "Home services a refresh leaves alone: bbh-emacs is the Emacs the super-agent's
  Router and Workers run in, and bbh-host hosts them when Tern is the frontend.
  bbh-super, its controller, has bbh-rows."
  {"bbh-emacs" "restarts the Emacs the super-agent draws in"
   "bbh-host" "ends the Router and every Worker it hosts"})

(def other-rex-server-arg
  "An argument only a Rex server other than the session's has: a --state-dir,
  or a socket other than /run/user/UID/rex/server.sock, as the throwaway servers
  of tests and test-display listen on. Such a server's env and build are no
  reason to restart the session's server, which rex-restart would (T292)."
  #"^(--state-dir|(--listen=)?unix://(?!/run/user/\d+/rex/server\.sock$))")

(def rex-restart-manual
  "Why a refresh leaves a Rex server restart to you: the stop ends every pane's
  program that has no resume rule, among them a make home or make switch
  running in a pane and the refresh itself (T292)."
  "run rex-restart when no pane is mid-work: it ends pane programs Rex cannot resume")

(def components
  "Processes outside Shepherd, or more than one process per component. :argv0
  matches the program's file name, :arg any one argument; argv is never matched
  as a whole, since agent prompts quote every program name. :sources are repo
  globs whose newest change the process must have started after; :inputs are
  absolute paths, compared by the time their link changed."
  [{:id "hyprland" :label "Hyprland" :argv0 #"^Hyprland$"
    :fix {:cmd "log out and back in" :manual "re-login"}}
   {:id "keyway-config" :label "keyway remaps" :of-service "keyway"
    :inputs ["/etc/keyway"]
    :fix {:cmd "keyway reload" :run [:sh "keyway" "reload"]}}
   {:id "kanata-config" :label "kanata config" :of-service "kanata"
    :inputs ["/etc/kanata"]
    :fix {:cmd "hyprkan reload" :run [:bin "hyprkan" "reload"]}}
   ;; Only a new Emacs binary needs a restart here; emacs-rows reloads its config live.
   {:id "emacs" :label "Emacs daemons" :service "bbh-emacs" :argv0 #"^\.?emacs(-[0-9.]+-real)?$" :arg #"^--(fg-|bg-)?daemon"
    :fix {:cmd "restart Emacs (herd restart bbh-emacs for the super-agent's)" :manual "restart Emacs"}}
   {:id "rex-server" :label "Rex server" :argv0 #"^rex$" :arg #"^server$" :no-arg other-rex-server-arg :profile-bin "rex"
    :fix {:cmd "rex-restart" :manual rex-restart-manual}}
   {:id "ghostty-rex" :label "ghostty-rex client" :arg #"build/ghostty-rex/bb\.edn$"
    :sources ["desktop/build/ghostty-rex/src/**" "desktop/build/ghostty-rex/bb.edn" "desktop/build/rexmux/sidecar/**"
              "desktop/lib/mux.clj" "desktop/configs/ghostty-rex/config.edn"]
    :fix {:cmd "rex -C ghostty-rex do mx.client.reload" :run [:rex-client-reload]}}
   ;; After the hub, so a refresh that reloads both has the new hub hand over.
   {:id "rexg-panes" :label "rexg-panes (Rex pane windows)" :argv0 #"^rexg-panes$" :profile-bin "rexg-panes"
    :sources ["desktop/configs/ghostty/**" "desktop/configs/ghostty-rex/pane"]
    :fix {:cmd "the ghostty-rex hub hands every pane window to a new rexg-panes, then the old one exits"
          :run [:rexg-panes-reload] :with-proc true}}
   ;; The one-window client's renderer, which M-x Client: reload starts anew.
   {:id "rexg-render" :label "rexg-render (one-window client)" :argv0 #"^rexg-render$" :no-arg #"^--relay$"
    :profile-bin "rexg-render"
    :fix {:cmd "rex -C ghostty-rex do mx.client.reload" :run [:rex-client-reload]}}
   ;; A pane window's relay when Ghostty draws the windows (config.edn :panes :ghostty).
   {:id "rexg-relay" :label "rexg-render relays (Ghostty pane windows)" :argv0 #"^rexg-render$" :arg #"^--relay$"
    :profile-bin "rexg-render"
    :fix {:cmd "close those pane windows, then Super+B shows every pane again" :manual "reopen the pane windows"}}
   ;; Tern, the editor and bbh's frontend (in a Rex pane under the name bbh):
   ;; tern-rows judges each one, its build and its config.
   {:id "tern" :label "Tern" :exe #"/bin/tern$" :profile-bin "tern" :own-rows true}])

(defn store-items
  "The /gnu/store items a string names."
  [s]
  (set (re-seq #"/gnu/store/[0-9a-z]{32}-[^/\s\"'=:]+" (str s))))

(defn short-name [item]
  (some-> item (str/replace #"^/gnu/store/[0-9a-z]{32}-" "")))

(defn- first-item
  "The first store item in STRS, in order: a program's own package before its arguments."
  [& strs]
  (some #(first (re-seq #"/gnu/store/[0-9a-z]{32}-[^/\s\"'=:]+" (str %))) strs))

(defn- package [item] (second (re-find #"^(.*?)(-[0-9][^-]*)*$" (or (short-name item) ""))))

(defn- current-of
  "What the current generation holds of the package ITEM belongs to."
  [closure item]
  (let [p (package item)]
    (some->> closure (filter #(= p (package %))) sort last short-name)))

(defn- by-pid [facts] (into {} (map (juxt :pid identity)) (:procs facts)))

(defn- loaded-ms
  "When the process last took its sources: its start, or a later refresh."
  [facts id start-ms]
  (max (or start-ms 0) (get-in facts [:stamps id] 0)))

(defn- old-items
  "Store items the process runs that the current system and Home no longer hold."
  [facts proc]
  (sort (remove (:closure facts) (store-items (str (:exe proc) " " (str/join " " (:argv proc)))))))

(defn- newer
  "[path ms] of the newest source changed after MS, or nil."
  [facts id ms]
  (let [[path t] (get-in facts [:sources id])]
    (when (and t (> t ms)) [path t])))

(defn- proc-why
  "Why PROC, part of component ID, runs old code, or nil."
  [facts id proc]
  (let [old (old-items facts proc)
        changed (newer facts id (loaded-ms facts id (:start-ms proc)))
        own (some (fn [[f t]] (when (> t (loaded-ms facts id (:start-ms proc))) f)) (:files proc))]
    (cond (:deleted? proc) "its executable was deleted"
          (seq old) (str "runs " (str/join ", " (map short-name old)) ", gone from the current generation")
          changed (str (first changed) " changed after it started")
          own (str own " changed after it started"))))

(defn- fix-for [spec proc]
  (let [{:keys [respawn with-proc] :as fix} (:fix spec)]
    (cond respawn {:cmd (str "restart: " (str/join " " (:argv proc))) :run [:respawn (:pid proc) (:argv proc)]}
          with-proc (-> fix (dissoc :with-proc) (update :run conj (:pid proc) (:start-ms proc) (:argv proc)))
          :else fix)))

(defn- profile-why
  "Why PROC runs another build than Home's profile has of the program BIN: its
  executable is a store file that the profile's link no longer resolves to."
  [facts bin proc]
  (let [want (get-in facts [:profile-bins bin])
        exe (:exe proc)]
    (when (and bin want exe (str/starts-with? exe "/gnu/store/") (not= exe want))
      (str "runs " (short-name (first (store-items exe))) ", Home has " (short-name (first (store-items want)))))))

(defn- row [m] (merge {:state :fresh} m))

(defn- matches?
  "Whether a process belongs to SPEC: :argv0 the program's file name, :arg one
  argument, :no-arg none, :exe its executable's path (for a program run under
  another name)."
  [spec {:keys [argv exe]}]
  (let [base (some-> (first argv) (str/replace #".*/" ""))]
    (and (seq argv)
         (or (not (:argv-count spec)) (<= (count argv) (:argv-count spec)))
         (if (:argv0 spec) (boolean (re-find (:argv0 spec) (or base ""))) true)
         (if (:arg spec) (boolean (some #(re-find (:arg spec) %) argv)) true)
         (if (:no-arg spec) (not-any? #(re-find (:no-arg spec) %) argv) true)
         (if (:exe spec) (boolean (re-find (:exe spec) (or exe ""))) true)
         (boolean (or (:argv0 spec) (:arg spec) (:exe spec))))))

(defn boot-row [{:keys [boot]}]
  (let [{:keys [current booted]} boot
        diff (sort (filter #(not= (get current %) (get booted %)) [:kernel :initrd :args :firmware]))]
    (row (cond-> {:id "boot" :label "kernel, initrd, firmware" :group :system
                  :running (short-name (:kernel booted)) :current (short-name (:kernel current))}
           (seq diff) (assoc :state :stale :why (str (str/join ", " (map name diff)) " differ from the booted system")
                             :fix {:cmd "sudo reboot" :manual "reboot"})))))

(defn system-row [{:keys [system config]}]
  (let [{:keys [current latest verified-ms]} system
        ;; A switch that found nothing to activate counts as one (T288).
        generation-ms (some->> [(:generation-ms system) verified-ms] (remove nil?) seq (apply max))
        [path t] config]
    (row (cond-> {:id "system" :label "system generation" :group :system
                  :running (short-name current) :current (short-name latest)}
           (not= current latest)
           (assoc :state :stale :why "the newest generation is not the active one"
                  :fix {:cmd "make system" :manual "make system (sudo)"})
           (and (= current latest) t generation-ms (> t generation-ms))
           (assoc :state :stale :why (str path " changed after the last switch")
                  :fix {:cmd "make system" :manual "make system (sudo)"})))))

(def obs-late-ms
  "The obs-collector timer samples each minute; three missed is down."
  (* 3 60 1000))

(defn obs-row
  "The obs collector, once it has written its store: down when it has not
  sampled for a while."
  [{:keys [obs now-ms]}]
  (when obs
    (let [age (- now-ms (:last-ms obs))]
      (row (cond-> {:id "obs-collector" :label "obs collector" :group :home
                    :running (str "last sample " (quot age 1000) " s ago")}
             (> age obs-late-ms)
             (assoc :state :down :why "no sample in the last three minutes"
                    :fix {:cmd "herd restart obs-collector" :run [:herd :home "obs-collector"]}))))))

(defn home-row [{:keys [home home-config]}]
  (let [{:keys [active latest in-system verified-ms]} home
        generation-ms (some->> [(:generation-ms home) verified-ms] (remove nil?) seq (apply max))
        [path t] home-config]
    (row (cond-> {:id "home" :label "Home generation" :group :home
                  :running (short-name active) :current (short-name latest)}
           (and (not= active latest) (not in-system))
           (assoc :state :stale :why "~/.guix-home is not the newest Home generation"
                  :fix {:cmd "make home" :manual "make home"})
           (and (= active latest) t generation-ms (> t generation-ms))
           (assoc :state :stale :why (str path " changed after the last make home")
                  :fix {:cmd "make home" :manual "make home"})))))

(defn- service-fix [restartable {:keys [scope name]}]
  (cond (and (= name "root") (= scope :system)) {:cmd "sudo reboot" :manual "reboot"}
        (= name "root") {:cmd "log out and back in" :manual "re-login: the home Shepherd runs every home service"}
        (and (= scope :home) (manual-home-services name))
        {:cmd (str "herd restart " name) :manual (manual-home-services name)}
        (= scope :home) {:cmd (str "herd restart " name) :run [:herd :home name]}
        (restartable name) {:cmd (str "sudo herd restart " name) :run [:herd :system name]}
        :else {:cmd (str "sudo herd restart " name " (or reboot)") :manual "needs your sudo password"}))

(def optional-stopped-services
  "Shepherd services configured with auto-start? #f (fallbacks): staying stopped
  while enabled is normal, though Shepherd disabling them is still surfaced."
  #{"kanata" "ydotoold" "bbh-emacs"})

(def crash-window-ms
  "A running service that exited crash-threshold times in this window is crash-looping."
  (* 5 60 1000))

(def crash-threshold 3)

(defn- recent-exits [now-ms exits]
  (when (and now-ms (seq exits))
    (let [cutoff (- now-ms crash-window-ms)]
      (vec (filter #(>= (:at %) cutoff) exits)))))

(defn- stopped-service-fix [restartable {:keys [scope name disabled?]} recent]
  (let [cmd (if (= scope :system)
              (if disabled?
                (str "sudo herd enable " name " && sudo herd start " name)
                (str "sudo herd start " name))
              (if disabled?
                (str "herd enable " name " && herd start " name)
                (str "herd start " name)))]
    (cond
      (seq recent) {:cmd cmd :manual "repeated recent exits; inspect log before restarting"}
      (and (= scope :home) (manual-home-services name)) {:cmd cmd :manual (manual-home-services name)}
      (= scope :home) {:cmd cmd :run [:herd-enable-start :home name]}
      (restartable name) {:cmd cmd :run [:herd-enable-start :system name]}
      :else {:cmd cmd :manual "needs your sudo password"})))

(defn service-rows
  "A row per Shepherd service: running ones with a process (catching stale code
  and crash loops) plus stopped/disabled ones that should be running."
  [facts claimed]
  (let [procs (by-pid facts)
        now-ms (:now-ms facts)
        restartable (set (:restartable facts))]
    (keep
     (fn [{:keys [scope name pid command stopped? disabled? exits] :as svc}]
       (cond
         stopped?
         (when (or disabled? (not (optional-stopped-services name)))
           (let [recent (recent-exits now-ms exits)]
             (row {:id (str (clojure.core/name scope) ":" name)
                   :label name :group scope :state :down
                   :running (if disabled? "disabled" "stopped")
                   :why (if disabled?
                          (str "stopped and disabled by Shepherd"
                               (when-let [r (:reason (last exits))] (str " (" r ")")))
                          "stopped")
                   :fix (stopped-service-fix restartable svc recent)})))
         (not (claimed name))
         (let [proc (cond-> (merge {:argv (str/split (or command "") #" ")} (procs pid))
                      ;; Guix loads each new Home config into the running Shepherd, so
                      ;; the one it started with going away is no reason to restart.
                      (= name "root") (update :argv #(vec (remove (fn [a] (str/ends-with? a "shepherd.conf")) %))))
               recent (recent-exits now-ms exits)
               why (proc-why facts (str "service:" name) proc)]
           (row (cond-> {:id (str (clojure.core/name scope) ":" name)
                         :label (if (= name "root") (str "Shepherd (" (clojure.core/name scope) ")") name)
                         :group scope :pid pid
                         :running (or (short-name (apply first-item (:exe proc) (:argv proc))) command)}
                  (>= (count recent) crash-threshold)
                  (assoc :state :down
                         :why (str "crash-looping: " (count recent) " exits in the last 5 min (" (:reason (last recent)) ")")
                         :fix {:cmd (str "check ~/.local/state/" name ".log") :manual "fix crash loop"})
                  (and (< (count recent) crash-threshold) why)
                  (assoc :state :stale :why why :fix (service-fix restartable svc)
                         :current (some->> (old-items facts proc) first (current-of (:closure facts)))))))))
     (:services facts))))

(defn- component-procs [facts spec]
  (let [svc (some #(when (= (:name %) (:service spec)) %) (:services facts))]
    (distinct (concat (when svc (keep #(when (= (:pid %) (:pid svc)) %) (:procs facts)))
                      (filter #(matches? spec %) (:procs facts))))))

(defn component-row [facts spec procs-of]
  (let [{:keys [id label of of-service fix note]} spec]
    (cond
      ;; Config a running process reads: stale when an input changed after it last loaded.
      (or of of-service)
      (let [host (if of (first (procs-of of))
                     (some (fn [s] (when (= (:name s) of-service) (some #(when (= (:pid %) (:pid s)) %) (:procs facts))))
                           (:services facts)))]
        (when host
          (let [since (loaded-ms facts id (:start-ms host))
                [path _] (newer facts id since)]
            (row (cond-> {:id id :label label :group :session :note note}
                   path (assoc :state :stale :why (str path " changed after it was loaded") :fix fix))))))
      :else
      (let [procs (procs-of id)
            stale (keep #(when-let [why (or (profile-why facts (:profile-bin spec) %) (proc-why facts id %))] [% why]) procs)]
        (cond
          (and (empty? procs) (:start spec) (seq (procs-of "hyprland")))
          (row {:id id :label label :group :session :state :down :why "not running in this Hyprland session"
                :fix {:cmd (str/join " " (:start spec)) :run [:respawn nil (:start spec)]}})
          (seq procs)
          (row (cond-> {:id id :label label :group :session :pid (str/join "," (map :pid procs)) :note note
                        :running (short-name (apply first-item (mapcat #(cons (:exe %) (:argv %)) procs)))}
                 (seq stale) (assoc :state :stale :why (second (first stale))
                                    :fix (fix-for spec (ffirst stale))
                                    :current (some->> (mapcat #(old-items facts %) procs) first (current-of (:closure facts)))))))))))

(defn script-rows
  "Other processes running a script from the repo that changed after they started."
  [facts claimed-pids]
  (for [proc (:procs facts)
        :when (and (seq (:files proc)) (not (claimed-pids (:pid proc))))
        :let [why (proc-why facts nil proc)]]
    (row (cond-> {:id (str "script:" (:pid proc)) :label (str/join " " (take 2 (map #(str/replace % #".*/" "") (rest (:argv proc)))))
                  :group :session :pid (:pid proc)}
           why (assoc :state :stale :why why
                      :fix {:cmd (str "restart: " (str/join " " (:argv proc))) :manual "restart it"})))))

(def session-var
  "Variables that name one login, terminal pane or agent session, so a saved copy
  goes stale or leaks (desktop/configs/doom/cli.el keeps them out of doom env)."
  #"^(HYPRLAND_|HL_|GHOSTTY_|REX_|TERM_PROGRAM|COLORTERM$|VTE_VERSION$|WINDOWID$|TMUX|ZELLIJ|KITTY_|WEZTERM_|NVIM$|DIRENV_|VIRTUAL_ENV|BBH_|WF_RUN$|CLAUDE)")

(defn- doom-env-why [{:keys [doom closure]}]
  (let [{:keys [env-vars env-ms env-text deny-ms]} doom
        old (sort (remove closure (store-items env-text)))
        bad (sort (filter #(re-find session-var %) env-vars))]
    (cond (seq bad) (str "it saved " (str/join ", " bad) ", which name one login, pane or agent session")
          (seq old) (str "it names " (str/join ", " (map short-name old)) ", gone from the current generation")
          (and env-ms deny-ms (> deny-ms env-ms)) "cli.el changed after it was written")))

(def doom-restart-only
  "Doom config a running Emacs cannot take live: init.el picks the modules and
  packages.el the packages, which Doom loads once at startup after doom sync."
  #{"desktop/configs/doom/init.el" "desktop/configs/doom/packages.el"})

(defn daemon-name
  "The server name an Emacs daemon's ARGV gives it: emacsclient -s takes it."
  [argv]
  (some #(when-let [[_ _ n] (re-find #"^--(fg-|bg-)?daemon(?:=(.*))?$" %)] (or n "server")) argv))

(defn emacs-rows
  "Per Emacs daemon: its Doom config, which make refresh reloads live through
  emacsclient unless init.el or packages.el changed, and the Doom env file it
  loaded, which refresh loads again once doom-rows has it fresh."
  [{:keys [doom] :as facts} daemons]
  (let [env-ok (and (:env-file doom) (:env-ms doom) (not (doom-env-why facts)))]
    (mapcat
     (fn [{:keys [pid argv start-ms]}]
       (let [server (daemon-name argv)
             cid (str "emacs-config:" server)
             eid (str "emacs-env:" server)
             since (loaded-ms facts cid start-ms)
             changed (sort (keep (fn [[f t]] (when (> t since) f)) (:doom-config facts)))
             restart (filter doom-restart-only changed)
             client (str "emacsclient -s " server " --eval ")
             restart-cmd (if (= server "bbh-super") "doom sync, then herd restart bbh-emacs" "doom sync, then restart this Emacs")]
         [(row (cond-> {:id cid :label (str "Emacs config (" server ")") :group :session :pid pid}
                 (seq restart)
                 (assoc :state :stale :why (str (first restart) " changed after it started; Doom loads modules and packages only at startup")
                        :fix {:cmd restart-cmd :manual "doom sync and an Emacs restart"})
                 (and (seq changed) (empty? restart))
                 (assoc :state :stale :why (str (str/join ", " (map #(str/replace % #"^desktop/configs/doom/" "") changed))
                                                " changed after it loaded them")
                        :fix {:cmd (str client "'(eng/reload-config)'") :run [:emacs server :config]})))
          (row (cond-> {:id eid :label (str "Emacs env (" server ")") :group :session :pid pid}
                 (and env-ok (> (:env-ms doom) (loaded-ms facts eid start-ms)))
                 (assoc :state :stale :why "the Doom env file changed after it loaded it"
                        :fix {:cmd (str client "'(eng/reload-env-file ...)'") :run [:emacs server :env (:env-file doom)]})))]))
     (filter #(daemon-name (:argv %)) daemons))))

(defn doom-rows [{:keys [doom] :as facts}]
  (when doom
    (let [{:keys [synced-ms sources-ms sources env-file]} doom
          why (doom-env-why facts)]
      [(row (cond-> {:id "doom-sync" :label "Doom packages" :group :home}
              (and sources-ms synced-ms (> sources-ms synced-ms))
              (assoc :state :stale :why (str sources " changed after the last doom sync")
                     :fix {:cmd "doom sync, then restart Emacs" :manual "doom sync and an Emacs restart"})))
       (row (cond-> {:id "doom-env" :label "Doom env file" :group :home}
              why (assoc :state :stale :why why
                         :fix (if env-file
                                {:cmd (str "doom env -r " env-file) :run [:doom-env env-file]}
                                {:cmd "doom sync" :manual "doom sync writes it"}))))])))

(def ghostty-new-surface-keys
  "Ghostty settings a reload leaves alone in open windows: its docs say they
  affect only new terminals, or cannot be reloaded, or they act when a surface
  starts its program."
  #{"language" "font-codepoint-map" "grapheme-width-method" "input" "scrollback-limit"
    "scrollback-limit-bytes" "scrollback-limit-lines" "window-padding-x" "window-padding-y"
    "window-vsync" "linux-cgroup" "linux-cgroup-memory-limit" "linux-cgroup-processes-limit"
    "linux-cgroup-hard-fail" "command" "initial-command" "shell-integration"
    "shell-integration-features" "working-directory" "env" "term" "wait-after-command"
    "gtk-single-instance" "class" "config-file" "config-default-files"})

(defn ghostty-settings
  "{key [value ...]} of a Ghostty config's TEXT, in order."
  [text]
  (reduce (fn [m [_ k v]] (update m k (fnil conj []) (str/trim v))) {}
          (re-seq #"(?m)^\s*([a-z0-9-]+)\s*=(.*)$" (or text ""))))

(defn ghostty-changed-keys [old new]
  (let [a (ghostty-settings old) b (ghostty-settings new)]
    (set (filter #(not= (a %) (b %)) (into (set (keys a)) (keys b))))))

(defn- ghostty-restart
  "How to restart a Ghostty of CLASS on its new build without losing work."
  [class]
  (case class
    "dev.engstrand.RexPane" {:cmd "close the pop-out windows (Rex keeps their panes; this Ghostty quits 10 minutes after the last), then pop out again"
                             :manual "close the pop-outs"}
    "dev.engstrand.Rex" {:cmd "M-x Client: quit, then Super+Return (Rex keeps the panes)" :manual "restart the Rex window"}
    {:cmd "quit this Ghostty and start it again" :manual "restart Ghostty"}))

(defn ghostty-rows
  "Per Ghostty process: stale when one of its config files changed after it last
  loaded them, and make refresh sends SIGUSR2, which Ghostty takes as reload_config
  for every window. Settings a reload cannot reach in open windows stay listed
  for this process, from the snapshot of what it last loaded. A Ghostty whose
  binary left the generation needs a restart, which only you can time."
  [{:keys [ghostty] :as facts}]
  (for [{:keys [pid start-ms class files text snapshot pending usr2?]} ghostty
        :let [old (seq (old-items facts (get (by-pid facts) pid {})))
              id (str "ghostty:" pid)
              since (loaded-ms facts id start-ms)
              changed (sort (keep (fn [[f t]] (when (and t (> t since)) f)) files))
              new-keys (sort (into (set pending)
                                   (when snapshot (filter ghostty-new-surface-keys (ghostty-changed-keys snapshot text)))))
              label (str "Ghostty (" (or class "default") ")")]]
    (row (cond-> {:id id :label label :group :session :pid pid}
           old
           (assoc :state :stale :current (current-of (:closure facts) (first old))
                  :why (str "runs " (str/join ", " (map short-name old)) ", gone from the current generation")
                  :fix (ghostty-restart class))
           (and (not old) (seq changed))
           (assoc :state :stale :why (str (first changed) " changed after it loaded it")
                  :fix (if usr2?
                         {:cmd (str "kill -USR2 " pid) :run [:ghostty-reload pid start-ms text new-keys]}
                         {:cmd "press Ctrl+Shift+Alt+R in its window" :manual "this Ghostty does not reload on SIGUSR2"}))
           (and (not old) (empty? changed) (seq pending))
           (assoc :state :stale
                  :why (str (str/join ", " pending) " changed; Ghostty applies it only to new windows and panes")
                  :fix {:cmd "open new windows; existing ones keep the old value until this Ghostty restarts"
                        :manual "new windows, or quit this Ghostty"})))))

(defn env-holder
  "Which long-lived parent of panes, buffers or services ARGV is, or nil."
  [argv]
  (let [base (str/replace (str (first argv)) #".*/" "")
        s (str/join " " argv)]
    (cond (and (= base "rex") (str/includes? s "server run") (not-any? #(re-find other-rex-server-arg %) argv)) "Rex server"
          (and (str/starts-with? base "emacs") (re-find #"--(fg-|bg-)?daemon" s)) "Emacs daemon"
          (str/includes? s "shepherd-for-home") "Home Shepherd"
          (= base "Hyprland") "Hyprland"
          (= base "river") "river")))

(def ca-fix
  {"Rex server" "rex-restart, which saves every pane, starts the server again with the session env and checks each pane and program came back"
   "Emacs daemon" "restart Emacs from a shell that has them"
   "Home Shepherd" "log out and in"
   "Hyprland" "log out and in"
   "river" "log out and in"})

(defn ca-env-row
  "Whether the processes everything else starts from hold SSL_CERT_FILE: without
  it git, jj, curl and guix in their children fail certificate checks (T219)."
  [{:keys [ca-env]}]
  (when (seq ca-env)
    (let [bad (remove :ok? ca-env)]
      (row (cond-> {:id "ca-env" :label "CA certificates in the session env" :group :session
                    :running (str (count (filter :ok? ca-env)) "/" (count ca-env) " have SSL_CERT_FILE")}
             (seq bad)
             (assoc :state :stale
                    :why (str (str/join ", " (map #(str (:label %) " " (:pid %)) bad))
                              (if (next bad) " lack" " lacks") " SSL_CERT_FILE, so git and jj in their children fail certificate checks")
                    :fix {:cmd (str/join "; " (distinct (map #(str (:label %) ": " (ca-fix (:label %))) bad)))
                          :manual (if (every? #(= "Rex server" (:label %)) bad)
                                    rex-restart-manual
                                    "restart them from the Guix session env")}))))))

(defn rex-autostart-row
  "Whether the compositor's session sets REX_AUTOSTART=false. Any rex command
  with autostart on, such as a key binding or rex typed in a plain Ghostty,
  starts a missing server with Rex's allowlist of the env, without
  SSL_CERT_FILE (T219); only ghostty-rex and rex-restart start it with the
  whole session env."
  [{:keys [ca-env]}]
  (when-let [wm (seq (filter #(#{"Hyprland" "river"} (:label %)) ca-env))]
    (let [bad (remove :autostart-off? wm)]
      (row (cond-> {:id "rex-autostart" :label "Rex autostart off in the session env" :group :session
                    :running (if (seq bad) "REX_AUTOSTART unset" "REX_AUTOSTART=false")}
             (seq bad)
             (assoc :state :stale
                    :why (str (str/join ", " (map #(str (:label %) " " (:pid %)) bad))
                              " started before Home set REX_AUTOSTART=false, so a rex command can start a Rex server without SSL_CERT_FILE")
                    :fix {:cmd "log out and in" :manual "re-login"}))))))

(defn links-row [{:keys [links]}]
  (when links
    (let [{:keys [missing]} links]
      (row (cond-> {:id "links" :label "config links in Home" :group :home}
             (seq missing)
             (assoc :state :stale
                    :why (str (count missing) " repo file(s) have no link, such as " (first missing))
                    :fix {:cmd "bb desktop/stow-home" :run [:stow]}))))))

(defn runtime-row
  "The runtime dir, a tmpfs of a tenth of RAM that sockets and Flatpak's private
  /tmp share: stale when apps left over 20 MB there (runtime-clean removes it) or
  it is over 70% full."
  [{:keys [runtime]}]
  (when-let [{:keys [dir size used leftover-bytes leftover-count]} runtime]
    (let [mb #(format "%.0f MB" (/ (double %) 1e6))
          full? (and size used (> used (* 0.7 size)))
          left? (> (or leftover-bytes 0) 20e6)]
      (row (cond-> {:id "runtime-dir" :label (str "runtime dir " dir) :group :session
                    :running (when size (str (mb used) " of " (mb size) " used"))}
             left? (assoc :state :stale
                          :why (str leftover-count " idle Flatpak /tmp entries hold " (mb leftover-bytes))
                          :fix {:cmd "runtime-clean" :run [:bin "runtime-clean"]})
             (and full? (not left?)) (assoc :state :stale
                                            :why (str "over 70% full, " (mb used) " of " (mb size) ", none of it idle leftovers")
                                            :fix {:cmd (str "du -xsh " dir "/* " dir "/.[a-z]*") :manual "find what holds it"}))))))

(defn extension-rows [{:keys [extensions] :as facts}]
  (for [{:keys [name src built-ms]} extensions
        :let [[path t] src
              since (max (or built-ms 0) (get-in facts [:stamps (str "ext:" name)] 0))]]
    (row (cond-> {:id (str "ext:" name) :label (str "Chrome extension " name) :group :session}
           (and t (> t since))
           (assoc :state :stale :why (str path " changed after the last build")
                  :fix {:cmd (str "ext-reload " name) :run [:bin "ext-reload" name] :stamp (str "ext:" name)})))))

(defn bbh-role
  "What a process running bbh code (an argument ending in build/bbh/bb.edn) is:
  :controller (bbh super serve), :host (bbh super host, which hosts the sessions
  when Tern is the frontend), :acp (a session, hosted by an Emacs or the host),
  :repl (the session's nREPL child), :mcp (the MCP server its claude starts) or
  :other."
  [argv]
  (when (some #(re-find #"build/bbh/bb\.edn$" %) argv)
    (let [after (fn [x] (second (drop-while #(not= x %) argv)))]
      (cond (and (= "bbh.main" (after "-m")) (= "super" (after "bbh.main")) (= "serve" (after "super"))) :controller
            (and (= "bbh.main" (after "-m")) (= "super" (after "bbh.main")) (= "host" (after "super"))) :host
            (and (= "bbh.main" (after "-m")) (= "acp" (after "bbh.main"))) :acp
            (= "bbh.mcp" (after "-m")) :mcp
            (some #(str/includes? % "babashka.nrepl.server") argv) :repl
            :else :other))))

(defn- session-id [argv]
  (let [after (fn [x] (second (drop-while #(not= x %) argv)))]
    (or (after "--id") (after "--resume"))))

(defn- reload-order
  "FILES' namespaces, each after the ones among them it requires (NS-DEPS file
  to namespaces), so a reload sees its dependencies' new code."
  [files ns-of deps]
  (loop [out [] todo (set files)]
    (if (empty? todo)
      (mapv ns-of out)
      (let [ready (or (seq (sort (filter (fn [f] (not-any? #(and (todo %) (not= f %)) (get deps f #{}))) todo)))
                      (sort todo))]
        (recur (into out ready) (reduce disj todo ready))))))

(defn bbh-rows
  "Rows for the processes running bbh code: the controller, which restarts
  itself once idle, and each session (the Router, a Worker, or one of yours) with
  its acp, REPL and MCP server. A session whose only changed code is namespaces its
  REPL loads that hold no state is hot-reloaded there; otherwise the Router
  restarts through the controller once idle, a Worker keeps its code until it
  ends, and your own sessions are yours to restart. A session process whose
  parent died is a leftover, which refresh kills."
  [{:keys [bbh procs stamps] :as facts}]
  (let [{:keys [src loads reloadable ports router-request] ns-of :ns deps :deps} bbh
        pids (into {} (map (juxt :pid identity)) procs)
        mine (keep #(when-let [r (bbh-role (:argv %))] (assoc % :role r)) procs)
        ;; Shepherd runs as guile with the shepherd script as an argument.
        shepherd? (fn [p] (or (= 1 (:ppid p)) (some #(re-find #"(^|/)shepherd$" %) (take 3 (get-in pids [(:ppid p) :argv])))))
        acp-of (fn [p] (loop [q p n 0] (cond (nil? q) nil (= :acp (:role q)) q (> n 3) nil
                                               :else (recur (some-> (pids (:ppid q)) (#(assoc % :role (bbh-role (:argv %))))) (inc n)))))
        changed (fn [p since] (sort (filter #(> (or (get src %) 0) since) (get loads (:role p)))))
        since (fn [p] (max (or (:start-ms p) 0) (get stamps (str "bbh-repl:" (:pid p)) 0)))
        why-of (fn [p] (or (when-let [old (seq (sort (remove (:closure facts) (store-items (:exe p)))))]
                             (str "runs " (str/join ", " (map short-name old)) ", gone from the current generation"))
                           (when-let [f (first (changed p (since p)))] (str f " changed after it started"))))
        pending (fn [m text cmd] (assoc m :state :pending :fix {:pending text :cmd cmd}))
        leftover? (fn [p] (and (#{:acp :repl :mcp} (:role p)) (:ppid p) (or (nil? (pids (:ppid p))) (shepherd? p))))
        sessions (group-by #(when-let [a (acp-of %)] (or (session-id (:argv a)) (str "pid " (:pid a))))
                           (filter #(and (#{:acp :repl :mcp} (:role %)) (not (leftover? %))) mine))]
    (concat
     (for [p mine :when (= :controller (:role p)) :let [why (why-of p)]]
       (row (cond-> {:id "bbh:controller" :label "bbh controller (bbh-super)" :group :home :pid (:pid p)}
              why (-> (assoc :why why :note "herd restart bbh-super restarts only the controller; sessions run in the bbh-super Emacs")
                      (pending (if (str/starts-with? why "runs ") "herd restart bbh-super when no Worker is mid-call" "restart pending until idle")
                               "nothing: it exits once its source changed and no request is in flight, and Shepherd respawns it")))))
     ;; Restarting the host ends the sessions it runs, so it waits for you.
     (for [p mine :when (= :host (:role p)) :let [why (why-of p)]]
       (row (cond-> {:id "bbh:host" :label "bbh host (bbh-host, Tern's sessions)" :group :home :pid (:pid p)}
              why (assoc :state :stale :why why
                         :fix {:cmd "herd restart bbh-host once no Worker is mid-task"
                               :manual (manual-home-services "bbh-host")}))))
     (for [[conv ps] (sort-by key (dissoc sessions nil))
           :let [router? (= "router" conv)
                 worker? (str/starts-with? conv "super-W")
                 stale (keep #(when-let [w (why-of %)] [% w]) ps)
                 repl (some #(when (= :repl (:role %)) %) ps)
                 hot (when (and repl (= [repl] (map first stale)) (ports (:pid repl)))
                       (let [fs (changed repl (since repl))]
                         (when (and (seq fs) (every? #(and (reloadable %) (ns-of %)) fs)
                                    (not (str/starts-with? (second (first stale)) "runs ")))
                           fs)))
                 [p why] (first stale)
                 base {:id (str "bbh:" conv) :group :session :pid (str/join "," (sort (map :pid ps)))
                       :label (cond router? "bbh Router session" worker? (str "bbh Worker session " (subs conv 6)) :else (str "bbh session " conv))}]]
       (row (cond
              (empty? stale) base
              hot (let [nss (reload-order hot ns-of deps)]
                    (assoc base :state :stale :why (str why " (its REPL)")
                           :fix {:cmd (str "reload " (str/join " " nss) " in its REPL")
                                 :run [:nrepl-reload (ports (:pid repl)) nss] :stamp (str "bbh-repl:" (:pid repl))}))
              (and router? router-request)
              (pending (assoc base :why (str why " (its " (name (:role p)) ")")) "restart pending until idle"
                       "the controller reopens the Router on its conversation once no turn runs and its mailbox is empty")
              router?
              (assoc base :state :stale :why (str why " (its " (name (:role p)) ")")
                     :fix {:cmd "restart the Router once idle: the controller drains it and resumes its conversation"
                           :run [:router-restart why]})
              worker?
              (pending (assoc base :why (str why " (its " (name (:role p)) ")")) "takes the new code when this Worker ends"
                       "nothing: a running Worker keeps its session; its next session, or the next Worker, runs the new code")
              :else
              (assoc base :state :stale :why (str why " (its " (name (:role p)) ")")
                     :fix {:cmd (str "restart it; bbh --resume " conv " continues the conversation") :manual "restart this bbh session"}))))
     (for [p mine :when (leftover? p)]
       (row {:id (str "bbh:leftover:" (:pid p)) :label (str "leftover bbh " (name (:role p))) :group :session :pid (:pid p)
             :state :stale :why (str "its session is gone: its parent " (if (pids (:ppid p)) "is Shepherd" "exited"))
             :fix {:cmd (str "kill " (:pid p)) :run [:kill (:pid p) (:start-ms p)]}})))))

(defn dusk-core?
  "A Dusk core: the Rust binary as the daemon, not as a dusk msg or dmenu client."
  [{:keys [argv exe]}]
  (and (= "dusk" (str/replace (str (or exe (first argv))) #".*/" ""))
       (not (#{"msg" "dmenu" "help" "-h" "--help"} (second argv)))))

(defn dusk-runtime?
  "The bb a Dusk core runs its Lisp in (desktop/build/dusk/runtime)."
  [{:keys [argv]}]
  (boolean (some #{"dusk.runtime"} argv)))

(defn dusk-runtime-dir
  "The runtime directory, first on a Dusk bb's classpath."
  [{:keys [argv]}]
  (some->> (second (drop-while #(not= "--classpath" %) argv)) (re-find #"^[^:]*")))

(defn dusk-rows
  "Rows for each Dusk running this repo's runtime, which is two processes: its
  Rust core draws the surfaces and keeps notifications, and its bb child runs the
  shell config, kanata's layer per app, the which-key panel and the launcher.
  The core restarts only for a new binary. The bb reloads changed code in place
  (desktop/lib/dusk/reload.clj) unless a change or a bb gone from the generation
  needs a new bb, which the core starts while its surfaces stay. With no Dusk in
  a running Hyprland, Dusk is down."
  [{:keys [dusk procs] :as facts} hyprland?]
  (if (and hyprland? (not-any? dusk-core? procs))
    [(row {:id "dusk" :label "Dusk shell, keys and launcher" :group :session :state :down
           :why "not running in this Hyprland session"
           :fix {:cmd "~/.local/bin/dusk" :run [:dusk-start]}})]
    (mapcat
     (fn [{:keys [core runtime files]}]
       (let [pid (:pid core)
             core-why (cond (:deleted? core) "its binary was rebuilt after it started"
                            (and (:exe-ms core) (:start-ms core) (> (:exe-ms core) (:start-ms core)))
                            "its binary changed after it started")
             id (str "dusk:" pid)
             since (loaded-ms facts id (:start-ms runtime))
             changed (sort (keep (fn [[f t]] (when (and t (> t since)) f)) files))
             {:keys [restart]} (dusk.reload/plan changed)
             old (seq (old-items facts runtime))
             restart-fix {:cmd "restart Dusk's bb: the core keeps its surfaces and starts a new one"
                          :run [:dusk-restart-runtime pid (:pid runtime)]}
             base {:id id :label "Dusk bb (shell, keys, launcher)" :group :session :pid (:pid runtime)
                   :running (short-name (first-item (:exe runtime)))}]
         (cons
          (row (cond-> {:id (str "dusk-core:" pid) :label "Dusk core (surfaces, notifications)" :group :session :pid pid}
                 core-why (assoc :state :stale :why core-why
                                 :fix {:cmd "restart Dusk with its own arguments and environment" :run [:dusk-restart-core pid]})))
          (when runtime
            [(row (cond
                    old (assoc base :state :stale :fix restart-fix :current (current-of (:closure facts) (first old))
                               :why (str "runs " (str/join ", " (map short-name old)) ", gone from the current generation"))
                    (seq restart) (assoc base :state :stale :fix restart-fix
                                         :why (str (first restart) " changed after it started; it holds the bb's main loop"))
                    (seq changed) (assoc base :state :stale
                                         :why (str (str/join ", " (map #(str/replace % #"^desktop/" "") changed))
                                                   " changed after it loaded them")
                                         :fix {:cmd "reloads live over dusk msg eval (desktop/lib/dusk/reload.clj)"
                                               :run [:dusk-reload pid changed]})
                    :else base))]))))
     dusk)))

(defn tern-rows
  "Each running Tern (T252), from its $XDG_RUNTIME_DIR/tern/PID.edn. On another
  build than Home's, make refresh has it restart on the new one in place (as SPC
  q r in it does): same pid and pane, its files reopened at their cursors. It
  refuses while busy or holding typed text; one from before restarts in place
  has no PID.edn and needs quitting. Its config, init.clj, loads when saved;
  when reload-on-save is off, refresh has it load the file again, and a load
  that failed (it kept the config before) waits for a fixed file."
  [{:keys [tern] :as facts} procs]
  (mapcat
   (fn [p]
     (let [pid (:pid p)
           r (get tern pid)
           what (if (:bbh r) (str "Tern (bbh " (:bbh r) ")") "Tern")
           why (or (profile-why facts "tern" p) (proc-why facts "tern" p))
           {:keys [mtime ok? error]} (:config r)
           init-ms (:init-ms r)]
       [(row (cond-> {:id (str "tern:" pid) :label what :group :session :pid pid
                      :running (short-name (first-item (:exe p)))}
               why (assoc :state :stale :why why
                          :current (some->> (old-items facts p) first (current-of (:closure facts)))
                          :fix (if r
                                 {:cmd "it restarts on the new build in place, keeping its files (SPC q r in it)"
                                  :run [:tern-restart pid]}
                                 {:cmd "quit it and start it again (bbh inbox for the Inbox); it predates restarts in place"
                                  :manual "restart Tern"}))))
        (when (and r init-ms)
          (row (cond-> {:id (str "tern-config:" pid) :label (str what " config") :group :session :pid pid}
                 (or (nil? mtime) (> init-ms mtime))
                 (assoc :state :stale :why (str (:init r) " changed after it loaded it")
                        :fix {:cmd "it loads init.clj again (SPC h r r)" :run [:tern-reload pid]})
                 (and mtime (<= init-ms mtime) (false? ok?))
                 (assoc :state :stale :why (str error "; it kept the config before")
                        :fix {:cmd "fix init.clj and save it: Tern loads it then" :manual "fix init.clj"}))))]))
   procs))

(defn assess
  "Rows for every component FACTS describe, in display order."
  [facts]
  (let [specs (remove #(or (:of %) (:of-service %)) components)
        procs-of (into {} (for [s specs] [(:id s) (component-procs facts s)]))
        claimed (conj (set (keep :service components)) "bbh-super" "bbh-host")
        dusk-pids (set (keep :pid (filter #(or (dusk-core? %) (dusk-runtime? %)) (:procs facts))))
        claimed-pids (-> (into dusk-pids (keep :pid (:services facts)))
                         (into (map :pid (apply concat (vals procs-of))))
                         (into (keep #(when (bbh-role (:argv %)) (:pid %)) (:procs facts))))]
    (vec (concat [(boot-row facts) (system-row facts) (home-row facts)]
                 (keep identity [(links-row facts) (ca-env-row facts) (rex-autostart-row facts) (obs-row facts) (runtime-row facts)])
                 (service-rows facts claimed)
                 (keep #(component-row facts % procs-of) (remove :own-rows components))
                 (keep identity (tern-rows facts (get procs-of "tern")))
                 (dusk-rows facts (seq (procs-of "hyprland")))
                 (doom-rows facts)
                 (emacs-rows facts (get procs-of "emacs"))
                 (ghostty-rows facts)
                 (extension-rows facts)
                 (bbh-rows facts)
                 (script-rows facts claimed-pids)))))

(defn summary
  "Counts and the stale rows split by whether refresh can fix them. Pending rows
  run old code that something already scheduled to replace, such as the bbh
  controller's restart once idle: they need neither refresh nor you."
  [rows]
  (let [stale (filter #(#{:stale :down} (:state %)) rows)]
    {:total (count rows) :stale (count stale)
     :auto (filter #(get-in % [:fix :run]) stale)
     :manual (remove #(get-in % [:fix :run]) stale)
     :pending (filter #(= :pending (:state %)) rows)}))
