(ns stale.collect
  (:require [babashka.fs :as fs]
            [clojure.edn]
            [clojure.string :as str]
            [stale]
            [stow]))

(defn- path [ctx & parts] (str (apply fs/path (:root ctx "/") (map #(str/replace % #"^/" "") parts))))

(defn- mtime [p] (try (.toMillis (fs/last-modified-time p {:nofollow-links true})) (catch Exception _ nil)))

(defn- real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

;; Use FileReader: slurp on a path fails on zero-size /proc files.
(defn- slurp-or [p dflt]
  (try (slurp (java.io.FileReader. (str p))) (catch Exception _ dflt)))

(defn- expand [ctx p] (str/replace-first p #"^~(?=/)" (:home ctx)))

(defn newest [repo globs]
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
     :args (second (re-find #"\(kernel-arguments \(([^)]*)\)\)" s))
     :firmware (real (path ctx "run" which "kernel"))}))

(defn- start-ms [ctx btime pid]
  (let [stat (slurp-or (path ctx "proc" (str pid) "stat") nil)
        fields (some-> stat (subs (inc (str/last-index-of stat ")"))) str/trim (str/split #" "))]
    (when (and btime (> (count fields) 19))
      (+ (* 1000 btime) (* 10 (parse-long (nth fields 19)))))))

(def interpreters #{"snabb" "bb" "guile" "python3" "node" "bash"})

(defn- repo-files [ctx argv]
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
               :let [argv (vec argv)
                     exe (try (str (fs/read-link (str d "/exe"))) (catch Exception _ nil))
                     ppid (some->> (slurp-or (str d "/status") "") (re-find #"(?m)^PPid:\s+(\d+)") second parse-long)
                     kaj-prof (when (and (= "kaj" (str/replace (first argv) #".*/" "")) (= "server" (second argv)))
                                (some-> (slurp-or (str d "/environ") "")
                                        (#(re-find #"(?:^|\x00)KAJ_PROFILE=([^\x00]+)" %))
                                        second not-empty))]]
           (cond-> {:pid pid :ppid ppid :argv argv :start-ms (start-ms ctx btime pid) :files (repo-files ctx argv)}
             exe (assoc :exe (str/replace exe #" \(deleted\)$" ""))
             (and exe (str/ends-with? exe " (deleted)")) (assoc :deleted? true)
             kaj-prof (assoc :kaj-profile kaj-prof))))))

(defn ca-env [ctx procs]
  (vec (for [{:keys [pid argv]} procs
             :let [label (stale/env-holder argv)]
             :when label
             :let [env (slurp-or (path ctx "proc" (str pid) "environ") nil)]
             :when env]
         {:label label :pid pid :ok? (boolean (re-find #"(^|\x00)SSL_CERT_FILE=" env))})))

(defn parse-exits [out]
  (when-let [block (second (re-find #"(?s)Latest exits:\n((?:    - .*\n?)*)" (or out "")))]
    (let [fmt (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss")
          zone (java.time.ZoneId/systemDefault)]
      (vec (for [[_ ts reason] (re-seq #"(?m)^    - (\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\s+(.+)$" block)
                 :let [ms (try (-> (java.time.LocalDateTime/parse ts fmt)
                                   (.atZone zone) .toInstant .toEpochMilli)
                               (catch Exception _ nil))]
                 :when ms]
             {:at ms :reason (str/trim reason)})))))

(defn- gave-up
  "The Home services whose last disable was Shepherd's own, for respawning too
  fast. A herd disable is logged as Disabled service NAME instead. System
  Shepherd logs to a file only root reads, so none of its services are here."
  [ctx]
  (reduce (fn [names line]
            (if-let [[_ own by-herd] (re-find #"^\S+ \S+ (?:Service (\S+) has been disabled\.|(?:Dis|En)abled service (\S+)\.$)" line)]
              (if own (conj names own) (disj names by-herd))
              names))
          #{} (str/split-lines (slurp-or (path ctx (:home ctx) ".local/state/shepherd/shepherd.log") ""))))

(defn parse-detailed-status
  "Parse `herd detailed-status` output into {:services [...] :info {name {...}}}.
  Returns nil when OUT is nil or does not match detailed-status format."
  [out scope own]
  (when (and out (re-find #"(?m)^(?:●|\*) Status of \S+:" out))
    (let [blocks (remove str/blank? (str/split out #"(?m)^(?=(?:●|\*) Status of )"))
          parsed (for [b blocks
                       :let [head (first (str/split-lines b))
                             name (second (re-find #"^(?:●|\*) Status of (\S+):" head))]
                       :when name
                       :let [body (first (str/split b #"\nRecent messages"))
                             running? (boolean (re-find #"(?m)^  It is (?:transient, )?running" body))
                             transient? (str/includes? body "It is transient")
                             stopped? (boolean (re-find #"(?m)^  It is stopped\." body))
                             disabled? (boolean (re-find #"It is disabled\." body))
                             pid (some->> body (re-find #"(?m)^  Main PID: (\d+)") second parse-long)
                             command (some->> body (re-find #"(?m)^  Command: (.*)") second)
                             provides (some->> body (re-find #"(?m)^  Provides: (.*)$") second (re-seq #"\S+"))
                             requires (some->> body (re-find #"(?m)^  Requires: (.*)$") second (re-seq #"\S+"))
                             exits (parse-exits body)]]
                   {:name name
                    :info {:up? running? :transient? transient? :provides provides :requires requires}
                    :svc (cond
                           (and running? pid)
                           (cond-> {:scope scope :name name :pid pid :command command}
                             (seq exits) (assoc :exits exits))
                           stopped?
                           (cond-> {:scope scope :name name :stopped? true :disabled? disabled?}
                             (and disabled? (contains? @own name)) (assoc :gave-up? true)
                             (seq exits) (assoc :exits exits)))})]
      {:services (vec (keep :svc parsed))
       :info (into {} (map (juxt :name :info)) parsed)})))

(defn- services-for-scope [ctx scope]
  (let [herd (fn [& args] (apply (:herd ctx) scope args))
        own (delay (when (= scope :home) (gave-up ctx)))]
    (or (try (parse-detailed-status (herd "detailed-status") scope own)
             (catch Exception _ nil))
        (let [;; -n caps the exits listed as well as the log lines, so -n 0 would
              ;; hide a crash loop. Run per-service queries in parallel when falling back.
              status-of (fn [name] (some-> (herd "status" name "-n" "5") (str/split #"\nRecent messages") first))
              status (herd "status")
              started (some->> status (re-find #"(?s)Started:\n(.*?)(\n\S|$)") second
                               (re-seq #"(?m)^ \+ (\S+)") (map second))
              stopped (some->> status (re-find #"(?s)Stopped:\n(.*?)(\n\S|$)") second
                               (re-seq #"(?m)^ - (\S+)") (map second))
              all-names (distinct (concat started stopped))
              details (into {} (pmap (fn [n] [n (status-of n)]) all-names))]
          {:services
           (vec (concat
                 (for [name started
                       :let [out (get details name)
                             pid (some->> out (re-find #"Main PID: (\d+)") second parse-long)
                             exits (parse-exits out)]
                       :when pid]
                   (cond-> {:scope scope :name name :pid pid
                            :command (some->> out (re-find #"Command: (.*)") second)}
                     (seq exits) (assoc :exits exits)))
                 (for [name stopped
                       :let [out (get details name)
                             exits (parse-exits out)
                             disabled? (boolean (re-find #"It is disabled\." (or out "")))]]
                   (cond-> {:scope scope :name name :stopped? true :disabled? disabled?}
                     (and disabled? (contains? @own name)) (assoc :gave-up? true)
                     (seq exits) (assoc :exits exits)))))
           :info nil}))))

(defn services [ctx]
  (let [sys (future (services-for-scope ctx :system))
        home (future (services-for-scope ctx :home))]
    (into (:services @sys) (:services @home))))

(defn- defined-home-services
  "The names the active Home generation's shepherd.conf defines, or nil when it
  names no service file. Guix names each file after the service's provisions
  joined by -, which also covers one that relies on a default provision, as
  (log-rotation-service) does; the file itself gives the single names."
  [ctx]
  (let [login (slurp-or (path ctx (:home ctx) ".guix-home/on-first-login") "")
        conf (some->> login (re-find #"\"(/[^\"]+-shepherd\.conf)\"") second (path ctx))
        files (some->> (some-> conf (slurp-or nil)) (re-seq #"\"(/[^\"]+-shepherd-([^\"/]+)\.scm)\""))]
    (not-empty
     (into #{} (mapcat (fn [[_ f joined]]
                         (cons joined (some->> (slurp-or (path ctx f) nil) (re-find #"service \(quote \(([^()]+)\)\)")
                                               second (re-seq #"\S+")))))
           files))))

(defn- compute-retired [defined listed info]
  (when-let [unknown (seq (remove (conj defined "root") listed))]
    (let [gone (set (remove #(or (get-in info [% :transient?])
                                 (empty? (get-in info [% :provides]))
                                 (some defined (get-in info [% :provides]))
                                 (defined (str/join "-" (get-in info [% :provides]))))
                            unknown))
          canonical (into {} (for [[n {:keys [provides]}] info, p provides] [p n]))
          needs (fn needs [seen n]
                  (reduce (fn [seen r] (if (seen r) seen (needs (conj seen r) r)))
                          seen (keep canonical (get-in info [n :requires]))))
          holders (for [n listed :when (and (get-in info [n :up?]) (not (gone n))), r (needs #{} n)] [r n])]
      (into {} (for [g gone] [g (vec (sort (for [[r n] holders :when (= r g)] n)))])))))

(defn retired
  "Home services the running Shepherd still holds though the active generation
  dropped them (Guix Home only loads the new definitions): a map of name to the
  running services that stay and still need it, directly or not."
  ([ctx] (retired ctx nil))
  ([ctx home-info]
   (when-let [defined (defined-home-services ctx)]
     (if (seq home-info)
       (compute-retired defined (keys home-info) home-info)
       (let [herd (fn [& args] (apply (:herd ctx) :home args))
             listed (map second (re-seq #"(?m)^ [-+*!^v] (\S+)" (or (herd "status") "")))]
         (when (seq (remove (conj defined "root") listed))
           (let [info (into {} (pmap (fn [n]
                                       (let [out (or (herd "status" n "-n" "0") "")]
                                         [n {:up? (boolean (re-find #"(?m)^  It is (transient, )?running" out))
                                             :transient? (str/includes? out "It is transient")
                                             :provides (some->> (re-find #"(?m)^  Provides: (.*)$" out) second (re-seq #"\S+"))
                                             :requires (some->> (re-find #"(?m)^  Requires: (.*)$" out) second (re-seq #"\S+"))}]))
                                     listed))]
             (compute-retired defined listed info))))))))

(defn obs [ctx]
  (let [dir (path ctx (:home ctx) ".local/state/obs")
        now-ms (System/currentTimeMillis)
        facts-ms (when (= "/" (:root ctx))
                   (when-let [q (resolve 'snabb.facts/q)]
                     (try
                       (or (some-> (q {:find '[(max ?t)] :since (* 1000000 (- now-ms (* 10 60000)))
                                       :where '[[_ :obs/mem-avail-kb _ ?t]]})
                                   first :max-t (quot 1000000))
                           (some-> (q {:find '[(max ?t)] :where '[[_ :obs/mem-avail-kb _ ?t]]})
                                   first :max-t (quot 1000000)))
                       (catch Exception _ nil))))
        ts (keep identity (cons facts-ms (keep mtime [(str dir "/obs.db") (str dir "/obs.db-wal")])))]
    (when (seq ts) {:last-ms (apply max ts)})))

(defn extensions [ctx]
  (let [root (fs/path (:repo ctx) "desktop/build/chrome")]
    (vec (for [d (when (fs/exists? root) (sort (fs/list-dir root)))
               :when (and (fs/exists? (fs/path d "bb.edn")) (fs/exists? (fs/path d "ext/manifest.json")))
               :let [rel (str (fs/relativize (:repo ctx) d))]]
           {:name (str (fs/file-name d))
            :src (newest (:repo ctx) [(str rel "/src/**") (str rel "/ext/manifest.json") (str rel "/shadow-cljs.edn")])
            :built-ms (last (sort (keep mtime (fs/glob (str d "/ext") "**.js"))))}))))

(def stow-ignored
  #"(^|/)(\.git|\.gitignore|node_modules)(/|$)|~$|(^|/)\.?#|^(README|LICENSE|COPYING)[^/]*$")

(declare varv-root utkik-root)

(defn links [ctx]
  (let [repo (:repo ctx)
        varv (when-let [r (varv-root ctx)]
               (when (fs/directory? r) r))]
    {:missing (vec (sort (for [[src dst label] (stow/link-pairs repo varv (utkik-root ctx))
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

(defn stamp! [ctx id & [ms]]
  (fs/create-dirs (:stamps ctx))
  (let [f (str (fs/path (:stamps ctx) (str/replace id ":" "__")))]
    (spit f (str (or ms (System/currentTimeMillis)) "\n"))
    (when ms (fs/set-last-modified-time f (java.nio.file.attribute.FileTime/fromMillis ms)))))

(defn restartable [repo]
  (some->> (slurp-or (str repo "/modules/engstrand/features/agent-control.scm") nil)
           (re-find #"(?s)\(define %restartable-services\s+'\(([^)]*)\)") second
           (re-seq #"\"([^\"]+)\"") (map second) set))

(defn switch-restarted
  "The system services make switch restarts when they run an old build."
  [repo]
  (some->> (slurp-or (str repo "/modules/engstrand/system/activate.scm") nil)
           (re-find #"(?s)\(define %restart-order\s+'\(([^)]*)\)") second str/trim
           (#(str/split % #"\s+")) set))

(defn switch-restarts
  "How the last switch's restarts went: {:state :services}, or nil since boot."
  [ctx]
  (try (clojure.edn/read-string (slurp-or (path ctx "run/switch-restarts.edn") nil)) (catch Exception _ nil)))

(def varv-unsafe
  #"\(defonce|\(atom[\s)]|\(volatile!|\(defrecord|\(deftype|\(defprotocol|\(defmulti|\(Thread\.|\(future[\s)]|\(promise\)|\(agent |\(ref |\(Object\.\)|\(start[\w-]*!")

(defn- file-ns [rel]
  (some-> (re-find #"src/(.+)\.clj$" rel) second (str/replace "/" ".") (str/replace "_" "-") symbol))

(defn- ns-deps [text known]
  (let [form (try (read-string text) (catch Exception _ nil))
        listed (when (and (seq? form) (= 'ns (first form)))
                 (for [clause (rest form) :when (and (seq? clause) (= :require (first clause)))
                       spec (rest clause)]
                   (if (vector? spec) (first spec) spec)))
        quoted (map (comp symbol second) (re-seq #"(?:'\[?|\[(?=[\w-]+\.))([a-z][\w-]*(?:\.[\w-]+)*)" text))]
    (set (filter known (concat listed quoted)))))

(defn- service-code
  "The repo files a daemon's script SCRIPT loads, by mtime: the namespaces it
  reaches in the lib or src beside its bin (plus desktop/lib for project
  daemons), a project's built helpers, and static web/config assets it reads."
  [ctx script]
  (let [repo-dir (:repo ctx)
        top (fs/parent (fs/parent (fs/path repo-dir script)))
        roots (distinct [(fs/path top "lib") (fs/path top "src") (fs/path repo-dir "desktop" "lib")])
        ns-file (memoize (fn [n]
                           (let [rel (str (str/replace (str n) #"[.-]" {"." "/" "-" "_"}) ".clj")]
                             (some #(let [f (fs/path % rel)] (when (fs/regular-file? f) (str f))) roots))))
        code (loop [seen #{} todo [(str (fs/path repo-dir script))]]
               (if-let [f (peek todo)]
                 (recur (conj seen f)
                        (into (pop todo) (remove seen (keep ns-file (ns-deps (slurp-or f "") ns-file)))))
                 seen))
        built (when (fs/directory? (fs/path top "src")) (filter fs/regular-file? (fs/glob top "build/*")))
        extra (cond
                (= script "desktop/bin/ext-reload")
                (filter fs/regular-file?
                        (concat (fs/glob (fs/path repo-dir "desktop/build/chrome/ext-reload/reloader") "**")
                                [(fs/path repo-dir "desktop/build/chrome/extensions.edn")
                                 (fs/path repo-dir "desktop/build/chrome/icons/sites.edn")]))
                (str/ends-with? script "/bin/utkik")
                (when (fs/directory? (fs/path top "web"))
                  (filter fs/regular-file? (fs/glob (fs/path top "web") "**"))))]
    (into {} (for [f (concat code (map str built) (map str extra))]
               [(str (fs/relativize repo-dir f)) (mtime f)]))))

(defn- with-service-code [ctx services procs]
  (let [service-pid? (set (keep :pid services))]
    (mapv (fn [{:keys [pid files] :as proc}]
            (if (and (service-pid? pid) (seq files))
              (assoc proc :files (into files (mapcat #(service-code ctx %)) (keys files)))
              proc))
          procs)))

(defn agy-turns
  "How many agy threads `utkik list` text OUT shows mid-turn, those that wait
  for an approval included; nil when OUT is nil, since utkik gave no answer."
  [out]
  (when out (count (re-seq #"(?m)^  \S+ +agy +(?:working|on-you) " out))))

(defn varv-root [ctx]
  (some-> (real (path ctx (:home ctx) ".local/bin/varv")) fs/parent fs/parent
          (#(when (fs/exists? (fs/path % "bb.edn")) (str %)))))

(defn utkik-root
  "The utkik checkout: where ~/.local/bin/utkik points, else in-repo
  projects/utkik or ~/projects/utkik when it exists, so its links read as
  missing before the first stow."
  [ctx]
  (or (some-> (real (path ctx (:home ctx) ".local/bin/utkik")) fs/parent fs/parent
              (#(when (fs/exists? (fs/path % "bin" "utkik-agy-hook")) (str %))))
      (let [d (str (fs/path (:repo ctx) "projects" "utkik"))] (when (fs/directory? (fs/path d "bin")) d))
      (let [d (path ctx (:home ctx) "projects/utkik")] (when (fs/directory? (fs/path d "bin")) d))))

(defn varv [ctx procs]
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
        web-assets (when (and root (fs/directory? (fs/path root "src/varv/web")))
                     (map rel (filter fs/regular-file? (fs/glob (fs/path root "src/varv/web") "**"))))
        configs (distinct (map rel (concat (filter fs/regular-file? (fs/glob (fs/path (:repo ctx) "desktop/configs/varv") "**"))
                                           (when (and init (fs/regular-file? init)) [init]))))
        with-edn #(cond-> % bb-edn (conj bb-edn))]
    {:src (into {} (map (fn [f] [f (mtime (abs f))])) (concat (keys texts) web-assets (when bb-edn [bb-edn]) configs))
     :ns by-ns
     :deps (into {} (map (fn [[f ns]] [f (set (keep file-of ns))])) deps)
     :reloadable (set (remove #(re-find varv-unsafe (texts %)) (keys texts)))
     :loads {:controller (-> (closure ['varv.main]) with-edn (into web-assets))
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
     :host-follows (some-> (:super-dir ctx) fs/parent (fs/path "versions" "host.edn") str (slurp-or nil)
                           (#(try (:pid (clojure.edn/read-string %)) (catch Exception _ nil))))
     :router-request (some-> (:super-dir ctx) (fs/path "restart-router") str (slurp-or nil)
                             (#(try (read-string %) (catch Exception _ {}))))}))

(defn tern [ctx]
  (when-let [dir (:tern-run ctx)]
    (into {} (for [f (when (fs/directory? dir) (fs/glob dir "*.edn"))
                   :let [m (try (clojure.edn/read-string (slurp (str f))) (catch Exception _ nil))]
                   :when (and (map? m) (:pid m))]
               [(:pid m) (assoc m :init-ms (when (:init m)
                                             (let [i (java.io.File. (str (:init m)))] (when (.exists i) (.lastModified i)))))]))))

(def system-config-globs
  ["modules/engstrand/system/**" "modules/engstrand/asahi/**" "modules/engstrand/build/**"
   "modules/engstrand/packages/**" "modules/engstrand/services/**"
   "modules/engstrand/config.scm" "modules/engstrand/topology.scm"
   "modules/engstrand/features/{agent-control,audio,bazel,desktop,disk,input,j313-sched,packages,perf,remote-access,socratic,system-design-prep,tailnet-index,tailscale,terminal-mux,touchid,varv,video}.scm"
   "modules/engstrand/features/tailnet-index.html"
   "desktop/configs/keybindings/remap.edn" "desktop/configs/design/tokens.edn"
   "desktop/configs/segel/wallpaper.jpg"
   "desktop/build/{biogate,greeter,j313-sched,roder,root-helper,segel}/**"
   "projects/segel/{src,protocols}/**" "projects/segel/{build.zig,build.zig.zon,guix.scm}"
   "projects/virke/src/**" "projects/virke/{build.zig,build.zig.zon}"
   "desktop/system.scm" "channels.scm" "checkouts.lock" "pins.lock"])

(def home-config-globs
  ["modules/engstrand/features/**" "modules/engstrand/packages/**"
   "modules/engstrand/asahi/{home-sound,beatdrop,sound,touchid,video}.scm"
   "modules/engstrand/config.scm"
   "desktop/build/home/fonts.conf"
   "desktop/build/{beatdrop/pw,factd,obs-sampler}/**"
   "desktop/build/j313-sched/src/handoff.zig"
   "desktop/lib/sqlite.clj"
   "projects/{ane-d,eko,jjui,kaj,skal,snabb,tern,virke}/src/**"
   "projects/{ane-d,eko,jjui,kaj,skal,snabb,tern,virke}/{build.zig,build.zig.zon,guix.scm}"
   "projects/snabb/runtime/**"
   "projects/socratic/{src,resources,subjects}/**"
   "desktop/home.scm" "channels.scm" "checkouts.lock" "pins.lock"])

(defn facts [ctx]
  (let [system-link (path ctx "var/guix/profiles/system")
        gen (try (str (fs/read-link system-link)) (catch Exception _ nil))
        home-link (path ctx "var/guix/profiles/per-user" (:user ctx) "guix-home")
        home-gen (try (str (fs/read-link home-link)) (catch Exception _ nil))
        current (real (path ctx "run/current-system"))
        home-active (real (path ctx (:home ctx) ".guix-home"))
        procs-f (future (procs ctx))
        sys-svc-f (future (services-for-scope ctx :system))
        home-svc-f (future (services-for-scope ctx :home))
        services-f (future (into (:services @sys-svc-f) (:services @home-svc-f)))
        retired-f (future (retired ctx (:info @home-svc-f)))
        procs-enriched-f (future (with-service-code ctx @services-f @procs-f))
        closure-f (if-let [both-fn (:requisites-both ctx)]
                    (future (some-> (both-fn current home-active) set))
                    (let [sc-f (future (some-> current ((:requisites ctx)) set))
                          hc-f (future (some-> home-active ((:requisites ctx)) set))]
                      (future (let [sc @sc-f hc @hc-f]
                                (when (or sc hc) (into (or sc #{}) hc))))))
        config-f (future (newest (:repo ctx) system-config-globs))
        home-config-f (future (newest (:repo ctx) home-config-globs))
        agy-turns-f (future (cond
                              (:agy-turns ctx) ((:agy-turns ctx))
                              (:utkik-list ctx) (agy-turns ((:utkik-list ctx)))))
        links-f (future (links ctx))
        obs-f (future (obs ctx))
        extensions-f (future (extensions ctx))
        runtime-f (future (when-let [f (:runtime ctx)] (f)))
        segel-f (future (when-let [f (:segel-builds ctx)] (f)))
        tern-f (future (tern ctx))
        varv-f (future (varv ctx @procs-enriched-f))
        ca-env-f (future (ca-env ctx @procs-enriched-f))
        services-val @services-f
        sys-herd-err (when-let [err-atom (:system-herd-error ctx)] @err-atom)]
    {:now-ms (System/currentTimeMillis)
     :boot {:current (boot-params ctx "current-system") :booted (boot-params ctx "booted-system")}
     :system (let [verified (path ctx (:home ctx) ".local/state/guix-switch/system-verified")]
               {:current current :latest (real system-link)
                :generation-ms (when gen (mtime (str (fs/path (fs/parent system-link) gen))))
                :verified-ms (when (and current (= current (str/trim (slurp-or verified ""))))
                               (mtime verified))})
     :config @config-f
     :home-config @home-config-f
     :home (let [verified (path ctx (:home ctx) ".local/state/guix-switch/home-verified")]
             {:active home-active
              :latest (real home-link)
              :generation-ms (when home-gen (mtime (str (fs/path (fs/parent home-link) home-gen))))
              :verified-ms (when (and home-active (= home-active (str/trim (slurp-or verified ""))))
                             (mtime verified))})
     :closure @closure-f
     :services services-val
     :system-herd-error sys-herd-err
     :retired @retired-f
     :agy-turns @agy-turns-f
     :procs @procs-enriched-f
     :ca-env @ca-env-f
     :sources (into {} (for [{:keys [id sources inputs source-root source-env]} stale/components
                             :let [root (or (some-> source-env System/getenv not-empty)
                                            (some->> source-root (expand ctx)))
                                   root (some->> root (path ctx))
                                   hit (or (when (and sources root (fs/directory? root))
                                             (some-> (newest root sources) (update 0 #(str root "/" %))))
                                           (when (and sources (not source-root)) (newest (:repo ctx) sources))
                                           (last (sort-by second (keep (fn [p]
                                                                         (let [p (path ctx (expand ctx p))
                                                                               target (or (real p) p)]
                                                                           (some->> (mtime target) (vector p))))
                                                                       inputs))))]
                             :when hit]
                         [id hit]))
     :stamps (stamps ctx)
     :profile-bins (into {} (for [b (distinct (keep :profile-bin stale/components))
                                  :let [r (real (path ctx (:home ctx) ".guix-home/profile/bin" b))]
                                  :when r]
                              [b r]))
     :links @links-f
     :restartable (restartable (:repo ctx))
     :switch-restarted (switch-restarted (:repo ctx))
     :switch-restarts (switch-restarts ctx)
     :obs @obs-f
     :extensions @extensions-f
     :runtime @runtime-f
     :segel @segel-f
     :varv @varv-f
     :tern @tern-f}))
