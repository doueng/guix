#!/usr/bin/env bb
;; make status's staleness rules (desktop/lib/stale.clj) on made-up facts, and its
;; collector (desktop/lib/stale/collect.clj) on a made-up /proc, profiles and herd.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[stale] '[stale.collect :as collect] '[stale.panes :as panes] '[runtime-dir])

(defn item [name] (str "/gnu/store/" (apply str (repeat 32 "a")) "-" name))
(def old-bb (str/replace (item "babashka-1.0") "aaaa" "bbbb"))
(def new-bb (item "babashka-1.1"))

(def base
  {:boot {:current {:kernel (item "linux-7.2/Image") :initrd "i" :args "a"}
          :booted {:kernel (item "linux-7.2/Image") :initrd "i" :args "a"}}
   :system {:current (item "system") :latest (item "system") :generation-ms 5000}
   :config ["modules/a.scm" 4000]
   :home {:active (item "home") :latest (item "home")}
   :closure #{new-bb (item "kanata-1.11") (item "emacs-31")}
   :services [] :procs [] :sources {} :stamps {} :restartable #{"tailscaled" "kanata"}})

(defn row [facts id] (some #(when (= id (:id %)) %) (stale/assess facts)))
(defn stale? [r] (= :stale (:state r)))
(defn auto? [r] (some? (get-in r [:fix :run])))

(defn dusk-facts
  "A Dusk: core 60, its bb 61, both started at 1000, and CHANGED the times of the
  files its bb loads."
  [changed]
  (let [core {:pid 60 :ppid 5 :start-ms 1000 :exe "/r/desktop/build/dusk/target/release/dusk" :exe-ms 900
              :argv ["/r/desktop/bin/../build/dusk/target/release/dusk"] :files {"desktop/build/dusk/target/release/dusk" 900}}
        rt {:pid 61 :ppid 60 :start-ms 1000 :exe (str new-bb "/bin/bb") :files {}
            :argv ["bb" "--classpath" "/r/desktop/build/dusk/runtime:/h/.config/dusk" "-m" "dusk.runtime"]}]
    (-> base
        (update :procs into [core rt])
        (assoc :dusk [{:core core :runtime rt :files (merge {"desktop/bin/keyleader" 500} changed)}]))))

(defn with-service [facts scope name & {:keys [exe start files] :or {exe new-bb start 10000}}]
  (let [pid (+ 100 (count (:procs facts)))]
    (-> facts
        (update :services conj {:scope scope :name name :pid pid :command (str exe "/bin/x")})
        (update :procs conj {:pid pid :start-ms start :argv [(str exe "/bin/x")] :exe (str exe "/bin/x") :files (or files {})}))))

(def bbh-edn "/r/desktop/build/bbh/bb.edn")
(defn bbh-proc [pid ppid & args] {:pid pid :ppid ppid :start-ms 1000 :exe (str new-bb "/bin/bb") :files {} :argv (into ["bb" "--config" bbh-edn] args)})

(defn bbh-facts
  "A super-agent: the controller under Shepherd, the Router and Worker W9 in an
  Emacs, each an acp, its REPL, a claude and its MCP server, and an MCP server
  whose claude died. CHANGED maps source files to when they changed; every
  process started at 1000."
  [changed]
  (-> base
      (update :services conj {:scope :home :name "bbh-super" :pid 200 :command "bb bbh super serve"})
      (assoc :procs [{:pid 150 :ppid 1 :argv ["/gnu/bin/guile" "--no-auto-compile" "/gnu/bin/shepherd" "--config" "c.scm"] :start-ms 10}
                     {:pid 250 :ppid 150 :argv ["emacs" "--fg-daemon=bbh-super"] :start-ms 10 :exe (str (item "emacs-31") "/bin/emacs")}
                     (bbh-proc 200 150 "-m" "bbh.main" "super" "serve")
                     (bbh-proc 300 250 "-m" "bbh.main" "acp" "--id" "router")
                     (bbh-proc 301 300 "-e" "(require '[babashka.nrepl.server :as srv])")
                     {:pid 302 :ppid 300 :argv ["claude" "--mcp-config" (str "{\"args\":[\"" bbh-edn "\"]}")] :start-ms 1000}
                     (bbh-proc 303 302 "-m" "bbh.mcp")
                     (bbh-proc 400 250 "-m" "bbh.main" "acp" "--id" "super-W9")
                     (bbh-proc 401 400 "-e" "(require '[babashka.nrepl.server :as srv])")
                     {:pid 402 :ppid 400 :argv ["claude"] :start-ms 1000}
                     (bbh-proc 403 402 "-m" "bbh.mcp")
                     (bbh-proc 500 1 "-m" "bbh.mcp")
                     (bbh-proc 501 150 "-m" "bbh.mcp")])
      (assoc :bbh {:src (merge {"heavy.clj" 500 "acp.clj" 500 "bb.edn" 100} changed)
                   :ns {"heavy.clj" 'bbh.heavy "acp.clj" 'bbh.acp} :deps {}
                   :reloadable #{"heavy.clj"}
                   :loads {:controller #{"acp.clj" "bb.edn"} :acp #{"acp.clj" "bb.edn"} :mcp #{"bb.edn"}
                           :repl #{"heavy.clj" "acp.clj" "bb.edn"}}
                   :ports {301 "/c/router/repl.port" 401 "/c/super-W9/repl.port"}})))

(def results
  [["a fresh system has no stale row"
    (not-any? stale? (stale/assess base))]
   ["the obs collector is fresh after a recent sample and down, restarted by refresh, after three missed"
    (let [f (assoc base :now-ms 1000000)
          fresh (row (assoc f :obs {:last-ms 940000}) "obs-collector")
          late (row (assoc f :obs {:last-ms 700000}) "obs-collector")]
      (and (= :fresh (:state fresh)) (= :down (:state late))
           (= [:herd :home "obs-collector"] (get-in late [:fix :run]))
           (nil? (row f "obs-collector"))))]
   ["a new kernel asks for a reboot, which refresh cannot do"
    (let [r (row (assoc-in base [:boot :current :kernel] (item "linux-7.3/Image")) "boot")]
      (and (stale? r) (not (auto? r)) (= "reboot" (get-in r [:fix :manual]))))]
   ["config edited after the last switch asks for make system"
    (let [r (row (assoc base :config ["modules/a.scm" 6000]) "system")]
      (and (stale? r) (= "make system" (get-in r [:fix :cmd])) (str/includes? (:why r) "modules/a.scm")))]
   ["a switch that found the config builds the running system counts as one (T288)"
    (let [f (assoc base :config ["modules/a.scm" 6000])]
      (and (stale? (row f "system"))
           (not (stale? (row (assoc-in f [:system :verified-ms] 7000) "system")))
           (stale? (row (assoc-in f [:system :verified-ms] 5500) "system"))))]
   ["a home build that matched the active Home counts as fresh via home-verified"
    (let [f (-> base
                (assoc-in [:home :generation-ms] 5000)
                (assoc :home-config ["modules/engstrand/features/view.scm" 6000]))]
      (and (stale? (row f "home"))
           (= "make home" (get-in (row f "home") [:fix :cmd]))
           (not (stale? (row (assoc-in f [:home :verified-ms] 7000) "home")))))]
   ["the Home make switch activated through the system is fresh; another one asks for make home"
    (let [f (assoc-in base [:home :active] (item "home-2"))]
      (and (not (stale? (row (assoc-in f [:home :in-system] true) "home")))
           (= "make home" (get-in (row f "home") [:fix :cmd]))))]
   ["a system service on a store path gone from the generation restarts when sudo allows it"
    (let [r (row (with-service base :system "tailscaled" :exe old-bb) "system:tailscaled")]
      (and (stale? r) (= [:herd :system "tailscaled"] (get-in r [:fix :run]))))]
   ["a stale service shows the version the current generation holds"
    (let [r (row (with-service base :system "tailscaled" :exe old-bb) "system:tailscaled")]
      (and (= "babashka-1.0" (:running r)) (= "babashka-1.1" (:current r))))]
   ["one sudo would ask a password for is left to you"
    (let [r (row (with-service base :system "guix-daemon" :exe old-bb) "system:guix-daemon")]
      (and (stale? r) (not (auto? r))))]
   ["a service still on the current store path is fresh"
    (not (stale? (row (with-service base :system "tailscaled") "system:tailscaled")))]
   ["idle Flatpak /tmp leftovers in the runtime dir are cleaned by refresh; a full dir without them needs you"
    (let [rt (fn [m] (assoc base :runtime (merge {:dir "/run/user/1" :size 1000e6 :used 100e6 :leftover-bytes 0 :leftover-count 0} m)))
          left (row (rt {:leftover-bytes 380e6 :leftover-count 160}) "runtime-dir")
          full (row (rt {:used 900e6}) "runtime-dir")]
      (and (stale? left) (= [:bin "runtime-clean"] (get-in left [:fix :run]))
           (stale? full) (not (auto? full))
           (not (stale? (row (rt {}) "runtime-dir")))
           (nil? (row base "runtime-dir"))))]
   ["runtime-clean takes only what nothing holds and what sat idle, and keeps Chrome's socket dirs and live Hyprland dirs"
    (let [d (str (fs/create-temp-dir {:prefix "rt-test"}))
          tmp (str d "/.flatpak/com.google.Chrome/tmp")
          hypr (str d "/hypr")
          old (- (System/currentTimeMillis) (* 2 runtime-dir/idle-ms))
          mk (fn [base n idle?]
               (let [p (str base "/" n)] (fs/create-dirs p) (spit (str p "/x") "abc")
                    (when idle? (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis old)))))]
      (mk tmp "keyway-e2e1" true) (mk tmp "held-1" true) (mk tmp "fresh-1" false) (mk tmp "com.google.Chrome.AbC123" true)
      (mk hypr "dead-sig" true) (mk hypr "live-sig" true) (spit (str hypr "/live-sig/hyprland.lock") "123")
      (fs/set-last-modified-time (str hypr "/live-sig") (java.nio.file.attribute.FileTime/fromMillis old))
      (let [l (runtime-dir/leftovers d "chrome --user-data-dir=/tmp/held-1/profile" (System/currentTimeMillis))]
        (fs/delete-tree d)
        (= #{["keyway-e2e1" 3] ["dead-sig" 3]}
           (set (map (juxt #(str (fs/file-name (:path %))) :bytes) l)))))]
   ["a home service whose script changed after it started restarts"
    (let [f (with-service base :home "ext-reload" :files {"desktop/bin/ext-reload" 20000})
          r (row f "home:ext-reload")]
      (and (stale? r) (= [:herd :home "ext-reload"] (get-in r [:fix :run]))
           (not (stale? (row (with-service base :home "ext-reload" :files {"desktop/bin/ext-reload" 9000}) "home:ext-reload")))))]
   ["a disabled or unexpectedly stopped Shepherd service is down; optional fallbacks stay silent while enabled"
    (let [f (-> base
                (assoc :now-ms 1000000)
                (update :services into
                        [{:scope :home :name "ext-reload" :stopped? true :disabled? true
                          :exits [{:at 100000 :reason "Process terminated with signal 15."}]}
                         {:scope :home :name "socratic" :stopped? true :disabled? false}
                         {:scope :system :name "kanata" :stopped? true :disabled? false}
                         {:scope :home :name "bbh-emacs" :stopped? true :disabled? false}]))
          ext (row f "home:ext-reload")
          soc (row f "home:socratic")]
      (and (= :down (:state ext)) (str/includes? (:why ext) "disabled")
           (= [:herd-enable-start :home "ext-reload"] (get-in ext [:fix :run]))
           (= :down (:state soc)) (= "stopped" (:why soc))
           (nil? (row f "system:kanata")) (nil? (row f "home:bbh-emacs"))))]
   ["a running Shepherd service with 3+ exits in the last 5 minutes is down as crash-looping; older exits are fresh"
    (let [now 1000000
          hot (update (with-service (assoc base :now-ms now) :home "view")
                      :services #(mapv (fn [s] (assoc s :exits [{:at (- now 180000) :reason "Process terminated with signal 6."}
                                                                {:at (- now 120000) :reason "Process terminated with signal 6."}
                                                                {:at (- now 60000) :reason "Process terminated with signal 6."}])) %))
          old (update (with-service (assoc base :now-ms now) :home "view")
                      :services #(mapv (fn [s] (assoc s :exits [{:at (- now 900000) :reason "Process terminated with signal 6."}
                                                                {:at (- now 840000) :reason "Process terminated with signal 6."}
                                                                {:at (- now 780000) :reason "Process terminated with signal 6."}])) %))
          r-hot (row hot "home:view")
          r-old (row old "home:view")]
      (and (= :down (:state r-hot)) (str/includes? (:why r-hot) "crash-looping") (not (auto? r-hot))
           (= :fresh (:state r-old))))]
   ["collect/parse-exits reads Shepherd's Latest exits block"
    (let [out "● Status of view:\n  Latest exits:\n    - 2026-12-03 11:22:05  Process terminated with signal 6.\n    - 2026-12-03 11:23:15  Process terminated with signal 6.\n"
          exits (collect/parse-exits out)]
      (and (= 2 (count exits)) (= "Process terminated with signal 6." (:reason (first exits)))
           (< (:at (first exits)) (:at (second exits)))))]
   ["a REPL-only namespace that holds no state is hot-reloaded in each session's REPL, and its stamp ends that"
    (let [f (bbh-facts {"heavy.clj" 2000})
          r (row f "bbh:router") w (row f "bbh:super-W9")]
      (and (stale? r) (= [:nrepl-reload "/c/router/repl.port" ['bbh.heavy]] (get-in r [:fix :run]))
           (= "300,301,303" (:pid r)) (= "bbh Router session" (:label r))
           (= [:nrepl-reload "/c/super-W9/repl.port" ['bbh.heavy]] (get-in w [:fix :run]))
           (not (stale? (row f "bbh:controller")))
           (not (stale? (row (assoc-in f [:stamps (get-in r [:fix :stamp])] 3000) "bbh:router")))))]
   ["a namespace with state is never hot-reloaded: the Router restarts through the controller instead"
    (let [r (row (update-in (bbh-facts {"heavy.clj" 2000}) [:bbh :reloadable] disj "heavy.clj") "bbh:router")]
      (and (stale? r) (= :router-restart (first (get-in r [:fix :run])))))]
   ["session code the acp loads: the controller restarts itself, the Router is drained and reopened, a Worker keeps its code"
    (let [f (bbh-facts {"acp.clj" 2000})
          c (row f "bbh:controller") r (row f "bbh:router") w (row f "bbh:super-W9")
          s (stale/summary (stale/assess f))]
      (and (= :pending (:state c)) (= "restart pending until idle" (get-in c [:fix :pending]))
           (stale? r) (= :router-restart (first (get-in r [:fix :run]))) (str/includes? (:why r) "acp.clj")
           (= :pending (:state w)) (not (auto? w))
           (= #{"bbh:controller" "bbh:super-W9"} (set (map :id (:pending s))))
           (not-any? #(str/starts-with? (:id %) "bbh:") (:manual s))))]
   ["once refresh asked for it, the Router shows its restart pending until idle"
    (let [r (row (assoc-in (bbh-facts {"acp.clj" 2000}) [:bbh :router-request] {:by "make refresh"}) "bbh:router")]
      (and (= :pending (:state r)) (= "restart pending until idle" (get-in r [:fix :pending])) (not (auto? r))))]
   ["a session process whose parent died is a leftover refresh kills; live sessions' are not"
    (let [f (bbh-facts {})
          rows (filter #(str/starts-with? (:id %) "bbh:leftover:") (stale/assess f))]
      (and (= ["bbh:leftover:500" "bbh:leftover:501"] (map :id rows)) (= [:kill 500 1000] (get-in (first rows) [:fix :run]))))]
   ["a fresh super-agent has no stale bbh row, and bbh-super is no plain service row"
    (let [f (bbh-facts {})]
      (and (not-any? #(and (str/starts-with? (:id %) "bbh:") (not (str/starts-with? (:id %) "bbh:leftover:")) (not= :fresh (:state %)))
                     (stale/assess f))
           (nil? (row f "home:bbh-super"))
           (not-any? #(str/starts-with? (:id %) "script:") (stale/assess f))))]
   ["the home Shepherd keeps running when only its first config is gone"
    (let [f (-> base
                (update :services conj {:scope :home :name "root" :pid 7 :command (str new-bb "/bin/shepherd --config " (item "shepherd.conf"))})
                (update :procs conj {:pid 7 :start-ms 1 :argv [(str new-bb "/bin/shepherd") "--config" (item "shepherd.conf")]}))]
      (not (stale? (row f "home:root"))))]
   ["kanata takes a new /etc/kanata after hyprkan reload, recorded as a stamp"
    (let [f (-> (with-service base :system "kanata" :exe (item "kanata-1.11") :start 1000)
                (assoc-in [:sources "kanata-config"] ["/etc/kanata" 5000]))]
      (and (stale? (row f "kanata-config"))
           (= [:bin "hyprkan" "reload"] (get-in (row f "kanata-config") [:fix :run]))
           (not (stale? (row (assoc-in f [:stamps "kanata-config"] 6000) "kanata-config")))))]
   ["a program name inside an agent's prompt is not that program"
    (let [f (update base :procs conj {:pid 9 :start-ms 1 :exe (str old-bb "/bin/claude")
                                      :argv ["claude" "--system-prompt" "Hyprland rex server emacs --daemon"]})]
      (every? nil? (map #(row f %) ["hyprland" "rex-server" "emacs"])))]
   ["a missing Dusk in a running Hyprland is down, since it follows focus for kanata, and refresh starts it"
    (let [hypr {:pid 5 :start-ms 1 :exe (str new-bb "/bin/Hyprland") :argv ["Hyprland"]}
          r (row (update base :procs conj hypr) "dusk")]
      (and (= :down (:state r)) (= [:dusk-start] (get-in r [:fix :run]))
           (= 1 (:stale (stale/summary [r])))
           (nil? (row base "dusk"))))]
   ["a Dusk client (dusk msg) is no Dusk"
    (let [hypr {:pid 5 :start-ms 1 :exe (str new-bb "/bin/Hyprland") :argv ["Hyprland"]}
          client {:pid 7 :start-ms 1 :exe "/r/desktop/build/dusk/target/release/dusk" :argv ["dusk" "msg" "status"]}]
      (= :down (:state (row (update base :procs conj hypr client) "dusk"))))]
   ["Dusk's bb reloads live after hyprkan or session.clj changes, and refresh sends just those files"
    (let [r (row (dusk-facts {"desktop/bin/hyprkan" 5000 "desktop/lib/dusk/session.clj" 5000 "desktop/lib/mux.clj" 500}) "dusk:60")]
      (and (stale? r) (auto? r) (= 61 (:pid r)) (str/starts-with? (get-in r [:fix :cmd]) "reloads live")
           (= [:dusk-reload 60 ["desktop/bin/hyprkan" "desktop/lib/dusk/session.clj"]] (get-in r [:fix :run]))))]
   ["a reload refresh stamped is no reason to reload again; a later change is"
    (let [f (dusk-facts {"desktop/bin/hyprkan" 5000})]
      (and (not (stale? (row (assoc f :stamps {"dusk:60" 6000}) "dusk:60")))
           (stale? (row (assoc f :stamps {"dusk:60" 4000}) "dusk:60"))))]
   ["a change to runtime.clj, the bb's main loop, restarts the bb instead, and the core stays"
    (let [f (dusk-facts {"desktop/build/dusk/runtime/dusk/runtime.clj" 5000 "desktop/bin/hyprkan" 5000})]
      (and (= [:dusk-restart-runtime 60 61] (get-in (row f "dusk:60") [:fix :run]))
           (not (stale? (row f "dusk-core:60")))))]
   ["a bb gone from the generation restarts the bb"
    (let [f (update (dusk-facts {}) :dusk (fn [[d]] [(assoc-in d [:runtime :exe] (str old-bb "/bin/bb"))]))
          r (row f "dusk:60")]
      (and (= [:dusk-restart-runtime 60 61] (get-in r [:fix :run])) (str/includes? (:why r) "babashka-1.0")))]
   ["a rebuilt core binary restarts the core with its own arguments"
    (let [r (row (update (dusk-facts {}) :dusk (fn [[d]] [(assoc-in d [:core :deleted?] true)])) "dusk-core:60")]
      (and (stale? r) (= [:dusk-restart-core 60] (get-in r [:fix :run]))))]
   ["Dusk's processes get no script rows of their own"
    (let [f (dusk-facts {})]
      (empty? (filter #(str/starts-with? (:id %) "script:") (stale/assess f))))]
   ["an Emacs daemon on an old Emacs needs a restart by hand"
    (let [f (update base :procs conj {:pid 11 :start-ms 1 :exe (str (item "emacs-30") "/bin/emacs")
                                       :argv ["emacs" "--fg-daemon=x"]})
          r (row f "emacs")]
      (and (stale? r) (not (auto? r)) (str/includes? (:why r) "emacs-30")))]
   ["a daemon's server name comes from its --daemon flag"
    (= ["bbh-super" "server" "y" nil]
       (map stale/daemon-name [["emacs" "--fg-daemon=bbh-super"] ["emacs" "--daemon"] ["emacs" "--bg-daemon=y"] ["emacs" "-nw"]]))]
   ["Doom config edited after a daemon started reloads live through emacsclient, and its stamp ends that"
    (let [f (-> base
                (update :procs conj {:pid 11 :start-ms 100 :exe (str (item "emacs-31") "/bin/emacs") :argv ["emacs" "--fg-daemon=bbh-super"]})
                (assoc :doom-config {"desktop/configs/doom/config.el" 200 "desktop/configs/doom/init.el" 50}))
          r (row f "emacs-config:bbh-super")]
      (and (stale? r) (= [:emacs "bbh-super" :config] (get-in r [:fix :run])) (str/includes? (:why r) "config.el")
           (not (stale? (row f "emacs")))
           (not (stale? (row (assoc-in f [:stamps "emacs-config:bbh-super"] 300) "emacs-config:bbh-super")))))]
   ["init.el or packages.el edited after a daemon started needs doom sync and a restart"
    (let [f (-> base
                (update :procs conj {:pid 11 :start-ms 100 :exe (str (item "emacs-31") "/bin/emacs") :argv ["emacs" "--daemon"]})
                (assoc :doom-config {"desktop/configs/doom/config.el" 200 "desktop/configs/doom/packages.el" 200}))
          r (row f "emacs-config:server")]
      (and (stale? r) (not (auto? r)) (str/includes? (:why r) "packages.el")))]
   ["a daemon started before the env file was rewritten loads it again, once the file is fresh"
    (let [f (-> base
                (update :procs conj {:pid 11 :start-ms 100 :exe (str (item "emacs-31") "/bin/emacs") :argv ["emacs" "--fg-daemon=x"]})
                (assoc :doom {:env-file "/e.el" :env-ms 200 :env-vars #{"PATH"} :env-text ""}))
          r (row f "emacs-env:x")]
      (and (stale? r) (= [:emacs "x" :env "/e.el"] (get-in r [:fix :run]))
           (not (stale? (row (assoc-in f [:doom :env-vars] #{"PATH" "REX_BLOCK"}) "emacs-env:x")))
           (not (stale? (row (assoc-in f [:stamps "emacs-env:x"] 300) "emacs-env:x")))))]
   ["a Doom env file naming one Hyprland login, pane or Worker is rewritten by doom env"
    (every? (fn [v] (let [r (row (assoc base :doom {:env-file "/e.el" :env-vars #{"PATH" v} :env-text ""}) "doom-env")]
                      (and (stale? r) (= [:doom-env "/e.el"] (get-in r [:fix :run])))))
            ["HYPRLAND_INSTANCE_SIGNATURE" "REX_BLOCK" "REX_SERVER" "TERM_PROGRAM_VERSION" "BBH_SUPER_TOKEN" "WF_RUN"])]
   ["a Doom env file naming an old store path is stale too"
    (stale? (row (assoc base :doom {:env-vars #{"EMACSLOADPATH"} :env-text (str "EMACSLOADPATH=" (item "emacs-30") "/lisp")}) "doom-env"))]
   ["packages.el newer than the last doom sync needs doom sync by hand"
    (let [r (row (assoc base :doom {:synced-ms 1 :sources "packages.el" :sources-ms 2 :env-vars #{}}) "doom-sync")]
      (and (stale? r) (not (auto? r))))]
   ["a Ghostty whose config changed after it started reloads on SIGUSR2, and its stamp ends that"
    (let [g {:pid 30 :start-ms 100 :class "dev.engstrand.Rex" :usr2? true :files {"/h/.config/ghostty/config" 200} :text "a = 1"}
          f (assoc base :ghostty [g])
          r (row f "ghostty:30")]
      (and (stale? r) (= :ghostty-reload (first (get-in r [:fix :run]))) (str/includes? (:label r) "Rex")
           (not (stale? (row (assoc-in f [:stamps "ghostty:30"] 300) "ghostty:30")))
           (not (auto? (row (assoc base :ghostty [(assoc g :usr2? false)]) "ghostty:30")))))]
   ["a reload that changes command or window-padding-x keeps that Ghostty listed until it restarts"
    (let [g {:pid 30 :start-ms 100 :usr2? true :files {"/c" 200}
             :snapshot "command = fish\nfont-size = 9\n" :text "command = bash\nfont-size = 10\nwindow-padding-x = 4\n"}
          r (row (assoc base :ghostty [g]) "ghostty:30")
          after (row (assoc base :ghostty [(assoc g :files {"/c" 50} :pending (last (get-in r [:fix :run])))]) "ghostty:30")]
      (and (= ["command" "window-padding-x"] (last (get-in r [:fix :run])))
           (stale? after) (not (auto? after)) (str/includes? (:why after) "command")
           (not (stale? (row (assoc base :ghostty [(dissoc g :snapshot)]) "ghostty:31")))))]
   ["an extension edited after its build rebuilds, and its stamp ends that"
    (let [f (assoc base :extensions [{:name "vim" :src ["src/a.cljs" 300] :built-ms 200}])]
      (and (= [:bin "ext-reload" "vim"] (get-in (row f "ext:vim") [:fix :run]))
           (not (stale? (row (assoc-in f [:stamps "ext:vim"] 400) "ext:vim")))))]
   ["a Rex server without SSL_CERT_FILE is stale and left to you, since a restart ends pane programs (T292); with it, fresh"
    (let [r (row (assoc base :ca-env [{:label "Rex server" :pid 7 :ok? false} {:label "Emacs daemon" :pid 8 :ok? true}]) "ca-env")]
      (and (stale? r) (not (auto? r)) (str/includes? (:why r) "Rex server 7")
           (str/includes? (get-in r [:fix :cmd]) "rex-restart")
           (not (stale? (row (assoc base :ca-env [{:label "Rex server" :pid 7 :ok? true}]) "ca-env")))))]
   ["an Emacs daemon without SSL_CERT_FILE too leaves the row to you"
    (not (auto? (row (assoc base :ca-env [{:label "Rex server" :pid 7 :ok? false} {:label "Emacs daemon" :pid 8 :ok? false}]) "ca-env")))]
   ["a compositor without REX_AUTOSTART=false is stale until a re-login; with it, fresh; none, no row"
    (let [r #(row (assoc base :ca-env [{:label "Hyprland" :pid 5 :ok? true :autostart-off? %} {:label "Rex server" :pid 7 :ok? true}]) "rex-autostart")]
      (and (stale? (r false)) (not (auto? (r false))) (str/includes? (:why (r false)) "Hyprland 5")
           (not (stale? (r true)))
           (nil? (row (assoc base :ca-env [{:label "Rex server" :pid 7 :ok? true}]) "rex-autostart"))))]
   ["a test's Rex server, on its own socket or state dir, is not the session's (T292)"
    (= ["Rex server" "Rex server" nil nil nil]
       (map stale/env-holder [["/gnu/store/x-rex/bin/rex" "server" "run" "--listen" "unix:///run/user/1000/rex/server.sock" "--tailscale"]
                              ["/gnu/store/x-rex/bin/rex" "server" "run"]
                              ["/gnu/store/x-rex/bin/rex" "server" "run" "--listen" "unix:///tmp/rexmux-test-1/run/rex.sock" "--state-dir" "/tmp/rexmux-test-1/state/srv"]
                              ["/gnu/store/x-rex/bin/rex" "server" "run" "--listen=unix:///run/user/1000/test-display/x/rex/server.sock"]
                              ["/gnu/store/x-rex/bin/rex" "server" "run" "--state-dir" "/tmp/s"]]))]
   ["a Rex server on an old build is left to you, and a test's one is no row (T292)"
    (let [rex-new (str (item "rex-0.2") "/bin/rex")
          rex-old (str (item "rex-0.1") "/bin/rex")
          f (assoc base :profile-bins {"rex" rex-new})
          session {:pid 30 :start-ms 1 :exe rex-old :argv [rex-old "server" "run" "--listen" "unix:///run/user/1000/rex/server.sock"]}
          test-srv {:pid 31 :start-ms 1 :exe rex-old :argv [rex-old "server" "run" "--listen" "unix:///tmp/t/rex.sock" "--state-dir" "/tmp/t/s"]}
          r (row (update f :procs conj session) "rex-server")]
      (and (stale? r) (not (auto? r))
           (not (stale? (row (update f :procs conj test-srv) "rex-server")))))]
   ["no fix make home or make switch runs unattended stops Rex, bbh-host or bbh-emacs (T292)"
    (let [rex-old (str (item "rex-0.1") "/bin/rex")
          f (-> base
                (assoc :profile-bins {"rex" (str (item "rex-0.2") "/bin/rex")}
                       :ca-env [{:label "Rex server" :pid 30 :ok? false}])
                (update :procs conj {:pid 30 :start-ms 1 :exe rex-old :argv [rex-old "server" "run"]})
                (with-service :home "bbh-host" :exe old-bb)
                (with-service :home "bbh-emacs" :exe old-bb))
          {:keys [auto manual]} (stale/summary (stale/assess f))
          runs (map #(get-in % [:fix :run]) auto)]
      (and (seq manual)
           (not-any? #(= [:bin "rex-restart"] %) runs)
           (not-any? #(and (= :herd (first %)) (#{"bbh-host" "bbh-emacs"} (last %))) runs)))]
   ["the parents of panes, buffers and services are told apart by argv"
    (= ["Rex server" "Emacs daemon" "Home Shepherd" "river" nil]
       (map stale/env-holder [["/gnu/store/x-rex/bin/rex" "server" "run" "--listen" "u"]
                              ["/h/.guix-home/profile/bin/emacs" "--fg-daemon=bbh-super"]
                              ["guile" "/gnu/store/x-shepherd-for-home-1.0.9/bin/shepherd" "--silent"]
                              ["/gnu/store/x-river/bin/river"]
                              ["rex" "ls"]]))]
   ["summary splits what refresh fixes from what needs you"
    (let [s (stale/summary (stale/assess (-> (with-service base :home "view" :exe old-bb)
                                             (assoc-in [:boot :current :kernel] "k2"))))]
      (and (= 2 (:stale s)) (= ["home:view"] (map :id (:auto s))) (= ["boot"] (map :id (:manual s)))))]
   ;; rexg-panes (T218, W384): one process draws every Rex pane window.
   ["rexg-panes on an older build than Home's is stale, and refresh hands its windows over through the hub, naming the process"
    (let [old (str (str/replace (item "rexg-panes-0.1.0") "aaaa" "cccc") "/bin/rexg-panes")
          new (str (item "rexg-panes-0.1.0") "/bin/rexg-panes")
          argv ["/h/.guix-home/profile/bin/rexg-panes" "--open" "/run/hub.sock" "7"]
          f (-> base (assoc :profile-bins {"rexg-panes" new})
                (update :closure conj (item "rexg-panes-0.1.0")))
          at (fn [exe] (row (update f :procs conj {:pid 70 :start-ms 1000 :exe exe :argv argv :files {}}) "rexg-panes"))
          r (at old)]
      (and (stale? r) (= [:rexg-panes-reload 70 1000 argv] (get-in r [:fix :run]))
           (not (stale? (at new)))
           ;; A test build outside the store is not Home's to replace.
           (not (stale? (at "/r/desktop/build/ghostty-rex/target/rexg-panes")))))]
   ["rexg-panes is stale when the Ghostty or pane config it read at start changed"
    (let [p {:pid 70 :start-ms 1000 :exe "/x/rexg-panes" :argv ["rexg-panes" "--serve"] :files {}}]
      (and (stale? (row (-> base (update :procs conj p) (assoc-in [:sources "rexg-panes"] ["desktop/configs/ghostty-rex/pane" 2000])) "rexg-panes"))
           (not (stale? (row (-> base (update :procs conj p) (assoc-in [:sources "rexg-panes"] ["desktop/configs/ghostty-rex/pane" 500])) "rexg-panes")))))]
   ["the one-window renderer on an old build reloads with the client; a Ghostty pane relay needs you"
    (let [old (str (str/replace (item "rexg-render-0.1.0") "aaaa" "cccc") "/bin/rexg-render")
          f (-> base (assoc :profile-bins {"rexg-render" (str (item "rexg-render-0.1.0") "/bin/rexg-render")})
                (update :procs into [{:pid 71 :start-ms 1000 :exe old :argv ["rexg-render"] :files {}}
                                     {:pid 72 :start-ms 1000 :exe old :argv ["rexg-render" "--relay" "/s" "3"] :files {}}]))
          one (row f "rexg-render") relay (row f "rexg-relay")]
      (and (stale? one) (= [:rex-client-reload] (get-in one [:fix :run])) (= "71" (:pid one))
           (stale? relay) (not (auto? relay)) (= "72" (:pid relay))))]
   ["Tern, run under the name bbh, on an old build is stale; from before restarts in place (no PID.edn), it is left to you"
    (let [f (-> base (assoc :profile-bins {"tern" (str (item "tern-0.2") "/bin/tern")})
                (update :procs conj {:pid 73 :start-ms 1000 :exe (str (item "tern-0.1") "/bin/tern") :argv ["bbh"] :files {}}))
          r (row f "tern:73")]
      (and (stale? r) (not (auto? r)) (nil? (row f "tern-config:73"))))]
   ["a registered Tern on an old build restarts in place on make refresh, and one on Home's build is fresh"
    (let [f (-> base (assoc :profile-bins {"tern" (str (item "tern-0.2") "/bin/tern")})
                (update :procs conj {:pid 73 :start-ms 1000 :exe (str (item "tern-0.1") "/bin/tern") :argv ["tern"] :files {}})
                (update :procs conj {:pid 74 :start-ms 1000 :exe (str (item "tern-0.2") "/bin/tern") :argv ["tern"] :files {}})
                (update :closure conj (item "tern-0.2"))
                (assoc :tern {73 {:pid 73 :bbh "inbox"} 74 {:pid 74}}))
          r (row f "tern:73")]
      (and (stale? r) (= [:tern-restart 73] (get-in r [:fix :run])) (= "Tern (bbh inbox)" (:label r))
           (not (stale? (row f "tern:74")))))]
   ["a Tern's config: fresh when it loaded init.clj as it is, reloaded by refresh when the file changed after, and left to you when it failed"
    (let [f (-> base (assoc :profile-bins {"tern" (str (item "tern-0.2") "/bin/tern")})
                (update :procs conj {:pid 74 :start-ms 1000 :exe (str (item "tern-0.2") "/bin/tern") :argv ["tern"] :files {}}))
          at (fn [init-ms config] (row (assoc f :tern {74 {:pid 74 :init "/h/.config/tern/init.clj" :init-ms init-ms :config config}}) "tern-config:74"))
          fresh (at 5000 {:mtime 5000 :ok? true})
          changed (at 6000 {:mtime 5000 :ok? true})
          failed (at 6000 {:mtime 6000 :ok? false :error "~/.config/tern/init.clj:6: Unable to resolve symbol: x"})]
      (and (not (stale? fresh))
           (stale? changed) (= [:tern-reload 74] (get-in changed [:fix :run]))
           (stale? failed) (not (auto? failed)) (str/includes? (:why failed) "init.clj:6")
           (nil? (row (assoc f :tern {74 {:pid 74 :init "/h/.config/tern/init.clj" :init-ms nil}}) "tern-config:74"))))]
   ["a Ghostty whose binary left the generation is stale and left to you; a pop-out one says how"
    (let [f (-> base (update :procs conj {:pid 74 :start-ms 1000 :exe (str (item "ghostty-1.3") "/bin/ghostty") :argv ["ghostty"] :files {}})
                (assoc :ghostty [{:pid 74 :start-ms 1000 :class "dev.engstrand.RexPane" :files {} :text ""}]))
          r (row f "ghostty:74")
          fresh (row (update f :closure conj (item "ghostty-1.3")) "ghostty:74")]
      (and (stale? r) (not (auto? r)) (str/includes? (get-in r [:fix :cmd]) "pop-out") (not (stale? fresh))))]
   ["bbh-host, Tern's session host, is never restarted by refresh: neither for a new bb nor for changed bbh code"
    (let [f (-> (bbh-facts {"acp.clj" 2000})
                (update :services conj {:scope :home :name "bbh-host" :pid 600 :command (str old-bb "/bin/bb")})
                (update :procs conj (assoc (bbh-proc 600 150 "-m" "bbh.main" "super" "host") :exe (str old-bb "/bin/bb")))
                (assoc-in [:bbh :loads :host] #{"acp.clj" "bb.edn"}))
          r (row f "bbh:host")]
      (and (stale? r) (not (auto? r)) (nil? (row f "home:bbh-host"))))]])

;; The collector on a made-up root; argv paths are relative to it, as /proc shows them.
(def fake (str (fs/create-temp-dir {:prefix "stale-test"})))
(def repo (str fake "/repo"))
(defn put! [p s] (fs/create-dirs (fs/parent p)) (spit p s))
(put! (str fake "/proc/stat") "cpu 1 2 3\nbtime 1000\n")
(defn proc! [pid argv ticks exe]
  (put! (str fake "/proc/" pid "/cmdline") (str (str/join "\u0000" argv) "\u0000"))
  (put! (str fake "/proc/" pid "/stat") (str pid " (x y) S " (str/join " " (concat (repeat 18 "0") [ticks "0"]))))
  (fs/create-sym-link (str fake "/proc/" pid "/exe") exe))
(put! (str repo "/desktop/bin/ext-reload") "")
(put! (str repo "/desktop/configs/hypr/hyprland.lua") "")
(put! (str repo "/desktop/configs/hypr/README.md") "")
(put! (str fake "/home/me/.config/hypr/old.lua") "")
(put! (str repo "/desktop/bin/view") "")
(put! (str repo "/desktop/configs/doom/config.el") "")
(put! (str repo "/desktop/configs/doom/cli.el") "")
(fs/set-last-modified-time (str repo "/desktop/bin/view") (java.nio.file.attribute.FileTime/fromMillis 1000500))
(proc! 41 ["bb" "/repo/desktop/bin/ext-reload" "serve"] 100 (str new-bb "/bin/bb"))
(proc! 42 ["bb" "/repo/desktop/bin/view" "serve"] 100 (str new-bb "/bin/bb"))
(proc! 43 [(str old-bb "/bin/bb") "--version"] 100 (str old-bb "/bin/bb"))
(proc! 44 [] 1 "/nonexistent")
(put! (str fake "/home/me/.config/ghostty/config") "font-size = 9\n")
(put! (str fake "/home/me/.config/rex.ghostty") "shell-integration = none\n")
(proc! 45 ["/gnu/bin/ghostty" "--class=dev.engstrand.Rex" "--config-file=/home/me/.config/rex.ghostty"] 100 "/gnu/bin/ghostty")
(put! (str fake "/proc/45/status") "Name:\tghostty\nSigCgt:\t0000000180014a07\n")
(proc! 46 ["ghostty" "+show-config"] 100 "/gnu/bin/ghostty")
(proc! 47 ["/gnu/store/x-rex/bin/rex" "server" "run"] 100 "/nonexistent")
(put! (str fake "/proc/47/environ") "HOME=/home/me\u0000PATH=/bin\u0000")
(proc! 48 ["/bin/emacs" "--fg-daemon=x"] 100 "/nonexistent")
(put! (str fake "/proc/48/environ") "HOME=/home/me\u0000SSL_CERT_FILE=/c.crt\u0000")
(proc! 50 ["/gnu/store/x-river/bin/river"] 100 "/nonexistent")
(put! (str fake "/proc/50/environ") "SSL_CERT_FILE=/c.crt\u0000REX_AUTOSTART=false\u0000")
(proc! 60 ["/repo/desktop/bin/../build/dusk/target/release/dusk"] 100 "/repo/desktop/build/dusk/target/release/dusk")
(proc! 61 ["bb" "--classpath" "/repo/desktop/build/dusk/target/release/../../runtime:/home/me/.config/dusk" "-m" "dusk.runtime"] 100 (str new-bb "/bin/bb"))
(put! (str fake "/proc/61/status") "Name:\tdusk-bb\nPPid:\t60\n")
(proc! 62 ["/other/dusk" "--config" "c.clj"] 100 "/other/dusk")
(proc! 63 ["bb" "--classpath" "/other/runtime:/c" "-m" "dusk.runtime"] 100 (str new-bb "/bin/bb"))
(put! (str fake "/proc/63/status") "Name:\tdusk-bb\nPPid:\t62\n")
(doseq [f ["desktop/lib/stale.clj" "desktop/lib/dusk/session.clj" "desktop/configs/keybindings/leader.edn" "desktop/bin/keyleader"]]
  (put! (str repo "/" f) ""))
(put! (str repo "/desktop/build/bbh/bb.edn") "{:paths [\"src\"]}")
(put! (str repo "/desktop/build/bbh/src/bbh/main.clj") "(ns bbh.main (:require [bbh.acp :as acp]))\n(defn web [] ((requiring-resolve 'bbh.lazy/f)))")
(put! (str repo "/desktop/build/bbh/src/bbh/acp.clj") "(ns bbh.acp \"Not bbh.heavy.\")\n(def sessions (atom {}))")
(put! (str repo "/desktop/build/bbh/src/bbh/lazy.clj") "(ns bbh.lazy)\n(defn f [] 1)")
(put! (str repo "/desktop/build/bbh/src/bbh/mcp.clj") "(ns bbh.mcp)")
(put! (str repo "/desktop/build/bbh/src/bbh/heavy.clj") "(ns bbh.heavy)\n(defn command [c] c)")
(put! (str repo "/desktop/configs/bbh/init.clj") "(ns bbh.env (:require [bbh.mcp]))\n(require '[clojure.string :as str]\n         [bbh.lazy :as lazy])\n(def run (requiring-resolve 'bbh.heavy/command))")
(proc! 49 ["bb" "--config" (str repo "/desktop/build/bbh/bb.edn") "-e" "(require '[babashka.nrepl.server :as srv])"] 100 (str new-bb "/bin/bb"))
(put! (str fake "/proc/49/environ") "HOME=/home/me\u0000BBH_PORT_FILE=/home/me/.local/share/bbh/conversations/router/repl.port\u0000")
(put! (str fake "/proc/49/status") "Name:\tbb\nPPid:\t46\n")
(put! (str fake "/super/restart-router") "{:by \"make refresh\"}")
(fs/create-dirs (str fake "/gnu/store/sys-1"))
(fs/create-dirs (str fake "/run"))
(fs/create-sym-link (str fake "/run/current-system") (str fake "/gnu/store/sys-1"))
(def herd
  {:home {["status"] "Started:\n + ext-reload\n + view\n + root\nStopped:\n - x\n"
          ["status" "ext-reload" "-n" "0"] "  Main PID: 41\n  Command: bb ext-reload serve\n"
          ["status" "view" "-n" "0"] "  Main PID: 42\n  Command: bb view serve\n"
          ["status" "root" "-n" "0"] "  It is started.\n"
          ["status" "x" "-n" "0"] "  It is stopped.\n  It is disabled.\n"}})
(def ctx {:root fake :repo repo :home "/home/me" :user "me" :stamps (str fake "/stamps") :super-dir (str fake "/super")
          :herd (fn [scope & args] (get-in herd [scope (vec args)]))
          :requisites (fn [_] [new-bb])})
(def facts (collect/facts ctx))
(def collected (stale/assess facts))
(defn crow [id] (some #(when (= id (:id %)) %) collected))

(def collect-results
  [["a process's start time comes from /proc/PID/stat and the boot time"
    (= 1001000 (:start-ms (some #(when (= 41 (:pid %)) %) (:procs facts))))]
   ["Shepherd services with a process and stopped/disabled ones are found; pid-less started ones are not"
    (let [svcs (:services facts)
          running (set (map :name (remove :stopped? svcs)))
          stopped (filter :stopped? svcs)]
      (and (= #{"ext-reload" "view"} running)
           (= 1 (count stopped)) (= "x" (:name (first stopped))) (:disabled? (first stopped))
           (= :down (:state (crow "home:x")))))]
   ["a service whose script changed after it started is stale"
    (and (stale? (crow "home:ext-reload")) (str/includes? (:why (crow "home:ext-reload")) "desktop/bin/ext-reload"))]
   ["a service whose script is older than the process is fresh"
    (not (stale? (crow "home:view")))]
   ["kernel threads, with no command line, are skipped"
    (not-any? #(= 44 (:pid %)) (:procs facts))]
   ["the services sudo may restart come from agent-control.scm"
    (contains? (collect/restartable root) "kanata")]
   ["a repo config with no link in Home is linked by refresh; stow's README is not missed"
    (and (= ["desktop/configs/hypr/hyprland.lua"] (filter #(str/includes? % "hypr") (:missing (:links facts))))
         (= [:stow] (get-in (crow "links") [:fix :run])))]
   ["cli.el is no Doom config a running Emacs loads"
    (= ["desktop/configs/doom/config.el"] (keys (:doom-config facts)))]
   ["a Ghostty window reads the default config and its --config-file; ghostty +actions are no window"
    (let [[g & more] (:ghostty facts)]
      (and (empty? more) (= 45 (:pid g)) (:usr2? g) (= "dev.engstrand.Rex" (:class g))
           (= #{"/home/me/.config/ghostty/config" "/home/me/.config/rex.ghostty"} (set (keys (:files g))))
           (str/includes? (:text g) "shell-integration = none")))]
   ["what refresh saves for a reloaded Ghostty comes back as its snapshot"
    (do (collect/ghostty-reloaded! ctx 45 1001000 "font-size = 9" ["command"])
        (let [g (first (collect/ghostty ctx (:procs facts)))]
          (and (= "font-size = 9" (:snapshot g)) (= ["command"] (:pending g)))))]
   ["a pane parent's environ without SSL_CERT_FILE makes the ca-env row stale"
    (and (= #{[47 false] [48 true] [50 true]} (set (map (juxt :pid :ok?) (:ca-env facts))))
         (stale? (crow "ca-env")))]
   ["a compositor's REX_AUTOSTART=false is read from its environ"
    (and (= [true] (keep #(when (= 50 (:pid %)) (:autostart-off? %)) (:ca-env facts)))
         (not (stale? (crow "rex-autostart"))))]
   ["bbh code is mapped to what loads it: requires, requiring-resolve and init.clj's requires"
    (let [{:keys [loads]} (:bbh facts)
          f #(str "desktop/build/bbh/src/bbh/" % ".clj")]
      (and (= #{(f "main") (f "acp") (f "lazy") "desktop/build/bbh/bb.edn"} (:acp loads) (:controller loads))
           (= #{(f "mcp") "desktop/build/bbh/bb.edn"} (:mcp loads))
           (= #{(f "mcp") (f "lazy") (f "heavy") "desktop/build/bbh/bb.edn" "desktop/configs/bbh/init.clj"} (:repl loads))))]
   ["a namespace that keeps an atom is not reloadable; one of plain functions is"
    (let [{:keys [reloadable]} (:bbh facts)]
      (and (reloadable "desktop/build/bbh/src/bbh/heavy.clj") (not (reloadable "desktop/build/bbh/src/bbh/acp.clj"))))]
   ["a REPL's port file comes from its environment, a process's parent from its status"
    (and (= {49 "/home/me/.local/share/bbh/conversations/router/repl.port"} (:ports (:bbh facts)))
         (= 46 (:ppid (some #(when (= 49 (:pid %)) %) (:procs facts)))))]
   ["a Router restart that refresh asked for is read back"
    (= {:by "make refresh"} (:router-request (:bbh facts)))]
   ["a Dusk is this repo's when its bb runs this repo's runtime; its bb's files are what that bb loads"
    (let [[d & more] (:dusk facts)]
      (and (empty? more) (= 60 (get-in d [:core :pid])) (= 61 (get-in d [:runtime :pid]))
           (= #{"desktop/lib/dusk/session.clj" "desktop/bin/keyleader"} (set (keys (:files d))))))]
   ["a stamp written by refresh is read back"
    (do (collect/stamp! ctx "ext:vim") (contains? (collect/stamps ctx) "ext:vim"))]])

;; stale.panes against a stand-in hub: a socket that reads one frame and
;; answers with ANSWER, an R frame, or closes when ANSWER is nil.
(defn fake-hub! [sock answer]
  (let [ss (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
             (.bind (java.net.UnixDomainSocketAddress/of sock)))
        got (promise)]
    (future (with-open [ch (.accept ss)]
              (let [in (java.io.DataInputStream. (java.nio.channels.Channels/newInputStream ch))
                    out (java.io.DataOutputStream. (java.nio.channels.Channels/newOutputStream ch))
                    t (.readUnsignedByte in) n (.readInt in)]
                (deliver got [(char t) n])
                (when answer
                  (let [b (.getBytes answer "UTF-8")]
                    (.write out (byte-array [82 0 0 0 (alength b)])) (.write out b) (.flush out)))))
            (.close ss))
    got))

(def panes-results
  (let [run (fn [answer alive?]
              (let [sock (str fake "/hub-" (rand-int 100000) ".sock")
                    got (fake-hub! sock answer)
                    stopped (atom nil)
                    r (panes/reload! {:pid 70 :start-ms 1000 :argv ["rexg-panes" "--open" sock "7"] :env {}
                                      :alive? (fn [_] alive?) :stop! (fn [pid ms] (reset! stopped [pid ms]))
                                      :timeout-ms 3000})]
                {:r r :stopped @stopped :got (deref got 1000 nil)}))]
    [["refresh asks the hub named in rexg-panes' argv for the handover, and leaves a retired rexg-panes to exit by itself"
      (let [{:keys [r stopped got]} (run "done 3 retired" false)]
        (and (= [\R 0] got) (zero? (:exit r)) (str/starts-with? (:out r) "3 window") (nil? stopped)))]
     ["a rexg-panes from before retire, still up after the handover, is stopped by its pid and start time"
      (let [{:keys [r stopped]} (run "done 2 unlinked" true)]
        (and (zero? (:exit r)) (= [70 1000] stopped)))]
     ["a hub that fails the handover or predates it stops nothing and fails the fix"
      (let [a (run "failed: 1 of 2 windows did not come back" true)
            b (run nil true)]
        (and (= 1 (:exit (:r a)) (:exit (:r b))) (nil? (:stopped a)) (nil? (:stopped b))
             (str/includes? (:err (:r b)) "predates")))]
     ["with no --open in its argv, the hub socket is the display's default"
      (= "/run/u/ghostty-rex-windows-wayland-1.sock"
         (panes/hub-socket ["rexg-panes" "--serve"] {"XDG_RUNTIME_DIR" "/run/u" "WAYLAND_DISPLAY" "wayland-1"}))]]))

(fs/delete-tree fake)
(doseq [[label ok] (concat results collect-results panes-results)] (println (if ok "ok  " "FAIL") label))
(System/exit (if (every? second (concat results collect-results panes-results)) 0 1))
