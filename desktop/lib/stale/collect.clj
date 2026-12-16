;; The facts desktop/lib/stale.clj judges, read from the running system. Every
;; path hangs off (:root ctx) and every command goes through ctx, so a test can
;; point it at a made-up /proc, profiles and herd.
(ns stale.collect
  (:require [babashka.fs :as fs]
            [clojure.edn]
            [clojure.string :as str]
            [stale]
            [stow]))

(defn- path [ctx & parts] (str (apply fs/path (:root ctx "/") (map #(str/replace % #"^/" "") parts))))

(defn- mtime [p] (try (.toMillis (fs/last-modified-time p {:nofollow-links true})) (catch Exception _ nil)))

(defn- real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

(defn- slurp-or
  "P's text, or DFLT. A FileReader, since slurp of a path fails on /proc/stat."
  [p dflt]
  (try (slurp (java.io.FileReader. (str p))) (catch Exception _ dflt)))

(defn- expand [ctx p] (str/replace-first p #"^~(?=/)" (:home ctx)))

(defn newest
  "[path ms] of the newest regular file the repo GLOBS match, or nil."
  [repo globs]
  (->> globs
       (mapcat (fn [g] (if (str/includes? g "*") (fs/glob repo g) (let [p (fs/path repo g)] (when (fs/exists? p) [p])))))
       (filter fs/regular-file?)
       (map (fn [p] [(str (fs/relativize repo p)) (mtime p)]))
       (sort-by second)
       last))

(defn- boot-params [ctx which]
  (let [s (slurp-or (path ctx "run" which "parameters") "")]
    {:kernel (second (re-find #"\(kernel \"([^\"]+)\"\)" s))
     :initrd (second (re-find #"\(initrd \"([^\"]+)\"\)" s))
     :args (second (re-find #"\(kernel-arguments \(([^)]*)\)\)" s))}))

(defn- start-ms
  "When PID started, from field 22 of /proc/PID/stat in clock ticks after boot."
  [ctx btime pid]
  (let [stat (slurp-or (path ctx "proc" (str pid) "stat") nil)
        fields (some-> stat (subs (inc (str/last-index-of stat ")"))) str/trim (str/split #" "))]
    (when (and btime (> (count fields) 19))
      (+ (* 1000 btime) (* 10 (parse-long (nth fields 19)))))))

(def interpreters #{"snabb" "bb" "guile" "python3" "node" "bash"})

(defn- repo-files
  "{realpath ms} of the program ARGV runs when it lives in the repo: argv0, or the
  script an interpreter runs. A script given as an argument, as to wl-paste
  --watch, runs anew each time, so it does not count."
  [ctx argv]
  (into {} (for [a (if (interpreters (str/replace (first argv) #".*/" "")) (take 1 (rest argv)) (take 1 argv))
                 :when (str/starts-with? a "/")
                 :let [r (real (path ctx a))]
                 :when (and r (str/starts-with? r (str (:repo ctx) "/")) (fs/regular-file? r)
                            (not (str/ends-with? r "bb.edn")))]
             [(str (fs/relativize (:repo ctx) r)) (mtime r)])))

(defn procs [ctx]
  (let [btime (some->> (slurp-or (path ctx "proc" "stat") "") (re-find #"(?m)^btime (\d+)") second parse-long)]
    (vec (for [d (fs/list-dir (path ctx "proc"))
               :let [pid (parse-long (str (fs/file-name d)))]
               :when pid
               :let [argv (remove str/blank? (str/split (slurp-or (str d "/cmdline") "") #"\x00"))]
               :when (seq argv)
               :let [exe (try (str (fs/read-link (str d "/exe"))) (catch Exception _ nil))
                     ppid (some->> (slurp-or (str d "/status") "") (re-find #"(?m)^PPid:\s+(\d+)") second parse-long)]]
           (cond-> {:pid pid :ppid ppid :argv (vec argv) :start-ms (start-ms ctx btime pid) :files (repo-files ctx argv)}
             exe (assoc :exe (str/replace exe #" \(deleted\)$" ""))
             (and exe (str/ends-with? exe " (deleted)")) (assoc :deleted? true))))))

(defn ca-env
  "For each process stale/env-holder names whose environ we may read, whether it
  holds SSL_CERT_FILE, and whether it sets REX_AUTOSTART=false."
  [ctx procs]
  (vec (for [{:keys [pid argv]} procs
             :let [label (stale/env-holder argv)]
             :when label
             :let [env (slurp-or (path ctx "proc" (str pid) "environ") nil)]
             :when env]
         {:label label :pid pid :ok? (boolean (re-find #"(^|\x00)SSL_CERT_FILE=" env))
          :autostart-off? (boolean (re-find #"(^|\x00)REX_AUTOSTART=false(\x00|$)" env))})))

(defn parse-exits
  "Timestamped exits under 'Latest exits:' in `herd status NAME`, oldest first."
  [out]
  (when-let [block (second (re-find #"(?s)Latest exits:\n((?:    - .*\n?)*)" (or out "")))]
    (let [fmt (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss")
          zone (java.time.ZoneId/systemDefault)]
      (vec (for [[_ ts reason] (re-seq #"(?m)^    - (\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\s+(.+)$" block)
                 :let [ms (try (-> (java.time.LocalDateTime/parse ts fmt)
                                   (.atZone zone) .toInstant .toEpochMilli)
                               (catch Exception _ nil))]
                 :when ms]
             {:at ms :reason (str/trim reason)})))))

(defn services
  "Shepherd services across :system and :home: running ones with a PID (plus
  recent exits) and stopped ones (with :stopped? and :disabled?)."
  [ctx]
  (vec (for [scope [:system :home]
             :let [herd (fn [& args] (apply (:herd ctx) scope args))
                   status (herd "status")
                   started (some->> status (re-find #"(?s)Started:\n(.*?)(\n\S|$)") second
                                    (re-seq #"(?m)^ \+ (\S+)") (map second))
                   stopped (some->> status (re-find #"(?s)Stopped:\n(.*?)(\n\S|$)") second
                                    (re-seq #"(?m)^ - (\S+)") (map second))]
             entry (concat
                    (for [name started
                          :let [out (herd "status" name "-n" "0")
                                pid (some->> out (re-find #"Main PID: (\d+)") second parse-long)
                                exits (parse-exits out)]
                          :when pid]
                      (cond-> {:scope scope :name name :pid pid
                               :command (some->> out (re-find #"Command: (.*)") second)}
                        (seq exits) (assoc :exits exits)))
                    (for [name stopped
                          :let [out (herd "status" name "-n" "0")
                                exits (parse-exits out)]]
                      (cond-> {:scope scope :name name :stopped? true
                               :disabled? (boolean (re-find #"It is disabled\." (or out "")))}
                        (seq exits) (assoc :exits exits))))]
         entry)))

(defn obs
  "When the obs collector last wrote its store, or nil when it never has."
  [ctx]
  (let [dir (path ctx (:home ctx) ".local/state/obs")
        ts (keep mtime [(str dir "/obs.db") (str dir "/obs.db-wal")])]
    (when (seq ts) {:last-ms (apply max ts)})))

(defn- ghostty? [{:keys [argv]}]
  (and (re-find #"^\.?ghostty(-real)?$" (str/replace (str (first argv)) #".*/" ""))
       (not-any? #(str/starts-with? % "+") (rest argv))))

(defn- catches-usr2?
  "Whether PID handles SIGUSR2, bit 12 of SigCgt: Ghostty reloads its config on
  it, and a process that does not would die of it."
  [ctx pid]
  (boolean (some-> (slurp-or (path ctx "proc" (str pid) "status") "")
                   (->> (re-find #"SigCgt:\s*([0-9a-fA-F]+)")) second (BigInteger. 16) (.testBit 11))))

(defn- ghostty-snapshot-file [ctx pid start-ms ext]
  (str (fs/path (:stamps ctx) "ghostty" (str pid "-" start-ms "." ext))))

(defn ghostty
  "Each Ghostty process: its config files with the time each last changed, the
  link followed to the repo, their text, and what make refresh saved when it last
  reloaded it."
  [ctx procs]
  (vec (for [{:keys [pid argv start-ms] :as p} procs
             :when (ghostty? p)
             :let [opt (fn [k] (some #(second (re-find (re-pattern (str "^--" k "=(.*)$")) %)) argv))
                   default? (not= "false" (opt "config-default-files"))
                   home-cfg (str (:home ctx) "/.config/ghostty")
                   paths (concat (when default? (concat [(str home-cfg "/config")
                                                         (str home-cfg "/tokens.conf")]
                                                        (map str (fs/glob (path ctx home-cfg "themes") "*"))))
                                 (keep #(second (re-find #"^--config-file=(.*)$" %)) argv))
                   files (for [f (distinct paths)
                               :let [f (expand ctx f)
                                     p (if (str/starts-with? f (:root ctx "/")) f (path ctx f))]
                               :when (fs/exists? p)]
                           [f (mtime (real p))])
                   snap (ghostty-snapshot-file ctx pid start-ms "conf")]]
         {:pid pid :start-ms start-ms :class (opt "class") :usr2? (catches-usr2? ctx pid)
          :files (into {} files)
          :text (str/join "\n" (keep (fn [[f _]] (slurp-or (if (str/starts-with? f (:root ctx "/")) f (path ctx f)) nil)) files))
          :snapshot (slurp-or snap nil)
          :pending (some-> (slurp-or (ghostty-snapshot-file ctx pid start-ms "pending") nil) str/split-lines (->> (remove str/blank?)) vec)})))

(defn ghostty-reloaded!
  "Record that Ghostty PID took TEXT now, with PENDING the settings its open
  windows still lack."
  [ctx pid start-ms text pending]
  (fs/create-dirs (fs/path (:stamps ctx) "ghostty"))
  (spit (ghostty-snapshot-file ctx pid start-ms "conf") text)
  (spit (ghostty-snapshot-file ctx pid start-ms "pending") (str/join "\n" pending)))

(defn ghostty-seed!
  "Save what each fresh Ghostty without a snapshot runs, so a later reload can
  tell which settings changed."
  [ctx ghosts]
  (doseq [{:keys [pid start-ms text snapshot]} ghosts :when (nil? snapshot)]
    (ghostty-reloaded! ctx pid start-ms text [])))

(defn extensions
  "The Chrome extensions ext-reload serves: newest source change and newest build output."
  [ctx]
  (let [root (fs/path (:repo ctx) "desktop/build/chrome")]
    (vec (for [d (when (fs/exists? root) (sort (fs/list-dir root)))
               :when (and (fs/exists? (fs/path d "bb.edn")) (fs/exists? (fs/path d "ext/manifest.json")))
               :let [rel (str (fs/relativize (:repo ctx) d))]]
           {:name (str (fs/file-name d))
            :src (newest (:repo ctx) [(str rel "/src/**") (str rel "/ext/manifest.json") (str rel "/shadow-cljs.edn")])
            :built-ms (last (sort (keep mtime (fs/glob (str d "/ext") "**.js"))))}))))

(def stow-ignored
  "Files GNU Stow skips by default, so they never get a link."
  #"(^|/)(\.git|\.gitignore|node_modules)(/|$)|~$|(^|/)\.?#|^(README|LICENSE|COPYING)[^/]*$")

(declare varv-root)

(defn links
  "Repo files desktop/stow-home would link (from shared desktop/lib/stow.clj)
  that have no link in Home yet."
  [ctx]
  (let [repo (:repo ctx)
        varv (when-let [r (varv-root ctx)]
               (when (fs/directory? r) r))]
    {:missing (vec (sort (for [[src dst label] (stow/link-pairs repo varv)
                               :let [dir (fs/path src)]
                               :when (fs/directory? dir)
                               f (fs/glob dir "**" {:hidden true})
                               :let [rel (str (fs/relativize dir f))]
                               :when (and (fs/regular-file? f) (not (re-find stow-ignored rel))
                                          (not (fs/exists? (path ctx (:home ctx) dst rel))))]
                           (str label "/" rel))))}))

(defn stamps [ctx]
  (let [dir (:stamps ctx)]
    (into {} (for [f (when (and dir (fs/exists? dir)) (fs/list-dir dir))
                   :when (fs/regular-file? f)]
               [(str/replace (str (fs/file-name f)) "__" ":") (mtime f)]))))

(defn stamp!
  "Record that ID took its sources at MS, by default now: the file's mtime. A
  refresh passes the time it started, so a change made while it ran stays newer."
  [ctx id & [ms]]
  (fs/create-dirs (:stamps ctx))
  (let [f (str (fs/path (:stamps ctx) (str/replace id ":" "__")))]
    (spit f (str (or ms (System/currentTimeMillis)) "\n"))
    (when ms (fs/set-last-modified-time f (java.nio.file.attribute.FileTime/fromMillis ms)))))

(defn restartable
  "System services sudo restarts without a password: %restartable-services in
  modules/engstrand/features/agent-control.scm."
  [repo]
  (some->> (slurp-or (str repo "/modules/engstrand/features/agent-control.scm") nil)
           (re-find #"(?s)\(define %restartable-services\s+'\(([^)]*)\)") second
           (re-seq #"\"([^\"]+)\"") (map second) set))

(def varv-unsafe
  "Text that marks a varv namespace as holding state or types a reload would
  replace under the code that uses them: such a namespace is never hot-reloaded."
  #"\(defonce|\(atom[\s)]|\(volatile!|\(defrecord|\(deftype|\(defprotocol|\(defmulti|\(Thread\.|\(future[\s)]|\(promise\)|\(agent |\(ref |\(Object\.\)|\(start[\w-]*!")

(defn- file-ns [rel]
  (some-> (re-find #"src/(.+)\.clj$" rel) second (str/replace "/" ".") (str/replace "_" "-") symbol))

(defn- ns-deps
  "The varv namespaces TEXT requires: those in its ns form and any it quotes, as
  requiring-resolve does, or names first in a vector, as a require spread over
  lines does."
  [text known]
  (let [form (try (read-string text) (catch Exception _ nil))
        listed (when (and (seq? form) (= 'ns (first form)))
                 (for [clause (rest form) :when (and (seq? clause) (= :require (first clause)))
                       spec (rest clause)]
                   (if (vector? spec) (first spec) spec)))
        quoted (map (comp symbol second) (re-seq #"['\[](varv(?:\.[\w-]+)+)" text))]
    (set (filter known (concat listed quoted)))))

(defn varv-root
  "varv's checkout: the directory holding bb.edn above the real bin/ of
  ~/.local/bin/varv (~/projects/varv since T359), or nil."
  [ctx]
  (some-> (real (path ctx (:home ctx) ".local/bin/varv")) fs/parent fs/parent
          (#(when (fs/exists? (fs/path % "bb.edn")) (str %)))))

(defn varv
  "What varv code each kind of varv process loads, read from the source:
  {:src {file ms} :ns {file ns} :reloadable #{file} :loads {role #{file}}
  :ports {pid port-file} :router-request {...}}. The controller and every
  session's acp run varv.main, the MCP server varv.mcp, and a session's REPL
  loads init.clj and what it requires. Files in the repo are named relative to
  it, others (a varv checkout outside it) by absolute path."
  [ctx procs]
  (let [root (varv-root ctx)
        rel #(let [p (str %)] (if (str/starts-with? p (str (:repo ctx) "/")) (str (fs/relativize (:repo ctx) p)) p))
        abs #(if (fs/absolute? %) % (str (fs/path (:repo ctx) %)))
        srcs (when root (filter fs/regular-file? (fs/glob root "src/**.clj")))
        texts (into {} (map (fn [f] [(rel f) (slurp (str f))])) srcs)
        by-ns (into {} (keep (fn [f] (some->> (file-ns f) (vector f)))) (keys texts))
        file-of (into {} (map (fn [[f n]] [n f])) by-ns)
        known (set (keys file-of))
        deps (into {} (map (fn [[f t]] [f (ns-deps t known)])) texts)
        closure (fn [roots]
                  (loop [seen #{} todo (vec (keep file-of roots))]
                    (if-let [f (peek todo)]
                      (recur (conj seen f) (into (pop todo) (remove seen (keep file-of (deps f)))))
                      seen)))
        bb-edn (some-> root (fs/path "bb.edn") rel)
        init (real (path ctx (:home ctx) ".config/varv/init.clj"))
        configs (distinct (map rel (concat (filter fs/regular-file? (fs/glob (fs/path (:repo ctx) "desktop/configs/varv") "**"))
                                           (when (and init (fs/regular-file? init)) [init]))))
        with-edn #(cond-> % bb-edn (conj bb-edn))]
    {:src (into {} (map (fn [f] [f (mtime (abs f))])) (concat (keys texts) (when bb-edn [bb-edn]) configs))
     :ns by-ns
     :deps (into {} (map (fn [[f ns]] [f (set (keep file-of ns))])) deps)
     :reloadable (set (remove #(re-find varv-unsafe (texts %)) (keys texts)))
     :loads {:controller (with-edn (closure ['varv.main]))
             :host (with-edn (closure ['varv.main]))
             :acp (with-edn (closure ['varv.main]))
             :mcp (with-edn (closure ['varv.mcp]))
             :repl (-> (closure (ns-deps (slurp-or init "") known)) with-edn (into configs))}
     :ports (into {} (for [{:keys [pid argv]} procs
                           :when (some #(str/includes? % "babashka.nrepl.server") argv)
                           :let [env (slurp-or (path ctx "proc" (str pid) "environ") "")
                                 port-file (some->> (re-find #"(?:^|\x00)VARV_PORT_FILE=([^\x00]+)" env) second)]
                           :when port-file]
                       [pid port-file]))
     :router-request (some-> (:super-dir ctx) (fs/path "restart-router") str (slurp-or nil)
                             (#(try (read-string %) (catch Exception _ {}))))}))

(defn tern
  "{pid PID.edn} of each running Tern (T252), from $XDG_RUNTIME_DIR/tern, each
  with :init-ms, when its init.clj last changed (followed through links, as
  Tern reads it)."
  [ctx]
  (when-let [dir (:tern-run ctx)]
    (into {} (for [f (when (fs/directory? dir) (fs/glob dir "*.edn"))
                   :let [m (try (clojure.edn/read-string (slurp (str f))) (catch Exception _ nil))]
                   :when (and (map? m) (:pid m))]
               [(:pid m) (assoc m :init-ms (when (:init m)
                                             (let [i (java.io.File. (str (:init m)))] (when (.exists i) (.lastModified i)))))]))))

(def system-config-globs
  "What make switch builds into the system."
  ["modules/engstrand/system/**" "modules/engstrand/asahi/**" "modules/engstrand/build/**"
   "modules/engstrand/packages/**" "modules/engstrand/config.scm"
   "modules/engstrand/features/{agent-control,desktop,input,packages,remote-access,socratic,system-design-prep,tailnet-index,tailscale,terminal-mux,video}.scm"
   "modules/engstrand/features/tailnet-index.html"
   "desktop/configs/keybindings/remap.edn" "desktop/configs/design/tokens.edn"
   "desktop/configs/segel/wallpaper.jpg"
   "desktop/build/{greeter,roder,root-helper,segel}/**"
   "desktop/system.scm" "channels.scm" "checkouts.lock"])

(def home-config-globs
  "What make home builds into Home."
  ["modules/engstrand/features/**" "modules/engstrand/packages/**"
   "modules/engstrand/asahi/{home-sound,beatdrop,sound,video}.scm"
   "modules/engstrand/config.scm"
   "desktop/build/home/{chrome-fonts.conf,rex-skal.bash_profile}"
   "desktop/build/{beatdrop/pw,obs-sampler,brygga/csrc}/**"
   "desktop/home.scm" "channels.scm" "checkouts.lock"])

(defn facts [ctx]
  (let [system-link (path ctx "var/guix/profiles/system")
        gen (try (str (fs/read-link system-link)) (catch Exception _ nil))
        home-link (path ctx "var/guix/profiles/per-user" (:user ctx) "guix-home")
        home-gen (try (str (fs/read-link home-link)) (catch Exception _ nil))
        current (real (path ctx "run/current-system"))
        home-active (real (path ctx (:home ctx) ".guix-home"))
        procs (future (procs ctx))
        services (future (services ctx))
        system-closure (future (some-> current ((:requisites ctx)) set))
        closure (future (let [sc @system-closure
                              hc (some-> home-active ((:requisites ctx)))]
                          (when (or sc hc) (into (or sc #{}) hc))))]
    {:now-ms (System/currentTimeMillis)
     :boot {:current (boot-params ctx "current-system") :booted (boot-params ctx "booted-system")}
     :system (let [verified (path ctx (:home ctx) ".local/state/guix-switch/system-verified")]
               {:current current :latest (real system-link)
                :generation-ms (when gen (mtime (str (fs/path (fs/parent system-link) gen))))
                ;; make switch found the config builds the running system (T288).
                :verified-ms (when (and current (= current (str/trim (slurp-or verified ""))))
                               (mtime verified))})
     :config (newest (:repo ctx) system-config-globs)
     :home-config (newest (:repo ctx) home-config-globs)
     :home (let [verified (path ctx (:home ctx) ".local/state/guix-switch/home-verified")]
             {:active home-active
              :latest (real home-link)
              :generation-ms (when home-gen (mtime (str (fs/path (fs/parent home-link) home-gen))))
              :verified-ms (when (and home-active (= home-active (str/trim (slurp-or verified ""))))
                             (mtime verified))})
     :closure @closure
     :services @services
     :procs @procs
     :ghostty (ghostty ctx @procs)
     :ca-env (ca-env ctx @procs)
     :sources (into {} (for [{:keys [id sources inputs source-root source-env]} stale/components
                             :let [root (or (some-> source-env System/getenv not-empty)
                                            (some->> source-root (expand ctx)))
                                   root (some->> root (path ctx))
                                   hit (or (when (and sources root (fs/directory? root))
                                             (some-> (newest root sources) (update 0 #(str root "/" %))))
                                           (when (and sources (not source-root)) (newest (:repo ctx) sources))
                                           (last (sort-by second (keep (fn [p] (let [p (path ctx (expand ctx p))]
                                                                                 (some->> (mtime p) (vector p))))
                                                                       inputs))))]
                             :when hit]
                         [id hit]))
     :stamps (stamps ctx)
     ;; What Home's profile runs of each program a component names: a process
     ;; whose store executable differs runs an old build.
     :profile-bins (into {} (for [b (distinct (keep :profile-bin stale/components))
                                  :let [r (real (path ctx (:home ctx) ".guix-home/profile/bin" b))]
                                  :when r]
                              [b r]))
     :links (links ctx)
     :restartable (restartable (:repo ctx))
     :obs (obs ctx)
     :extensions (extensions ctx)
     :runtime (when-let [f (:runtime ctx)] (f))
     ;; {:running :profile} build ids of the session's segel and the system's.
     :segel (when-let [f (:segel-builds ctx)] (f))
     :varv (varv ctx @procs)
     :tern (tern ctx)}))
