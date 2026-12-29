(ns stale
  (:require [clojure.string :as str]))

(def manual-home-services
  {"varv-host" "ends the Router and every Worker it hosts"})

(def first-setup
  "What a service needs from its owner before its first start."
  {"bio-ssh-agent" "before its first start it needs a key: sudo -u bio-ssh-agent bio-ssh-agent init"})

(def agy-turn-services
  "Home services whose restart ends the agy turns they run."
  #{"utkik" "agy-server"})

(def kaj-restart-manual
  "restart kaj when no pane is mid-work (Cmd+Space -> Kaj Restart)")

(def components
  [{:id "segel" :label "segel" :argv0 #"^segel$" :no-arg #"^(ctl|--(headless|headless-eval|nested|eval|build-info)|reload|restart)$"
    :source-root "~/guix/projects/segel" :source-env "SEGEL_DIR"
    :sources ["src/**" "build.zig" "build.zig.zon" "guix.scm" "protocols/**"]
    :by-build true}
   {:id "roder-config" :label "roder remaps" :of-service "roder"
    :inputs ["~/.config/keybindings/remap.edn" "/etc/roder/remap.edn" "/etc/roder"]
    :fix {:cmd "roder reload" :run [:sh "roder" "reload"] :stamp "roder-config"}}
   {:id "kaj" :label "kaj server" :argv0 #"^kaj$" :arg #"^server$" :profile-bin "kaj" :own-rows true}
   {:id "tern" :label "Tern" :exe #"/bin/tern$" :profile-bin "tern" :own-rows true}])

(defn store-items [s]
  (set (re-seq #"/gnu/store/[0-9a-z]{32}-[^/\s\"'=:]+" (str s))))

(defn short-name [item]
  (some-> item (str/replace #"^/gnu/store/[0-9a-z]{32}-" "")))

(defn- first-item [& strs]
  (some #(first (re-seq #"/gnu/store/[0-9a-z]{32}-[^/\s\"'=:]+" (str %))) strs))

(defn- package [item] (second (re-find #"^(.*?)(-[0-9][^-]*)*$" (or (short-name item) ""))))

(defn- index-closure [closure]
  (reduce (fn [m item]
            (if-let [p (package item)]
              (let [prev (get m p)]
                (if (or (nil? prev) (pos? (compare item prev)))
                  (assoc m p item)
                  m))
              m))
          {} closure))

(defn- current-of [closure-or-idx item]
  (let [p (package item)]
    (if (map? closure-or-idx)
      (some-> (get closure-or-idx p) short-name)
      (some->> closure-or-idx (filter #(= p (package %))) sort last short-name))))

(defn- by-pid [facts] (into {} (map (juxt :pid identity)) (:procs facts)))

(defn- loaded-ms [facts id start-ms]
  (max (or start-ms 0) (get-in facts [:stamps id] 0)))

(defn- effective-argv
  "Argv scanned for stale store items. A live-reloaded `kaj server` keeps
  `--fallback <old-exe>` in /proc/pid/cmdline after the new binary has taken
  over; drop that dead handback path so `make status` checks the running exe."
  [argv]
  (if (and (= "kaj" (some-> (first argv) (str/replace #".*/" "")))
           (= "server" (second argv))
           (some #{"--exec-reload"} argv))
    (loop [xs (seq argv) out []]
      (if-not xs
        out
        (if (and (= "--fallback" (first xs)) (next xs))
          (recur (nnext xs) out)
          (recur (next xs) (conj out (first xs))))))
    argv))

(defn- old-items [facts proc]
  (when-let [closure (:closure facts)]
    (sort (remove closure (store-items (str (:exe proc) " " (str/join " " (effective-argv (:argv proc)))))))))

(defn- newer [facts id ms]
  (let [[path t] (get-in facts [:sources id])]
    (when (and t (> t ms)) [path t])))

(defn- proc-why [facts id proc]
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

(defn names-apart
  "Short names for two store items; when the versions match, the hash prefix tells them apart."
  [a b]
  (let [[na nb] (map short-name [a b])
        tag #(str %1 " (" (subs %2 11 19) ")")]
    (if (and na (= na nb)) [(tag na a) (tag nb b)] [na nb])))

(defn- profile-why [facts bin proc]
  (let [want (get-in facts [:profile-bins bin])
        exe (:exe proc)]
    (when (and bin want exe (str/starts-with? exe "/gnu/store/") (not= exe want))
      (let [[running home] (names-apart (first (store-items exe)) (first (store-items want)))]
        (str "runs " running ", Home has " home)))))

(defn- row [m] (merge {:state :fresh} m))

(defn- matches? [spec {:keys [argv exe]}]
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

(def obs-late-ms (* 3 60 1000))

(defn obs-row [{:keys [obs now-ms services]}]
  (when obs
    (let [age (- now-ms (:last-ms obs))
          has-svc? (some #(and (= :home (:scope %)) (= "obs-collector" (:name %))) services)]
      (when (or (> age obs-late-ms) (not has-svc?))
        (row (cond-> {:id "obs-collector" :label "obs collector" :group :home
                      :running (str "last sample " (quot age 1000) " s ago")}
               (> age obs-late-ms)
               (assoc :state :down :why "no sample in the last three minutes"
                      :fix {:cmd "herd restart obs-collector" :run [:herd :home "obs-collector"]})))))))

(defn system-herd-row [{:keys [system-herd-error]}]
  (when system-herd-error
    (row {:id "system:herd" :label "system Shepherd status" :group :system
          :state :stale
          :why (str "could not query system services via sudo herd: " system-herd-error)
          :fix {:cmd "/run/privileged/bin/sudo -n /run/current-system/profile/bin/herd status"
                :manual "check sudoers / setuid sudo path"}})))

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

(defn- switch-fix
  "What make switch does, or did, about its own system service NAME that runs an
  old build or does not run: {:pending ...} while its restarts still run, else a
  manual fix that says why it is left. The first argument is what
  /run/switch-restarts.edn holds; it names each service it is to restart, with
  nil until it did."
  [{:keys [state services]} name cmd]
  (let [said (get services name)
        due? (and (nil? said) (contains? services name))]
    (cond
      (and due? (= state :running)) {:pending "make switch is restarting it now" :cmd "nothing: run make status again in a minute"}
      (and due? (= state :waiting)) {:pending "it restarts by itself after segel does"
                                            :cmd "segel restart; until then biogate would refuse the old segel, and Touch ID prompts would show no overlay"}
      (and said (not= said "ok")) {:cmd cmd :manual (str "make switch could not restart it: " said)}
      :else {:cmd cmd :manual (or (first-setup name) "the next make switch that changes the system restarts it; sooner needs your sudo password")})))

(defn- service-fix [{:keys [restartable switch-restarted switch-restarts agy-turns]} {:keys [scope name]}]
  (cond (and (= name "root") (= scope :system)) {:cmd "sudo reboot" :manual "reboot"}
        (= name "root") {:cmd "home-shepherd-restart" :manual "restarts every Home service"}
        (and (= scope :home) (manual-home-services name))
        {:cmd (str "herd restart " name) :manual (manual-home-services name)}
        (and (= scope :home) (agy-turn-services name) (nil? agy-turns))
        {:cmd (str "herd restart " name) :manual "utkik did not say whether an agy turn runs, and a restart ends it"}
        (and (= scope :home) (agy-turn-services name) (pos? agy-turns))
        {:pending (str agy-turns " agy turn(s) would end with it") :cmd "make refresh once they are done"}
        (= scope :home) {:cmd (str "herd restart " name) :run [:herd :home name]}
        (contains? restartable name) {:cmd (str "sudo herd restart " name) :run [:herd :system name]}
        (contains? switch-restarted name) (switch-fix switch-restarts name (str "sudo herd restart " name))
        :else {:cmd (str "sudo herd restart " name " (or reboot)") :manual "needs your sudo password"}))

(def optional-stopped-services #{"kanata" "ydotoold" "varv-emacs"})

(def crash-window-ms (* 5 60 1000))

(def crash-threshold 3)

(defn- recent-exits [now-ms exits]
  (when (and now-ms (seq exits))
    (let [cutoff (- now-ms crash-window-ms)]
      (vec (filter #(>= (:at %) cutoff) exits)))))

(defn- stopped-service-fix [{:keys [restartable switch-restarted switch-restarts]} {:keys [scope name disabled? gave-up?]} recent]
  (let [cmd (if (= scope :system)
              (if disabled?
                (str "sudo herd enable " name " && sudo herd start " name)
                (str "sudo herd start " name))
              (if disabled?
                (str "herd enable " name " && herd start " name)
                (str "herd start " name)))]
    (cond
      (and (= scope :system) (contains? switch-restarted name)) (switch-fix switch-restarts name cmd)
      (first-setup name) {:cmd cmd :manual (first-setup name)}
      (seq recent) {:cmd cmd :manual "repeated recent exits; inspect log before restarting"}
      (and disabled? (not gave-up?)) {:cmd cmd :manual "someone disabled it, so only you turn it back on"}
      (and (= scope :home) (manual-home-services name)) {:cmd cmd :manual (manual-home-services name)}
      (= scope :home) {:cmd cmd :run [:herd-enable-start :home name]}
      (contains? restartable name) {:cmd cmd :run [:herd-enable-start :system name]}
      :else {:cmd cmd :manual "needs your sudo password"})))

(defn retired-rows
  "Home services the active generation dropped. Shepherd keeps their old
  definition, so a start or respawn would run a program that may be gone."
  [{:keys [retired]}]
  (for [[name holders] (sort retired)]
    (row {:id (str "home:" name) :label name :group :home
          :state :stale :why "the active Home generation no longer defines it; Shepherd still holds it"
          :fix (cond
                 (seq holders)
                 {:cmd (str "herd restart " (str/join " " holders) ", then make refresh")
                  :manual (str "unloading it would stop " (str/join ", " holders) ", still running on a definition that needs it")}
                 (manual-home-services name) {:cmd (str "herd unload root " name) :manual (manual-home-services name)}
                 :else {:cmd (str "herd unload root " name) :run [:herd-unload name]})})))

(defn service-rows [facts claimed]
  (let [procs (by-pid facts)
        now-ms (:now-ms facts)
        with-fix (fn [m state fix] (assoc m :state (if (:pending fix) :pending state) :fix fix))]
    (keep
     (fn [{:keys [scope name pid command stopped? disabled? gave-up? exits] :as svc}]
       (cond
         stopped?
         (when (or disabled? (not (optional-stopped-services name)))
           (let [recent (recent-exits now-ms exits)]
             (row (with-fix
                   {:id (str (clojure.core/name scope) ":" name)
                    :label name :group scope
                    :running (if disabled? "disabled" "stopped")
                    :why (if disabled?
                           (str (if gave-up? "stopped and disabled by Shepherd" "stopped and disabled with herd disable")
                                (when-let [r (:reason (last exits))] (str " (" r ")")))
                           "stopped")}
                   :down (stopped-service-fix facts svc recent)))))
         (not (claimed name))
         (let [proc (cond-> (merge {:argv (str/split (or command "") #" ")} (procs pid))
                      ;; Guix Home reloads new shepherd.conf into the running Shepherd, so its initial argv path goes stale harmlessly.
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
                         :fix {:cmd (str "check ~/.local/state/" name ".log") :manual (or (first-setup name) "fix crash loop")})
                  (and (< (count recent) crash-threshold) why)
                  (-> (assoc :why why :current (some->> (old-items facts proc) first (current-of (or (:closure-idx facts) (:closure facts)))))
                      (with-fix :stale (service-fix facts svc))))))))
     (:services facts))))

(defn- component-procs [facts spec]
  (let [svc (some #(when (= (:name %) (:service spec)) %) (:services facts))]
    (distinct (concat (when svc (keep #(when (= (:pid %) (:pid svc)) %) (:procs facts)))
                      (filter #(matches? spec %) (:procs facts))))))

(def segel-restart-manual
  "segel restart closes every window but Kaj's, whose shells stay and reconnect; you stay logged in and segel reopens Chrome where it was")

(defn segel-fix [{:keys [running profile]}]
  (cond (and running profile (= running profile)) nil
        (and running profile (= (:core running) (:core profile)))
        {:cmd "segel reload (Clojure only: windows stay)" :run [:segel-reload] :stamp "segel-reload"}
        :else {:cmd "segel restart" :manual segel-restart-manual}))

(defn- by-build-row [facts r proc why]
  (let [fix (segel-fix (:segel facts))
        [path t] (newer facts (:id r) (loaded-ms facts (:id r) (:start-ms proc)))
        built-ms (some->> [(get-in facts [:system :generation-ms]) (get-in facts [:system :verified-ms])] (remove nil?) seq (apply max))]
    (cond
      (and path (not (and built-ms (< t built-ms))))
      (assoc r :state :stale :why (str path " changed after it started")
             :fix {:cmd "make system, then make refresh (or SEGEL_DIR=~/guix/projects/segel make system)"
                   :manual "make system (sudo)"})
      fix (assoc r :state :stale :why why :fix fix)
      :else (assoc r :running (str (:running r) ", running the system's build")))))

(defn component-row [facts spec procs-of]
  (let [{:keys [id label of of-service fix note]} spec]
    (cond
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
                current (some->> (mapcat #(old-items facts %) procs) first (current-of (or (:closure-idx facts) (:closure facts))))]
            (row (cond
                   (empty? stale) r
                   (:by-build spec) (cond-> (by-build-row facts r (ffirst stale) (second (first stale)))
                                      current (assoc :current current))
                   :else (assoc r :state :stale :why (second (first stale))
                                :fix (fix-for spec (ffirst stale)) :current current)))))))))

(defn- popup-loop?
  "Whether ARGV is the loop that keeps varv's next popup started ahead."
  [argv]
  (boolean (and (some #(str/ends-with? % "/varv-popup") argv) (some #{"--warm"} argv))))

(def ^:private script-interpreters #{"snabb" "bb" "guile" "python3" "node" "bash"})

(defn- script-label [argv]
  (let [base #(str/replace (str %) #".*/" "")
        parts (if (and (script-interpreters (base (first argv))) (next argv))
                (rest argv)
                argv)]
    (str/join " " (take 2 (map base parts)))))

(defn- descendant-pids
  "PIDs in PROCS whose ancestor chain includes any PID in ROOTS."
  [procs roots]
  (let [parent-of (into {} (map (juxt :pid :ppid)) procs)]
    (into (set roots)
          (for [{:keys [pid]} procs
                :when (loop [p (parent-of pid) n 0]
                        (cond (or (nil? p) (<= p 1) (> n 16)) false
                              (contains? roots p) true
                              :else (recur (parent-of p) (inc n))))]
            pid))))

(defn script-rows [facts claimed-pids]
  (for [proc (:procs facts)
        :when (and (seq (:files proc)) (not (claimed-pids (:pid proc))))
        :let [why (proc-why facts nil proc)]]
    (row (cond-> {:id (str "script:" (:pid proc)) :label (script-label (:argv proc))
                  :group :session :pid (:pid proc)}
           why (assoc :state :stale :why why
                      :fix (if (popup-loop? (:argv proc))
                             {:cmd "restart it; the popup it started stays for the next Cmd+I"
                              :run [:respawn (:pid proc) (vec (distinct (concat (:argv proc) ["--replace"])))]}
                             {:cmd (str "restart: " (str/join " " (:argv proc))) :manual "restart it"}))))))

(defn env-holder [argv]
  (let [base (str/replace (str (first argv)) #".*/" "")
        s (str/join " " argv)]
    (cond (and (= base "kaj") (= "server" (second argv))) "kaj server"
          (str/includes? s "shepherd-for-home") "Home Shepherd"
          (and (= base "segel") (not-any? #(re-find #"^(ctl|--(headless|headless-eval|nested|eval))$" %) (rest argv))) "segel")))

(def ca-fix
  {"kaj server" "kill $(cat $XDG_RUNTIME_DIR/kaj/kaj.pid), then open Kaj: its next server takes the session env (Restart Kaj keeps the old one)"
   "Home Shepherd" "home-shepherd-restart, which restarts every Home service"
   "segel" "log out and in"})

(defn ca-env-row [{:keys [ca-env]}]
  (when (seq ca-env)
    (let [bad (remove :ok? ca-env)]
      (row (cond-> {:id "ca-env" :label "CA certificates in the session env" :group :session
                    :running (str (count (filter :ok? ca-env)) "/" (count ca-env) " have SSL_CERT_FILE")}
             (seq bad)
             (assoc :state :stale
                    :why (str (str/join ", " (map #(str (:label %) " " (:pid %)) bad))
                              (if (next bad) " lack" " lacks") " SSL_CERT_FILE, so git and jj in their children fail certificate checks")
                    :fix {:cmd (str/join "; " (distinct (map #(str (:label %) ": " (ca-fix (:label %))) bad)))
                          :manual (if (every? #(= "kaj server" (:label %)) bad)
                                    kaj-restart-manual
                                    "restart them from the Guix session env")}))))))

(defn links-row [{:keys [links]}]
  (when links
    (let [{:keys [missing]} links]
      (row (cond-> {:id "links" :label "config links in Home" :group :home}
             (seq missing)
             (assoc :state :stale
                    :why (str (count missing) " repo file(s) have no link, such as " (first missing))
                    :fix {:cmd "snabb desktop/stow-home" :run [:stow]}))))))

(defn runtime-row [{:keys [runtime]}]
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

(defn varv-role [argv]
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

(defn- reload-order [files ns-of deps]
  ;; Kahn's algorithm with sorted-set ready queue: O((V + E) log V) instead of O(V^2 * D).
  (let [nodes (set files)
        indeg0 (reduce (fn [m f]
                         (assoc m f (count (filter #(and (contains? nodes %) (not= f %)) (get deps f #{})))))
                       {}
                       nodes)
        rdeps (reduce (fn [m f]
                        (reduce (fn [acc d]
                                  (if (and (contains? nodes d) (not= f d))
                                    (assoc acc d (conj (get acc d []) f))
                                    acc))
                                m
                                (get deps f #{})))
                      {}
                      nodes)
        ready0 (into (sorted-set) (keep (fn [[f d]] (when (zero? d) f)) indeg0))]
    (loop [out (transient [])
           rem-nodes nodes
           indeg indeg0
           ready ready0]
      (if (empty? rem-nodes)
        (mapv ns-of (persistent! out))
        (let [batch (if (seq ready) (vec ready) (vec (sort rem-nodes)))
              out (reduce conj! out batch)
              rem-nodes (reduce disj rem-nodes batch)
              [indeg next-ready]
              (reduce (fn [[ind rdy] u]
                        (reduce (fn [[ind rdy] v]
                                  (if (contains? rem-nodes v)
                                    (let [nd (dec (get ind v 0))]
                                      [(assoc ind v nd) (if (zero? nd) (conj rdy v) rdy)])
                                    [ind rdy]))
                                [ind rdy]
                                (get rdeps u)))
                      [indeg (sorted-set)]
                      batch)]
          (recur out rem-nodes indeg next-ready))))))

(defn varv-rows [{:keys [varv procs stamps] :as facts}]
  (let [{:keys [src loads reloadable ports router-request host-follows] ns-of :ns deps :deps} varv
        pids (into {} (map (juxt :pid identity)) procs)
        mine (keep #(when-let [r (varv-role (:argv %))] (assoc % :role r)) procs)
        shepherd? (fn [p] (or (= 1 (:ppid p)) (some #(re-find #"(^|/)shepherd$" %) (take 3 (get-in pids [(:ppid p) :argv])))))
        acp-of (fn [p] (loop [q p n 0] (cond (nil? q) nil (= :acp (:role q)) q (> n 3) nil
                                               :else (recur (some-> (pids (:ppid q)) (#(assoc % :role (varv-role (:argv %))))) (inc n)))))
        changed (fn [p since] (sort (filter #(> (or (get src %) 0) since) (get loads (:role p)))))
        since (fn [p] (max (or (:start-ms p) 0) (get stamps (str "varv-repl:" (:pid p)) 0)))
        why-of (fn [p] (or (when-let [closure (:closure facts)]
                             (when-let [old (seq (sort (remove closure (store-items (:exe p)))))]
                               (str "runs " (str/join ", " (map short-name old)) ", gone from the current generation")))
                           (when-let [f (first (changed p (since p)))] (str f " changed after it started"))))
        pending (fn [m text cmd] (assoc m :state :pending :fix {:pending text :cmd cmd}))
        leftover? (fn [p] (and (#{:acp :repl :mcp} (:role p)) (:ppid p) (or (nil? (pids (:ppid p))) (shepherd? p))))
        sessions (group-by #(when-let [a (acp-of %)] (or (session-id (:argv a)) (str "pid " (:pid a))))
                           (filter #(and (#{:acp :repl :mcp} (:role %)) (not (leftover? %))) mine))]
    (concat
     (for [p mine :when (= :controller (:role p)) :let [why (why-of p)]]
       (row (cond-> {:id "varv:controller" :label "varv controller (varv-super)" :group :home :pid (:pid p)}
              why (-> (assoc :why why :note "herd restart varv-super restarts only the controller; sessions run in varv-host")
                      (pending "restart pending until idle"
                               "nothing: it exits once its source or its snabb changed and no request is in flight, and Shepherd respawns it")))))
     (for [p mine :when (= :host (:role p)) :let [why (why-of p)]]
       (row (cond-> {:id "varv:host" :label "varv host (varv-host, Tern's sessions)" :group :home :pid (:pid p)}
              (and why (= (:pid p) host-follows))
              (-> (assoc :why why)
                  (pending "restarts by itself once no Worker runs"
                           "nothing: it exits once its code changed, every Worker ended and the Router is idle; Shepherd and the controller start both again"))
              (and why (not= (:pid p) host-follows))
              (assoc :state :stale :why why
                     :fix {:cmd "herd restart varv-host once no Worker runs, or reboot"
                           :manual (str (manual-home-services "varv-host") "; this one predates restarting itself when idle")}))))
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

(defn tern-rows [{:keys [tern] :as facts} procs]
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
                          :current (some->> (old-items facts p) first (current-of (or (:closure-idx facts) (:closure facts))))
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

(defn kaj-rows [facts procs]
  (for [[prof ps] (sort-by (fn [[p _]] (or p "")) (group-by :kaj-profile procs))
        :let [id (if prof (str "kaj:" prof) "kaj")
              label (if prof (str "kaj server (" prof ")") "kaj server")
              stale (keep #(when-let [why (or (profile-why facts "kaj" %) (proc-why facts "kaj" %))] [% why]) ps)
              r {:id id :label label :group :session :pid (str/join "," (sort (map :pid ps)))
                 :running (short-name (apply first-item (mapcat #(cons (:exe %) (:argv %)) ps)))}
              current (some->> (mapcat #(old-items facts %) ps) first (current-of (:closure facts)))
              fix (if prof
                    {:cmd (str "KAJ_PROFILE=" prof " kaj reload (tabs, shells and scrollback stay)")
                     :run [:kaj-reload prof]}
                    {:cmd "kaj reload (tabs, shells and scrollback stay)"
                     :run [:kaj-reload]})]]
    (row (if (empty? stale)
           r
           (assoc r :state :stale :why (second (first stale)) :fix fix :current current)))))

(defn assess [facts]
  (let [facts (assoc facts :closure-idx (index-closure (:closure facts)))
        specs (remove #(or (:of %) (:of-service %)) components)
        procs-of (into {} (for [s specs] [(:id s) (component-procs facts s)]))
        claimed (conj (set (keep :service components)) "varv-super" "varv-host" "switch-restarts")
        service-pids (set (keep :pid (:services facts)))
        claimed-pids (-> (descendant-pids (:procs facts) service-pids)
                         (into (map :pid (apply concat (vals procs-of))))
                         (into (keep #(when (varv-role (:argv %)) (:pid %)) (:procs facts))))]
    (vec (concat [(boot-row facts) (system-row facts) (home-row facts)]
                 (keep identity [(system-herd-row facts) (links-row facts) (ca-env-row facts) (obs-row facts) (runtime-row facts)])
                 (retired-rows facts)
                 (service-rows (update facts :services (partial remove #(and (= :home (:scope %)) (contains? (:retired facts) (:name %))))) claimed)
                 (keep #(component-row facts % procs-of) (remove :own-rows components))
                 (kaj-rows facts (get procs-of "kaj"))
                 (keep identity (tern-rows facts (get procs-of "tern")))
                 (extension-rows facts)
                 (varv-rows facts)
                 (script-rows facts claimed-pids)))))

(defn summary [rows]
  (let [stale (filter #(#{:stale :down} (:state %)) rows)]
    {:total (count rows) :stale (count stale)
     :auto (filter #(get-in % [:fix :run]) stale)
     :manual (remove #(get-in % [:fix :run]) stale)
     :pending (filter #(= :pending (:state %)) rows)}))
