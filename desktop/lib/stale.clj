;; What runs stale after a change in ~/guix, and the command that refreshes it.
;; desktop/bin/stale collects facts (profiles, Shepherd services, processes, file
;; times) into one map; assess turns them into rows without touching the system,
;; so desktop/build/stale/test.bb can feed it made-up profiles and processes.
(ns stale
  (:require [clojure.string :as str]))

(def manual-home-services
  "Home services a refresh leaves alone: varv-host hosts the super-agent's
  Router and Workers. varv-super, its controller, has varv-rows."
  {"varv-host" "ends the Router and every Worker it hosts"})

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
  globs (globs in :source-root when it names another checkout, which its
  :source-env variable overrides) whose newest change the process must have
  started after; :inputs are
  absolute paths, compared by the time their link changed."
  ;; segel builds from its own checkout (modules/engstrand/packages/segel.scm),
  ;; so a change there needs make system first (T363: a session from before the
  ;; xdg_popup fix showed no menus while make status said fresh). segel-fix
  ;; picks how the session catches up with the system's segel, never a re-login.
  [{:id "segel" :label "segel" :argv0 #"^segel$" :no-arg #"^(ctl|--(headless|headless-eval|nested|eval|build-info)|reload|restart)$"
    :source-root "~/projects/segel" :source-env "SEGEL_DIR"
    :sources ["src/**" "build.zig" "build.zig.zon" "guix.scm" "protocols/**"]
    :by-build true}
   {:id "roder-config" :label "roder remaps" :of-service "roder"
    :inputs ["/etc/roder"]
    :fix {:cmd "roder reload" :run [:sh "roder" "reload"]}}
   {:id "rex-server" :label "Rex server" :argv0 #"^rex$" :arg #"^server$" :no-arg other-rex-server-arg :profile-bin "rex"
    :fix {:cmd "rex-restart" :manual rex-restart-manual}}
   {:id "brygga" :label "brygga client" :arg #"build/brygga/bb\.edn$"
    :sources ["desktop/build/brygga/src/**" "desktop/build/brygga/bb.edn" "desktop/build/rexmux/src/**"
              "desktop/lib/mux.clj" "desktop/configs/brygga/config.edn"]
    :fix {:cmd "rex -C brygga do mx.client.reload" :run [:rex-client-reload]}}
   ;; After the hub, so a refresh that reloads both has the new hub hand over.
   {:id "brygga-panes" :label "brygga-panes (Rex pane windows)" :argv0 #"^brygga-panes$" :profile-bin "brygga-panes"
    :sources ["desktop/configs/ghostty/**" "desktop/configs/brygga/pane"]
    :fix {:cmd "the brygga hub hands every pane window to a new brygga-panes, then the old one exits"
          :run [:brygga-panes-reload] :with-proc true}}
   ;; The one-window client's renderer, which M-x Client: reload starts anew.
   {:id "brygga-render" :label "brygga-render (one-window client)" :argv0 #"^brygga-render$" :no-arg #"^--relay$"
    :profile-bin "brygga-render"
    :fix {:cmd "rex -C brygga do mx.client.reload" :run [:rex-client-reload]}}
   ;; A pane window's relay when Ghostty draws the windows (config.edn :panes :ghostty).
   {:id "brygga-relay" :label "brygga-render relays (Ghostty pane windows)" :argv0 #"^brygga-render$" :arg #"^--relay$"
    :profile-bin "brygga-render"
    :fix {:cmd "close those pane windows, then Super+B shows every pane again" :manual "reopen the pane windows"}}
   ;; Tern, the editor and varv's frontend (in a Rex pane under the name varv):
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
  "The obs-collector loop samples each minute; three missed is down."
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
  (let [{:keys [active latest verified-ms]} home
        generation-ms (some->> [(:generation-ms home) verified-ms] (remove nil?) seq (apply max))
        [path t] home-config]
    (row (cond-> {:id "home" :label "Home generation" :group :home
                  :running (short-name active) :current (short-name latest)}
           (not= active latest)
           (assoc :state :stale :why "~/.guix-home is not the newest Home generation"
                  :fix {:cmd "make home" :manual "make home"})
           (and (= active latest) t generation-ms (> t generation-ms))
           (assoc :state :stale :why (str path " changed after the last make home")
                  :fix {:cmd "make home" :manual "make home"})))))

(defn- service-fix [restartable {:keys [scope name]}]
  (cond (and (= name "root") (= scope :system)) {:cmd "sudo reboot" :manual "reboot"}
        ;; TODO(T315): under elogind linger (Guix bug 76998, PR 12720) a re-login
        ;; no longer restarts the Home Shepherd; see docs/shepherd-multi-login.html,
        ;; then point this at home-shepherd-restart.
        (= name "root") {:cmd "log out and back in" :manual "re-login: the home Shepherd runs every home service"}
        (and (= scope :home) (manual-home-services name))
        {:cmd (str "herd restart " name) :manual (manual-home-services name)}
        (= scope :home) {:cmd (str "herd restart " name) :run [:herd :home name]}
        (restartable name) {:cmd (str "sudo herd restart " name) :run [:herd :system name]}
        :else {:cmd (str "sudo herd restart " name " (or reboot)") :manual "needs your sudo password"}))

(def optional-stopped-services
  "Shepherd services configured with auto-start? #f (fallbacks): staying stopped
  while enabled is normal, though Shepherd disabling them is still surfaced."
  #{"kanata" "ydotoold" "varv-emacs"})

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

(def segel-restart-manual
  "Why make refresh leaves segel restart to you: it closes every window."
  "segel restart closes every window, though you stay logged in; segel then reopens Chrome and the Rex panes where they were")

(defn segel-fix
  "How the running segel catches up with the system profile's, from both
  build ids ({:core :clj}, segel --build-info; :running nil for a segel that
  has none): nil when it runs that build, segel reload when only its Clojure
  differs, else segel restart (Zig, snabb or a library changed)."
  [{:keys [running profile]}]
  (cond (and running profile (= running profile)) nil
        (and running profile (= (:core running) (:core profile)))
        ;; Its own stamp: a reload brings in the system's build, not the
        ;; checkout's, so changes there still count from segel's start.
        {:cmd "segel reload (Clojure only: windows stay)" :run [:segel-reload] :stamp "segel-reload"}
        :else {:cmd "segel restart" :manual segel-restart-manual}))

(defn- by-build-row
  "segel's row once its process PROC is judged stale for WHY. A change in its
  checkout newer than the system generation wants make system first; else a
  build the system profile has replaced wants segel-fix's, and none when the
  session already runs it (segel reload applied its Clojure)."
  [facts r proc why]
  (let [fix (segel-fix (:segel facts))
        [path t] (newer facts (:id r) (loaded-ms facts (:id r) (:start-ms proc)))
        built-ms (some->> [(get-in facts [:system :generation-ms]) (get-in facts [:system :verified-ms])] (remove nil?) seq (apply max))]
    (cond
      ;; A change the system's segel already has needs no make system.
      (and path (not (and built-ms (< t built-ms))))
      (assoc r :state :stale :why (str path " changed after it started")
             :fix {:cmd "make system, then make refresh" :manual "make system (sudo)"})
      fix (assoc r :state :stale :why why :fix fix)
      :else (assoc r :running (str (:running r) ", running the system's build")))))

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
          (and (empty? procs) (:start spec) (seq (procs-of "segel")))
          (row {:id id :label label :group :session :state :down :why "not running in this segel session"
                :fix {:cmd (str/join " " (:start spec)) :run [:respawn nil (:start spec)]}})
          (seq procs)
          (let [r {:id id :label label :group :session :pid (str/join "," (map :pid procs)) :note note
                   :running (short-name (apply first-item (mapcat #(cons (:exe %) (:argv %)) procs)))}
                current (some->> (mapcat #(old-items facts %) procs) first (current-of (:closure facts)))]
            (row (cond
                   (empty? stale) r
                   (:by-build spec) (cond-> (by-build-row facts r (ffirst stale) (second (first stale)))
                                      current (assoc :current current))
                   :else (assoc r :state :stale :why (second (first stale))
                                :fix (fix-for spec (ffirst stale)) :current current)))))))))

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
          (str/includes? s "shepherd-for-home") "Home Shepherd"
          (and (= base "segel") (not-any? #(re-find #"^(ctl|--(headless|headless-eval|nested|eval))$" %) (rest argv))) "segel")))

(def ca-fix
  {"Rex server" "rex-restart, which saves every pane, starts the server again with the session env and checks each pane and program came back"
   ;; TODO(T315): home-shepherd-restart once elogind linger is on; see
   ;; docs/shepherd-multi-login.html.
   "Home Shepherd" "log out and in"
   ;; segel-session hands each segel it starts the login's env: a restart
   ;; keeps what the login lacked.
   "segel" "log out and in"})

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
  SSL_CERT_FILE (T219); only brygga and rex-restart start it with the
  whole session env."
  [{:keys [ca-env]}]
  (when-let [wm (seq (filter #(= "segel" (:label %)) ca-env))]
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
                    :fix {:cmd "snabb desktop/stow-home" :run [:stow]}))))))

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

(defn varv-role
  "What a process running varv code (an argument ending in varv/bb.edn, varv's checkout
  ~/projects/varv) is:
  :controller (varv super serve), :host (varv super host, which hosts the
  sessions), :acp (a session in the host),
  :repl (the session's nREPL child), :mcp (the MCP server its claude starts) or
  :other."
  [argv]
  (when (some #(re-find #"(?:^|/)varv/bb\.edn$" %) argv)
    (let [after (fn [x] (second (drop-while #(not= x %) argv)))]
      (cond (and (= "varv.main" (after "-m")) (= "super" (after "varv.main")) (= "serve" (after "super"))) :controller
            (and (= "varv.main" (after "-m")) (= "super" (after "varv.main")) (= "host" (after "super"))) :host
            (and (= "varv.main" (after "-m")) (= "acp" (after "varv.main"))) :acp
            (= "varv.mcp" (after "-m")) :mcp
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

(defn varv-rows
  "Rows for the processes running varv code: the controller, which restarts
  itself once idle, and each session (the Router, a Worker, or one of yours) with
  its acp, REPL and MCP server. A session whose only changed code is namespaces its
  REPL loads that hold no state is hot-reloaded there; otherwise the Router
  restarts through the controller once idle, a Worker keeps its code until it
  ends, and your own sessions are yours to restart. A session process whose
  parent died is a leftover, which refresh kills."
  [{:keys [varv procs stamps] :as facts}]
  (let [{:keys [src loads reloadable ports router-request] ns-of :ns deps :deps} varv
        pids (into {} (map (juxt :pid identity)) procs)
        mine (keep #(when-let [r (varv-role (:argv %))] (assoc % :role r)) procs)
        ;; Shepherd runs as guile with the shepherd script as an argument.
        shepherd? (fn [p] (or (= 1 (:ppid p)) (some #(re-find #"(^|/)shepherd$" %) (take 3 (get-in pids [(:ppid p) :argv])))))
        acp-of (fn [p] (loop [q p n 0] (cond (nil? q) nil (= :acp (:role q)) q (> n 3) nil
                                               :else (recur (some-> (pids (:ppid q)) (#(assoc % :role (varv-role (:argv %))))) (inc n)))))
        changed (fn [p since] (sort (filter #(> (or (get src %) 0) since) (get loads (:role p)))))
        since (fn [p] (max (or (:start-ms p) 0) (get stamps (str "varv-repl:" (:pid p)) 0)))
        why-of (fn [p] (or (when-let [old (seq (sort (remove (:closure facts) (store-items (:exe p)))))]
                             (str "runs " (str/join ", " (map short-name old)) ", gone from the current generation"))
                           (when-let [f (first (changed p (since p)))] (str f " changed after it started"))))
        pending (fn [m text cmd] (assoc m :state :pending :fix {:pending text :cmd cmd}))
        leftover? (fn [p] (and (#{:acp :repl :mcp} (:role p)) (:ppid p) (or (nil? (pids (:ppid p))) (shepherd? p))))
        sessions (group-by #(when-let [a (acp-of %)] (or (session-id (:argv a)) (str "pid " (:pid a))))
                           (filter #(and (#{:acp :repl :mcp} (:role %)) (not (leftover? %))) mine))]
    (concat
     (for [p mine :when (= :controller (:role p)) :let [why (why-of p)]]
       (row (cond-> {:id "varv:controller" :label "varv controller (varv-super)" :group :home :pid (:pid p)}
              why (-> (assoc :why why :note "herd restart varv-super restarts only the controller; sessions run in varv-host")
                      (pending (if (str/starts-with? why "runs ") "herd restart varv-super when no Worker is mid-call" "restart pending until idle")
                               "nothing: it exits once its source changed and no request is in flight, and Shepherd respawns it")))))
     ;; Restarting the host ends the sessions it runs, so it waits for you.
     (for [p mine :when (= :host (:role p)) :let [why (why-of p)]]
       (row (cond-> {:id "varv:host" :label "varv host (varv-host, Tern's sessions)" :group :home :pid (:pid p)}
              why (assoc :state :stale :why why
                         :fix {:cmd "herd restart varv-host once no Worker is mid-task"
                               :manual (manual-home-services "varv-host")}))))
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
                 base {:id (str "varv:" conv) :group :session :pid (str/join "," (sort (map :pid ps)))
                       :label (cond router? "varv Router session" worker? (str "varv Worker session " (subs conv 6)) :else (str "varv session " conv))}]]
       (row (cond
              (empty? stale) base
              hot (let [nss (reload-order hot ns-of deps)]
                    (assoc base :state :stale :why (str why " (its REPL)")
                           :fix {:cmd (str "reload " (str/join " " nss) " in its REPL")
                                 :run [:nrepl-reload (ports (:pid repl)) nss] :stamp (str "varv-repl:" (:pid repl))}))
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
                     :fix {:cmd (str "restart it; varv --resume " conv " continues the conversation") :manual "restart this varv session"}))))
     (for [p mine :when (leftover? p)]
       (row {:id (str "varv:leftover:" (:pid p)) :label (str "leftover varv " (name (:role p))) :group :session :pid (:pid p)
             :state :stale :why (str "its session is gone: its parent " (if (pids (:ppid p)) "is Shepherd" "exited"))
             :fix {:cmd (str "kill " (:pid p)) :run [:kill (:pid p) (:start-ms p)]}})))))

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
           what (if (:varv r) (str "Tern (varv " (:varv r) ")") "Tern")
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
                                 {:cmd "quit it and start it again (varv inbox for the Inbox); it predates restarts in place"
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
        claimed (conj (set (keep :service components)) "varv-super" "varv-host")
        claimed-pids (-> (set (keep :pid (:services facts)))
                         (into (map :pid (apply concat (vals procs-of))))
                         (into (keep #(when (varv-role (:argv %)) (:pid %)) (:procs facts))))]
    (vec (concat [(boot-row facts) (system-row facts) (home-row facts)]
                 (keep identity [(links-row facts) (ca-env-row facts) (rex-autostart-row facts) (obs-row facts) (runtime-row facts)])
                 (service-rows facts claimed)
                 (keep #(component-row facts % procs-of) (remove :own-rows components))
                 (keep identity (tern-rows facts (get procs-of "tern")))
                 (ghostty-rows facts)
                 (extension-rows facts)
                 (varv-rows facts)
                 (script-rows facts claimed-pids)))))

(defn summary
  "Counts and the stale rows split by whether refresh can fix them. Pending rows
  run old code that something already scheduled to replace, such as the varv
  controller's restart once idle: they need neither refresh nor you."
  [rows]
  (let [stale (filter #(#{:stale :down} (:state %)) rows)]
    {:total (count rows) :stale (count stale)
     :auto (filter #(get-in % [:fix :run]) stale)
     :manual (remove #(get-in % [:fix :run]) stale)
     :pending (filter #(= :pending (:state %)) rows)}))
