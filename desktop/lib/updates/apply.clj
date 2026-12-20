(ns updates.apply
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [builder]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [updates.check :as check]
            [updates.pins :as pins]
            [updates.version :as ver]))

(def placeholder-hash (apply str (repeat 52 "0")))
(def download-timeout-ms 120000)

(defn failure-msg [e]
  (let [{:keys [cmd exit]} (ex-data e)]
    (if (and cmd exit)
      (str (str/join " " cmd) " exited " exit)
      (or (check/last-line (ex-message e)) (str e)))))

(defn digest-hex
  "Compute hex sha256/sha512 of file without buffering the artifact in the runtime heap."
  [algo file]
  (let [tool (case algo :sha256 "sha256sum" :sha512 "sha512sum")
        {:keys [out]} (p/shell {:out :string :err :string} tool "--" (str file))]
    (-> out str/trim (str/replace #"^\\" "") (str/split #"\s+") first)))

(defn download-file!
  "Stream url directly to path with curl so large artifacts never enter the runtime heap."
  [url path]
  (p/shell {:out :string :err :string}
           "curl" "-fsSL" "--max-time" (str (max 1 (quot download-timeout-ms 1000)))
           "-o" (str path) "--" url))

(defn guix-hash [guix path]
  (last (remove str/blank? (str/split-lines (check/sh guix "hash" (str path))))))

(defn hash-url!
  "Download url to a temp file, optionally verify sha256/sha512, and return its Guix base32 hash."
  [{:keys [guix]} {:keys [name download-url verify-algo verify-digest]}]
  (let [dir (fs/create-temp-dir {:prefix (str "updates-" name "-")})
        path (str (fs/path dir "artifact"))]
    (try
      (download-file! download-url path)
      (when (and verify-algo verify-digest)
        (let [got (digest-hex verify-algo path)]
          (when-not (= (str/lower-case verify-digest) got)
            (throw (ex-info (str download-url " failed " (clojure.core/name verify-algo)
                                 " verification (expected " verify-digest ", got " got ")")
                            {:url download-url :algo verify-algo})))))
      (guix-hash guix path)
      (finally (fs/delete-tree dir)))))

(defn package-module [{:keys [name module]}]
  (or module (str "(engstrand packages " name ")")))

(defn package-var [{:keys [name var]}]
  (or var name))

(defn package-expr [item]
  (str "(@ " (package-module item) " " (package-var item) ")"))

(defn package-source-uri [{:keys [guix repo]} item]
  (let [script (str (fs/create-temp-file {:prefix "updates-uri-" :suffix ".scm"}))]
    (try
      (spit script (str "(use-modules (guix packages))\n"
                        "(let ((uri (origin-uri (package-source " (package-expr item) "))))\n"
                        "  (display (if (string? uri) uri (car uri))))\n"))
      (check/sh {:dir repo} guix "repl" "-L" "modules" "--" script)
      (finally (fs/delete-if-exists script)))))

(defn channels-differ-from-pulled? [{:keys [guix channels-file]}]
  (try
    (let [pinned (sort (map :commit (pins/parse-channels (slurp channels-file))))
          pulled (sort (map :commit (pins/parse-channels (check/sh guix "describe" "-f" "channels"))))]
      (not= pinned pulled))
    (catch Exception _ false)))

(defn- guix-build-cmd [{:keys [guix channels-file builder-flags] :as ctx} extra-args]
  (let [flags (builder-flags)]
    (if (channels-differ-from-pulled? ctx)
      (concat [guix "time-machine" "-C" channels-file] flags ["--"] ["build" "-L" "modules"] flags extra-args)
      (concat [guix "build" "-L" "modules"] flags extra-args))))

(defn source-hash-via-guix!
  "Compute actual source hash by invoking guix build --source against placeholder-hash."
  [{:keys [repo] :as ctx} name expr]
  (let [cmd (guix-build-cmd ctx ["--source" "-e" expr])
        {:keys [exit err]} (apply p/shell {:dir repo :continue true :out :string :err :string} cmd)]
    (or (second (re-find #"actual hash:\s+(\S+)" (str err)))
        (throw (ex-info (str name " source: "
                             (if (zero? exit) "the placeholder hash matched" (check/last-line err)))
                        {})))))

(defn build-expr! [{:keys [repo builder-up?] :as ctx} name expr]
  (println (str "  building " name (if (builder-up?) " on the builder..." " locally...")))
  (let [cmd (guix-build-cmd ctx ["-e" expr])
        {:keys [exit err]} (apply p/shell {:dir repo :continue true :out :string :err :string} cmd)]
    (when-not (zero? exit)
      (throw (ex-info (str name " does not build: " (check/build-failure-summary err)) {})))))

;; --- Unified per-item apply runner ---

(defn apply-each!
  "Apply f to each item independently, collecting {:updated :failed :skipped :conflicts}.
  Never drops partial progress when one item fails. Catches Throwable: snabb's
  OutOfMemoryError is not an Exception, and on 2026-12-19 one escaped here and
  aborted the whole run after channels.scm was already bumped."
  [f items warn!]
  (reduce
   (fn [acc item]
     (try
       (let [res (f item)]
         (case (:status res)
           :skipped (update acc :skipped conj (assoc item :reason (:reason res)))
           :conflict (-> acc
                         (update :conflicts into (:conflicts res))
                         (update :failed conj {:item item :error (str "merge conflicts in "
                                                                      (str/join ", " (:conflicts res)))}))
           (update acc :updated conj (merge item res))))
       (catch Throwable e
         (let [msg (failure-msg e)]
           (when warn! (warn! (:name item) ": " msg "; left as it was"))
           (update acc :failed conj {:item item :error msg})))))
   {:updated [] :failed [] :skipped [] :conflicts []}
   items))

;; --- Appliers ---

(defn apply-channels! [{:keys [channels-file]} items]
  (let [before (slurp channels-file)
        after (pins/bump-channels before items)]
    (if (= before after)
      {:updated [] :failed [] :skipped items :conflicts []}
      (do
        (pins/write-atomic! channels-file after)
        {:updated (vec items) :failed [] :skipped [] :conflicts []}))))

(defn apply-package! [{:keys [pins-file guix no-build?] :as ctx} {:keys [name latest] :as item}]
  (if (= :manual (:apply item))
    (do (println (str "  " name " is updated by hand: review " (or (:changelog item) "upstream")
                      ", then update it to " latest " in pins.lock and its recipe"))
        {:status :skipped :reason "manual"})
    (let [before-text (slurp pins-file)
          pins-data (pins/parse-pins before-text)
          fresh-meta (if (= :json-manifest (get-in item [:check :type]))
                       (if (:download-url item)
                         item
                         (check/check-json-manifest item))
                       item)]
      (when (:error fresh-meta)
        (throw (ex-info (:error fresh-meta) {})))
      (try
        (let [patch-fields (fn [p hash-val]
                             (cond-> (assoc p :version latest :hash hash-val)
                               (:latest-commit fresh-meta) (assoc :commit (:latest-commit fresh-meta))
                               (:latest-build fresh-meta) (assoc :build (:latest-build fresh-meta))))
              new-hash (cond
                         (:download-url fresh-meta)
                         (hash-url! ctx fresh-meta)

                         (= :source (:hash-mode item))
                         (do (pins/write-pins! pins-file
                                               (pins/update-package pins-data name #(patch-fields % placeholder-hash)))
                             (source-hash-via-guix! ctx name (package-expr item)))

                         :else
                         (do (pins/write-pins! pins-file
                                               (pins/update-package pins-data name #(patch-fields % placeholder-hash)))
                             (let [uri (package-source-uri ctx item)]
                               (last (remove str/blank? (str/split-lines (check/sh guix "download" uri)))))))]
          (pins/write-pins! pins-file
                            (pins/update-package pins-data name #(patch-fields % new-hash)))
          (when-not no-build?
            (build-expr! ctx name (package-expr item)))
          {:status :updated :hash new-hash})
        (catch Throwable e
          (pins/write-atomic! pins-file before-text)
          (throw e))))))

(defn- override-expr [name]
  (str "(assoc-ref (@ (engstrand packages latest) %latest-packages) " (pr-str name) ")"))

(defn apply-override! [{:keys [pins-file no-build?] :as ctx} {:keys [name latest] :as item}]
  (let [before-text (slurp pins-file)
        pins-data (pins/parse-pins before-text)
        expr (override-expr name)]
    (try
      (pins/write-pins! pins-file
                        (pins/update-override pins-data name #(assoc % :version latest :hash placeholder-hash)))
      (let [new-hash (source-hash-via-guix! ctx name expr)]
        (pins/write-pins! pins-file
                          (pins/update-override pins-data name #(assoc % :version latest :hash new-hash)))
        (when-not no-build?
          (build-expr! ctx name expr))
        {:status :updated :hash new-hash})
      (catch Throwable e
        (pins/write-atomic! pins-file before-text)
        (throw e)))))

(defn apply-release! [{:keys [pins-file no-build?] :as ctx} {:keys [name latest repo module var] :as item}]
  (when (or (nil? var) (= var "?") (nil? module))
    (throw (ex-info (str name " has no public variable in " (or module "Guix") "; write a variant by hand") {})))
  (let [before-text (slurp pins-file)
        pins-data (pins/parse-pins before-text)
        entry {:name name :version latest :hash placeholder-hash :repo repo :module module :var var}
        expr (override-expr name)]
    (try
      (pins/write-pins! pins-file (pins/add-override pins-data entry))
      (let [new-hash (source-hash-via-guix! ctx name expr)]
        (pins/write-pins! pins-file
                          (pins/update-override (pins/add-override pins-data entry)
                                                name #(assoc % :hash new-hash)))
        (when-not no-build?
          (build-expr! ctx name expr))
        {:status :updated :hash new-hash})
      (catch Throwable e
        (pins/write-atomic! pins-file before-text)
        (throw e)))))

(defn prunable-overrides
  "Return overrides in pins-data whose version <= current upstream Guix version."
  [{:keys [guix]} pins-data]
  (let [overrides (:overrides pins-data)]
    (if (empty? overrides)
      []
      (let [dir (fs/create-temp-dir {:prefix "updates-prune-"})
            script (str (fs/path dir "versions.scm"))
            names-file (str (fs/path dir "names"))]
        (try
          (spit script check/guix-versions-script)
          (spit names-file (str/join "\n" (map :name overrides)))
          (let [out (check/sh {:err :string} guix "repl" "--" script names-file)
                guix-vers (into {}
                                (for [line (remove str/blank? (str/split-lines out))
                                      :let [[n v] (str/split line #"\t")]]
                                  [n v]))]
            (vec (for [{:keys [name version]} overrides
                       :let [gv (get guix-vers name)]
                       :when (and gv (not (ver/newer? version gv)))]
                   {:name name :override version :guix gv})))
          (finally (fs/delete-tree dir)))))))

(defn prune-overrides! [{:keys [pins-file] :as ctx} & [{:keys [dry-run?]}]]
  (let [pins-data (pins/read-pins pins-file)
        prunable (prunable-overrides ctx pins-data)]
    (when (and (seq prunable) (not dry-run?))
      (pins/write-pins! pins-file (pins/remove-overrides pins-data (map :name prunable))))
    prunable))

;; --- Vendored 3-way merge (refuses to advance commit on conflict!) ---

(defn merge-vendored!
  "Three-way merge upstream subtree into desktop/<dir>.
  Returns vector of conflicted relative paths (including modify/delete conflicts)."
  [{:keys [home repo]} {:keys [dir path current latest] repo-slug :repo}]
  (let [git-dir (check/checkout! home repo-slug)
        local (str repo "/desktop/" dir)
        prefix (if path (str path "/") "")
        list-files (fn [commit]
                     (set (for [f (remove str/blank?
                                          (str/split-lines
                                           (check/sh "git" "-C" git-dir "ls-tree" "-r" "--name-only"
                                                     commit "--" (or path "."))))]
                            (subs f (count prefix)))))
        tmp (fs/create-temp-dir {:prefix "updates-merge-"})
        counter (atom 0)
        show (fn [commit file]
               (let [out (str (fs/path tmp (str (swap! counter inc) "-" (subs commit 0 12))))]
                 (p/shell {:out (fs/file out)} "git" "-C" git-dir "show" (str commit ":" prefix file))
                 out))
        base (list-files current)
        theirs (list-files latest)]
    (try
      (vec
       (for [file (sort (into base theirs))
             :let [mine (str (fs/path local file))
                   mine? (fs/exists? mine)
                   rel (str "desktop/" dir "/" file)]
             :when (cond
                     ;; Upstream deleted the file
                     (not (theirs file))
                     (if (and mine? (= (slurp mine) (slurp (show current file))))
                       (do (fs/delete mine) false)
                       ;; Local copy was modified (modify/delete conflict)
                       mine?)

                     ;; Local deleted or never had the file
                     (not mine?)
                     (if (base file)
                       ;; Deleted locally: check if upstream modified it (delete/modify conflict)
                       (not= (slurp (show current file)) (slurp (show latest file)))
                       ;; Newly added upstream
                       (do (fs/create-dirs (fs/parent mine))
                           (fs/copy (show latest file) mine)
                           false))

                     :else
                     (let [ancestor (if (base file)
                                      (show current file)
                                      (str (fs/create-temp-file {:dir tmp})))
                           res (p/shell {:continue true}
                                        "git" "merge-file"
                                        "-L" "local" "-L" "base" "-L" "upstream"
                                        mine ancestor (show latest file))]
                       (pos? (:exit res))))]
         rel))
      (finally (fs/delete-tree tmp)))))

(defn apply-vendored! [{:keys [pins-file] :as ctx} {:keys [name dir latest] :as item}]
  (if (= :manual (:apply item))
    (do (println (str "  " name " is updated by hand: review " (or (:changelog item) "upstream")
                      ", then set its commit in pins.lock to " latest))
        {:status :skipped :reason "manual"})
    (let [conflicts (merge-vendored! ctx item)]
      (if (seq conflicts)
        (do (doseq [c conflicts] (println (str "  conflict: " c)))
            (println (str "  " name ": commit NOT advanced in pins.lock; resolve conflicts then set commit to " latest))
            {:status :conflict :conflicts conflicts})
        (let [pins-data (pins/read-pins pins-file)]
          (pins/write-pins! pins-file (pins/update-vendored pins-data dir #(assoc % :commit latest)))
          {:status :updated})))))

(defn apply-flatpak!
  "System installs need root: Guix's flatpak has no system helper to escalate."
  [{:keys [repo]} {:keys [name installation]}]
  (if (= "system" installation)
    (p/shell {:dir repo} "sudo" "flatpak" "update" "--system" "-y" name)
    (p/shell {:dir repo} "flatpak" "update" "--user" "-y" name))
  {:status :updated})

(defn apply-pi! [{:keys [repo]} {:keys [name latest]}]
  (p/shell {:dir repo} "pi" "install" (str "npm:" name "@" latest))
  {:status :updated})

(defn apply-skills! [{:keys [repo]} items]
  (apply p/shell {:dir repo} "bun" "x" "skills" "update" "-p" "-y" (map :name items))
  {:updated (vec items) :failed [] :skipped [] :conflicts []})

;; --- Read-only builder status & prebuild ---

(defn builder-reachable? []
  (zero? (:exit (p/shell {:continue true :out :string :err :string}
                         "curl" "-fsS" "--max-time" "10" (str builder/publish "/nix-cache-info")))))

(defn read-builder-status
  "Strictly read-only query of builder status (never triggers git push or alerts)."
  []
  (let [{:keys [exit out err]} (apply p/shell {:continue true :out :string :err :string}
                                      (builder/ssh builder/deploy-key "prebuild" "prebuild" "status"))]
    (if (zero? exit)
      (let [s (try (edn/read-string (str/trim out)) (catch Exception _ nil))]
        (if (and (map? s) (seq s))
          {:ok? (not (false? (:ok? s)))
           :state (:state s)
           :rev (:rev s)
           :finished (:finished s)
           :error (:error s)
           :log (:log s)}
          {:ok? true :state :empty}))
      {:ok? false :unreachable? true :error (check/last-line err)})))

(defn format-builder-status [{:keys [ok? unreachable? state rev finished error log]}]
  (let [short-id (some-> rev (subs 0 (min 12 (count rev))))]
    (cond
      unreachable? (str "builder prebuild: unreachable at " builder/host)
      (= state :empty) "builder prebuild: no status recorded yet"
      (= state :running) (str "builder prebuild: building " short-id)
      (not ok?) (str "builder prebuild: " short-id " failed: " error (when log (str "; log " log)))
      :else (str "builder prebuild: ok, " short-id (when finished (str " (" finished ")"))))))

(defn prebuild! [{:keys [repo builder-up? warn!]}]
  (if-not (builder-up?)
    (do (warn! "prebuild skipped: builder unreachable at " builder/publish
               "; the steps below build on the laptop with JOBS=1")
        :skipped)
    (do (println "Building the new tree on the builder (make prebuild)...")
        (try
          (p/shell {:dir repo} "make" "prebuild")
          (println "Checking that the laptop only downloads (make builder)...")
          (try
            (p/shell {:dir repo} "make" "builder")
            :ok
            (catch Exception e
              (warn! "make builder failed: " (failure-msg e)
                     "; the laptop would build what is listed above, so don't pull or switch yet")
              :failed))
          (catch Exception e
            (warn! "prebuild failed: " (failure-msg e)
                   "; the new versions don't build, so don't pull or switch yet")
            :failed)))))
