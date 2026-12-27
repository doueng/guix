(ns updates.check
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [updates.pins :as pins]
            [updates.version :as ver])
  (:import [java.net URLEncoder]
           [java.security MessageDigest]
           [java.util.concurrent Executors]))

(def http-timeout-ms 15000)
(def graphql-timeout-ms 25000)
(def max-rest-concurrency 6)
(def graphql-chunk-size 18)
(def graphql-concurrency 4)

(defn last-line [text]
  (last (remove str/blank? (str/split (str/trim (str text)) #"[\r\n]+"))))

(defn sh [& args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [{} args])]
    (str/trim (:out (apply p/shell (assoc opts :out :string) args)))))

(defn http-json [url]
  (let [resp (http/get url {:timeout http-timeout-ms})]
    (json/parse-string (:body resp) true)))

(defn compare-url [url from to]
  (let [base (str/replace (str url) #"\.git$" "")]
    (if (str/includes? base "git.sr.ht")
      (str base "/log/" to)
      (str base "/compare/" from "..." to))))

(defn changelog-of [{:keys [compare current latest] :as item}]
  (if (and compare current latest)
    (compare-url compare current latest)
    (:changelog item)))

(defn map-bounded
  "Apply f to coll with at most n concurrent threads, preserving order."
  [n f coll]
  (let [items (vec coll)]
    (if (<= (count items) 1)
      (mapv f items)
      (let [pool (Executors/newFixedThreadPool (min n (count items)))]
        (try
          (let [futs (mapv #(.submit pool ^Callable (fn [] (f %))) items)]
            (mapv #(.get %) futs))
          (finally
            (.shutdown pool)))))))

(def ^:private repo-locks (atom {}))
(def ^:private fetched-repos (atom #{}))

(defn- repo-lock [repo]
  (or (get @repo-locks repo)
      (let [o (Object.)]
        (get (swap! repo-locks (fn [m] (if (contains? m repo) m (assoc m repo o)))) repo))))

(defn reset-checkout-session! []
  (reset! fetched-repos #{}))

(defn checkout! [home repo]
  (let [dir (str home "/.cache/checkouts/github.com/" repo)]
    (locking (repo-lock repo)
      (when-not (contains? @fetched-repos dir)
        (if (fs/exists? dir)
          (do (sh "git" "-C" dir "fetch" "-q" "origin")
              (let [{:keys [exit]} (p/shell {:continue true :out :string :err :string}
                                            "git" "-C" dir "symbolic-ref" "-q" "refs/remotes/origin/HEAD")]
                (when-not (zero? exit)
                  (p/shell {:continue true :out :string :err :string}
                           "git" "-C" dir "remote" "set-head" "origin" "-a"))))
          (do (fs/create-dirs (fs/parent dir))
              (sh "git" "clone" "-q" "--filter=blob:none" (str "https://github.com/" repo) dir)))
        (swap! fetched-repos conj dir)))
    dir))

(defn pick-github-release
  "Choose the best release/tag from GitHub GraphQL repository data for item.
  Prefers GitHub's :latestRelease when it matches prefix/shape and is not an older
  maintenance backport; falls back to recent releases, then git tags.
  Never downgrades current; ignores draft/prerelease unless current is prerelease."
  [repo-data {:keys [repo prefix current]}]
  (let [allow-pre? (ver/prerelease? current)
        parse (fn [tag]
                (when-let [v (ver/tag->version tag prefix)]
                  (when (and (or allow-pre? (not (ver/prerelease? v)))
                             (or (some? prefix) (ver/compatible-version-shape? v current)))
                    v)))
        release->cand (fn [{:keys [tagName url isDraft isPrerelease]}]
                        (when-not (or isDraft (and isPrerelease (not allow-pre?)))
                          (when-let [v (parse tagName)]
                            {:version v :url url})))
        latest-rel (some-> (:latestRelease repo-data) release->cand)
        release-candidates (->> (get-in repo-data [:releases :nodes])
                                (keep release->cand))
        tag-candidates
        (->> (get-in repo-data [:refs :nodes])
             (keep (fn [{:keys [name]}]
                     (when-let [v (parse name)]
                       {:version v :url (str "https://github.com/" repo "/releases/tag/" name)}))))
        best (if (and latest-rel
                      (or (str/blank? (str current))
                          (not (neg? (ver/version-compare (:version latest-rel) current)))))
               latest-rel
               (or (last (sort-by :version ver/version-compare
                                  (cond-> (vec release-candidates) latest-rel (conj latest-rel))))
                   (last (sort-by :version ver/version-compare tag-candidates))))]
    (if best
      {:latest (if (ver/newer? (:version best) current) (:version best) current)
       :changelog (:url best)}
      {:latest nil :error (str "no matching release/tag for " repo
                               (when (seq prefix) (str " (prefix " prefix ")")))})))

(defn build-graphql-query
  "Build a GraphQL query for repos. By default fetches only releases (fast);
  pass {:tags? true} to fetch refs/tags/ only for repos without matching releases."
  ([repos] (build-graphql-query repos {:tags? false}))
  ([repos {:keys [tags?]}]
   (let [aliases (map-indexed (fn [idx r] [(str "r" idx) r]) repos)
         body (str/join "\n"
                        (for [[a repo] aliases
                              :let [[owner rname] (str/split repo #"/" 2)]]
                          (if tags?
                            (str "  " a ": repository(owner: " (pr-str owner) ", name: " (pr-str rname) ") {\n"
                                 "    refs(refPrefix: \"refs/tags/\", first: 30, orderBy: {field: TAG_COMMIT_DATE, direction: DESC}) {\n"
                                 "      nodes { name }\n"
                                 "    }\n"
                                 "  }")
                            (str "  " a ": repository(owner: " (pr-str owner) ", name: " (pr-str rname) ") {\n"
                                 "    latestRelease { tagName url isDraft isPrerelease }\n"
                                 "    releases(first: 10, orderBy: {field: CREATED_AT, direction: DESC}) {\n"
                                 "      nodes { tagName url isDraft isPrerelease }\n"
                                 "    }\n"
                                 "  }"))))]
     [(into {} aliases) (str "query {\n" body "\n}")])))

(defn parse-graphql-response
  "Return {:repos {repo data} :errors {repo msg}} from a GraphQL JSON map."
  [alias->repo resp]
  (let [data (:data resp)
        errs (reduce (fn [m err]
                       (if-let [a (first (:path err))]
                         (if-let [r (get alias->repo a)]
                           (assoc m r (:message err))
                           m)
                         m))
                     {}
                     (:errors resp))
        repos (into {}
                    (for [[a repo] alias->repo
                          :let [v (get data (keyword a))]
                          :when v]
                      [repo v]))]
    {:repos repos :errors errs}))

(def ^:private gh-token*
  (delay
    (or (not-empty (System/getenv "GH_TOKEN"))
        (not-empty (System/getenv "GITHUB_TOKEN"))
        (try
          (let [{:keys [exit out]} (p/shell {:continue true :out :string :err :string}
                                            "gh" "auth" "token")]
            (when (zero? exit) (not-empty (str/trim out))))
          (catch Exception _ nil)))))

(defn- graphql-post [q]
  (if-let [token @gh-token*]
    (try
      (let [resp (http/post "https://api.github.com/graphql"
                            {:headers {"Authorization" (str "bearer " token)
                                       "Accept" "application/vnd.github+json"
                                       "Content-Type" "application/json"
                                       "User-Agent" "guix-updates"}
                             :body (json/generate-string {:query q})
                             :timeout graphql-timeout-ms
                             :throw false})]
        (when (and (= 200 (:status resp)) (seq (:body resp)))
          (json/parse-string (:body resp) true)))
      (catch Exception _ nil))
    (let [res (p/shell {:continue true :out :string :err :string}
                       "gh" "api" "graphql" "-f" (str "query=" q))]
      (when (and (zero? (:exit res)) (seq (:out res)))
        (json/parse-string (:out res) true)))))

(defn- fetch-graphql-chunks [repos opts]
  (let [chunks (vec (partition-all graphql-chunk-size repos))
        results (map-bounded
                 graphql-concurrency
                 (fn [chunk]
                   (let [[alias->repo q] (build-graphql-query chunk opts)]
                     (if-let [parsed (graphql-post q)]
                       (parse-graphql-response alias->repo parsed)
                       {:fallback (set chunk)})))
                 chunks)]
    (reduce (fn [acc r]
              (-> acc
                  (update :repos merge (:repos r))
                  (update :errors merge (:errors r))
                  (update :fallback into (:fallback r))))
            {:repos {} :errors {} :fallback #{}}
            results)))

(defn- rest-github-release [{:keys [repo prefix current] :as item}]
  (try
    (let [r (p/shell {:continue true :out :string :err :string}
                     "gh" "api" (str "repos/" repo "/releases?per_page=10"))]
      (if (zero? (:exit r))
        (let [releases (json/parse-string (:out r) true)
              data {:releases {:nodes (for [rel releases]
                                        {:tagName (:tag_name rel)
                                         :url (:html_url rel)
                                         :isDraft (:draft rel)
                                         :isPrerelease (:prerelease rel)})}}
              picked (pick-github-release data item)]
          (if (:latest picked)
            (merge item picked)
            (let [tr (p/shell {:continue true :out :string :err :string}
                              "gh" "api" (str "repos/" repo "/tags?per_page=50"))]
              (if (zero? (:exit tr))
                (let [tags (json/parse-string (:out tr) true)]
                  (merge item (pick-github-release {:refs {:nodes (map #(select-keys % [:name]) tags)}} item)))
                (assoc item :error (last-line (:err tr)))))))
        (assoc item :error (last-line (:err r)))))
    (catch Exception e
      (assoc item :error (last-line (ex-message e))))))

(defn check-github-batch
  "Batch-check GitHub release items using two-pass parallel GraphQL:
  Pass 1 fetches only releases (fast); Pass 2 fetches refs/tags only for repos
  that yielded no matching release. Falls back to REST only if GraphQL fails."
  [items]
  (let [item-spec (fn [item]
                    {:repo (or (get-in item [:check :repo]) (:repo item))
                     :prefix (if (contains? (:check item) :prefix)
                               (get-in item [:check :prefix])
                               (:prefix item))
                     :current (:current item)})
        repos (vec (distinct (keep #(:repo (item-spec %)) items)))
        pass1 (fetch-graphql-chunks repos {:tags? false})
        needs-tags (->> items
                        (keep (fn [item]
                                (let [{:keys [repo] :as spec} (item-spec item)]
                                  (when-let [data (get-in pass1 [:repos repo])]
                                    (when (nil? (:latest (pick-github-release data spec)))
                                      repo)))))
                        distinct
                        vec)
        pass2 (if (seq needs-tags)
                (fetch-graphql-chunks needs-tags {:tags? true})
                {:repos {} :errors {} :fallback #{}})
        fetched {:repos (merge-with merge (:repos pass1) (:repos pass2))
                 :errors (merge (:errors pass1) (:errors pass2))
                 :fallback (into (:fallback pass1) (:fallback pass2))}
        fallback-items (filter #(contains? (:fallback fetched) (:repo (item-spec %))) items)
        fallback-by-key (into {}
                              (map (juxt (juxt :source :name) identity)
                                   (map-bounded max-rest-concurrency rest-github-release fallback-items)))]
    (mapv (fn [item]
            (let [{:keys [repo] :as spec} (item-spec item)]
              (cond
                (contains? (:fallback fetched) repo)
                (get fallback-by-key [(:source item) (:name item)])

                (contains? (:errors fetched) repo)
                (assoc item :error (get-in fetched [:errors repo]))

                (contains? (:repos fetched) repo)
                (merge item (pick-github-release (get-in fetched [:repos repo]) spec))

                :else
                (assoc item :error (str "GitHub repository not found: " repo)))))
          items)))

(defn head-commit [url ref]
  (let [out (sh "git" "ls-remote" url ref)]
    (when (seq out)
      (first (str/split out #"\s")))))

(defn check-git-head [{:keys [check url branch] :as item}]
  (try
    (let [u (or (:url check) url)
          b (or (:branch check) branch)
          ref (if b (str "refs/heads/" b) "HEAD")
          latest (head-commit u ref)]
      (if latest
        (assoc item :latest latest :compare u)
        (assoc item :error (str "no ref " ref " at " u))))
    (catch Exception e
      (assoc item :error (last-line (ex-message e))))))

(defn check-git-tree [home {:keys [repo path current] :as item}]
  (try
    (let [git-dir (checkout! home repo)
          tree-oid #(sh "git" "-C" git-dir "rev-parse" (str % ":" (or path "")))
          newest (sh "git" "-C" git-dir "log" "-1" "--format=%H" "origin/HEAD" "--" (or path "."))
          latest (if (= (tree-oid current) (tree-oid newest)) current newest)]
      (if path
        (assoc item :latest latest :changelog (str "https://github.com/" repo "/commits/" latest "/" path))
        (assoc item :latest latest :compare (str "https://github.com/" repo))))
    (catch Exception e
      (assoc item :error (last-line (ex-message e))))))

(defn github-repo-from-url [url]
  (when url
    (second (re-find #"github\.com[/:]([^/]+/[^/#?]+?)(?:\.git)?(?:/|#|\?|$)" (str url)))))

(defn check-npm [{:keys [check name current] :as item}]
  (try
    (let [pkg (or (:package check) name)
          encoded (str/replace (URLEncoder/encode pkg "UTF-8") "%40" "@")
          doc (http-json (str "https://registry.npmjs.org/" encoded))
          version (get-in doc [:dist-tags :latest])
          repo (github-repo-from-url (get-in doc [:repository :url]))]
      (if version
        (assoc item
               :latest (if (ver/newer? version current) version current)
               :changelog (if repo
                            (str "https://github.com/" repo "/releases")
                            (str "https://www.npmjs.com/package/" pkg)))
        (assoc item :error (str "npm registry returned no latest tag for " pkg))))
    (catch Exception e
      (assoc item :error (last-line (ex-message e))))))

(def ^:private antigravity-url-re
  #"^https://storage\.googleapis\.com/antigravity-public/antigravity-cli/([0-9.]+)-([0-9]+)/linux-arm/cli_linux_arm64\.tar\.gz$")

(defn parse-json-manifest [{:keys [format url]} body]
  (case format
    "antigravity"
    (let [{:keys [version sha512] dl-url :url} body
          [_ url-ver build] (some->> dl-url (re-find antigravity-url-re))]
      (when-not (and url-ver (= version url-ver) (re-matches #"[0-9a-f]{128}" (str sha512)))
        (throw (ex-info (str "unexpected antigravity manifest at " url) {:version version :url dl-url})))
      {:latest version
       :latest-build build
       :download-url dl-url
       :verify-algo :sha512
       :verify-digest sha512
       :changelog "https://antigravity.google/"})

    ;; pkgs.tailscale.com/stable lags GitHub releases (1.106.7 tagged, stable
    ;; still 1.106.6), and the recipe downloads from there.
    "tailscale"
    (let [{:keys [TarballsVersion Tarballs]} body]
      (when-not (and (re-matches #"[0-9]+(\.[0-9]+)+" (str TarballsVersion)) (:arm64 Tarballs))
        (throw (ex-info (str "unexpected tailscale manifest at " url) {:version TarballsVersion})))
      {:latest TarballsVersion
       :changelog "https://tailscale.com/changelog"})

    (throw (ex-info (str "unsupported json-manifest format: " format) {:format format}))))

(defn check-json-manifest [{:keys [check current build] :as item}]
  (try
    (let [info (parse-json-manifest check (http-json (:url check)))
          changed? (or (ver/newer? (:latest info) current)
                       (and (:latest-build info) (= (:latest info) current) (not= (:latest-build info) build)))]
      (merge item info {:latest (if changed? (:latest info) current)}))
    (catch Exception e
      (assoc item :error (last-line (ex-message e))))))

(defn- short-commit [c] (when c (subs c 0 (min 12 (count c)))))

(defn- tsv-rows [out]
  (for [line (remove str/blank? (str/split-lines out))]
    (str/split line #"\t" -1)))

(defn flatpak-installed
  "Installed apps; :build is the deployed commit (flatpak prints 12 hex chars)."
  []
  (let [{:keys [exit out]} (p/shell {:continue true :out :string :err :string}
                                    "flatpak" "list" "--app"
                                    "--columns=application,version,origin,ref,active,installation")]
    (if (zero? exit)
      (vec (for [[id version origin ref active installation] (tsv-rows out)]
             {:source "flatpak" :name id :current (or version "")
              :build (short-commit active) :origin origin :ref (str "app/" ref) :installation installation}))
      [])))

(defn flatpak-compare
  "Merge remote rows {ref {:commit c :version v}} into installed items. An app is
  outdated when the remote commit differs from the deployed one; flathub rarely
  publishes a version in its summary, so :latest falls back to the current one."
  [items remote]
  (mapv (fn [{:keys [name ref current build] :as item}]
          (if-let [{:keys [commit version]} (get remote ref)]
            (cond-> (assoc item
                           :latest (if (str/blank? version) current version)
                           :latest-build (short-commit commit))
              (not= (short-commit commit) build) (assoc :changelog (str "https://flathub.org/apps/" name)))
            (assoc item :error (str ref " not found on remote " (:origin item)))))
        items))

(defn flatpak-system-dir []
  (or (System/getenv "FLATPAK_SYSTEM_DIR") "/var/lib/flatpak"))

(defn flatpak-mirror-dir []
  (str (fs/xdg-cache-home) "/updates/flatpak-system"))

(defn- flatpak! [env & args]
  (let [{:keys [exit out err]} (apply p/shell {:continue true :out :string :err :string :extra-env env}
                                      "flatpak" args)]
    (when-not (zero? exit)
      (throw (ex-info (or (last-line err) (str "flatpak " (first args) " failed")) {})))
    out))

(defn ensure-flatpak-mirror!
  "Guix's flatpak has no system helper, so a user cannot refresh the summary
  cache under the root-owned system repo. Mirror the system remote (URL and
  trusted key) into a private user installation and query that instead."
  [remote]
  (let [env {"FLATPAK_USER_DIR" (flatpak-mirror-dir)}
        url (some (fn [[n u]] (when (= n remote) u))
                  (tsv-rows (flatpak! {} "remotes" "--system" "--columns=name,url")))
        key (str (flatpak-system-dir) "/repo/" remote ".trustedkeys.gpg")]
    (when-not url (throw (ex-info (str "no system remote " remote) {})))
    (when-not (fs/readable? key) (throw (ex-info (str "no readable trusted key " key) {})))
    (flatpak! env "remote-add" "--user" "--if-not-exists" (str "--gpg-import=" key) remote url)
    (flatpak! env "remote-modify" "--user" (str "--url=" url) (str "--gpg-import=" key) remote)
    env))

(defn flatpak-remote-refs [installation remote]
  (let [env (case installation
              "system" (ensure-flatpak-mirror! remote)
              "user" {}
              (throw (ex-info (str "unsupported flatpak installation " installation) {})))]
    (into {}
          (for [[ref commit version] (tsv-rows (flatpak! env "remote-ls" "--user" remote "--app"
                                                         "--columns=ref,commit,version"))]
            [ref {:commit commit :version version}]))))

(defn check-flatpak [items]
  (vec (mapcat (fn [[[installation remote] group]]
                 (try
                   (flatpak-compare group (flatpak-remote-refs installation remote))
                   (catch Exception e
                     (mapv #(assoc % :error (last-line (ex-message e))) group))))
               (group-by (juxt :installation :origin) items))))

(defn folder-hash [dir]
  (let [files (->> (file-seq (fs/file dir))
                   (filter #(.isFile %))
                   (map #(str (fs/relativize dir %)))
                   (remove #(re-find #"(^|/)(\.git|node_modules)/" %))
                   (sort-by (juxt str/lower-case identity)))
        digest (MessageDigest/getInstance "SHA-256")]
    (doseq [file files]
      (.update digest (.getBytes file "UTF-8"))
      (.update digest (fs/read-all-bytes (fs/path dir file))))
    (apply str (map #(format "%02x" %) (.digest digest)))))

(defn check-skill [home {:keys [repo path] :as item}]
  (let [tmp (fs/create-temp-dir {:prefix "updates-skill-"})
        tar-path (str tmp "/archive.tar")]
    (try
      (let [git-dir (checkout! home repo)
            target (if (str/blank? path) "." path)]
        (sh "git" "-C" git-dir "archive" "--format=tar" "-o" tar-path "origin/HEAD" target)
        (sh "tar" "-xf" tar-path "-C" (str tmp))
        (let [dir (if (str/blank? path) (str tmp) (str (fs/path tmp path)))]
          (assoc item
                 :latest (folder-hash dir)
                 :changelog (str "https://github.com/" repo "/commits/HEAD"
                                 (when (seq path) (str "/" path))))))
      (catch Exception e
        (assoc item :error (last-line (ex-message e))))
      (finally (fs/delete-tree tmp)))))

(def guix-versions-script
  "(use-modules (gnu packages) (guix packages) (ice-9 match) (ice-9 rdelim))
(call-with-input-file (cadr (command-line))
  (lambda (port)
    (let loop ()
      (match (read-line port)
        ((? eof-object?) #t)
        (name
         (match (find-packages-by-name name)
           ((package . _)
            (format #t \"~a\\t~a\\t~a~%\" name (package-version package)
                    (or (package-home-page package) \"\")))
           (() #t))
         (loop))))))")

(def guix-introspect-script
  "(use-modules (gnu packages) (guix packages) (guix diagnostics) (guix git-download) (ice-9 match)
             (ice-9 rdelim) (ice-9 regex) (srfi srfi-1) (srfi srfi-26))
(define (github-repo package)
  (let* ((source (package-source package))
         (uris (if (origin? source)
                   (match (origin-uri source)
                     ((? string? uri) (list uri))
                     ((? git-reference? ref) (list (git-reference-url ref)))
                     ((? list? uris) (filter string? uris))
                     (_ '()))
                   '()))
         (found (any (cut string-match \"github\\\\.com/([^/]+/[^/#?]+)\" <>)
                     (append uris (list (or (package-home-page package) \"\"))))))
    (and found
         (let ((m (match:substring found 1)))
           (if (string-suffix? \".git\" m) (string-drop-right m 4) m)))))
(define (module-map-find package module)
  (false-if-exception
   (any (match-lambda ((name . var) (and (eq? (variable-ref var) package) name)))
        (module-map cons (resolve-interface module)))))
(call-with-input-file (cadr (command-line))
  (lambda (port)
    (let loop ()
      (match (read-line port)
        ((? eof-object?) #t)
        (name
         (match (find-packages-by-name name)
           ((package . _)
            (let* ((loc (package-location package))
                   (file (and loc (location-file loc)))
                   (custom? (and file (string-prefix? \"engstrand/\" file)))
                   (repo (and (not custom?) (github-repo package)))
                   (module (and file (string-suffix? \".scm\" file)
                                (map string->symbol (string-split (string-drop-right file 4) #\\/))))
                   (variable (or (and module (module-map-find package module)) '?)))
              (format #t \"~a\\t~a\\t~a\\t~a\\t~s\\t~a~%\"
                      name (package-version package) (if custom? \"1\" \"0\")
                      (or repo \"\") (or module '()) variable)))
           (() #t))
         (loop))))))")

(defn installed-guix-packages [guix home]
  (let [profiles [(str home "/.guix-home/profile") "/run/current-system/profile"]]
    (->> profiles
         (filter fs/exists?)
         (mapcat (fn [prof]
                   (let [{:keys [exit out]} (p/shell {:continue true :out :string :err :string}
                                                     guix "package" "-p" prof "-I")]
                     (when (zero? exit)
                       (for [line (remove str/blank? (str/split-lines out))
                             :let [[n v] (map str/trim (str/split line #"\t"))]]
                         {:name n :current v})))))
         (group-by :name)
         vals
         (map first)
         (sort-by :name)
         vec)))

(defn introspect-guix-packages
  "Query Guile once for installed packages' version, custom-ness, GitHub repo, module, and var."
  [guix repo names]
  (if (empty? names)
    {}
    (let [dir (fs/create-temp-dir {:prefix "updates-introspect-"})
          script (str (fs/path dir "introspect.scm"))
          names-file (str (fs/path dir "names"))]
      (try
        (spit script guix-introspect-script)
        (spit names-file (str/join "\n" names))
        (let [out (sh {:dir repo :err :string} guix "repl" "-L" "modules" "--" script names-file)]
          (into {}
                (for [line (remove str/blank? (str/split-lines out))
                      :let [[n v custom? gh mod var-name] (str/split line #"\t")]]
                  [n {:version v
                      :custom? (= custom? "1")
                      :repo (when (seq gh) gh)
                      :module (when (and (seq mod) (not= mod "()")) mod)
                      :var var-name}])))
        (finally (fs/delete-tree dir))))))

(defn build-failure-summary [message]
  (let [log (second (re-find #"View build log at '([^']+)'" (str message)))
        lines (when log (try (str/split-lines (sh "zcat" log)) (catch Exception _ nil)))
        module (last (keep #(second (re-find #"^In ((?!ice-9/|unknown file|guix/|gnu/packages\.scm|srfi/)\S+):$" (str/trim %)))
                           lines))
        exception (last (filter #(str/starts-with? % "(exception ") lines))]
    (str/join "; " (remove nil? [(last-line message)
                                 (some->> module (str "in "))
                                 exception
                                 (some->> log (str "build log: "))]))))

(defn check-channels
  "Check channel commits via git ls-remote. Reuses cached :impact/:prunable when
  a channel's latest commit has not changed; only evaluates package-level impact
  via guix time-machine when :impact? is true."
  [{:keys [guix repo home channels-file pins-data builder-flags warn! impact? cache-data guix-introspect]} items]
  (let [checked (mapv (fn [item]
                        (let [res (check-git-head item)
                              cached (get-in cache-data [:latest ["channel" (:name res)]])]
                          (if (and (:latest res)
                                   (= (:latest res) (:latest cached))
                                   (contains? cached :impact))
                            (assoc res :impact (:impact cached) :prunable (:prunable cached))
                            res)))
                      items)
        needs-eval? (some #(and (:latest %)
                                (not= (:current %) (:latest %))
                                (not (contains? % :impact)))
                          checked)]
    (if-not (and impact? needs-eval?)
      checked
      (let [installed (or (:installed guix-introspect) (installed-guix-packages guix home))
            pin-names (into (set (map :name (:packages pins-data)))
                            (map :name (:overrides pins-data)))
            info (or (:info guix-introspect) (introspect-guix-packages guix repo (map :name installed)))
            upstream-pkgs (remove #(or (pin-names (:name %)) (get-in info [(:name %) :custom?])) installed)
            override-names (map :name (:overrides pins-data))
            all-names (distinct (concat (map :name upstream-pkgs) override-names))
            dir (fs/create-temp-dir {:prefix "updates-channel-"})
            script (str (fs/path dir "versions.scm"))
            names-file (str (fs/path dir "names"))
            bumped-file (str (fs/path dir "channels.scm"))
            versions (fn [& cmd]
                       (let [out (apply sh {:err :string} cmd)]
                         (into {}
                               (for [line (remove str/blank? (str/split-lines out))
                                     :let [[n v hp] (str/split line #"\t")]]
                                 [n {:version v :home-page hp}]))))]
        (try
          (spit script guix-versions-script)
          (spit names-file (str/join "\n" all-names))
          (spit bumped-file (pins/bump-channels (slurp channels-file) checked))
          (when warn!
            (warn! "channel: evaluating bumped channels for package impact (first run per bump takes minutes)..."))
          (let [now-vers (if (:info guix-introspect)
                           (into {} (for [{:keys [name current]} upstream-pkgs
                                          :let [v (or (get-in info [name :version]) current)]
                                          :when v]
                                      [name {:version v}]))
                           (versions guix "repl" "--" script names-file))
                later-vers (try
                             (apply versions guix "time-machine" "-C" bumped-file
                                    (concat (builder-flags) ["--" "repl" "--" script names-file]))
                             (catch Exception e
                               {:__error (str "time-machine failed: " (build-failure-summary (ex-message e)))}))]
            (if (:__error later-vers)
              (mapv #(assoc % :error (:__error later-vers)) checked)
              (let [impact (into (sorted-map)
                                 (for [{:keys [name]} upstream-pkgs
                                       :let [b (:version (now-vers name))
                                             a (:version (later-vers name))]
                                       :when (and b (not= b a))]
                                   [name {:before b
                                          :after (or a "removed")
                                          :home-page (:home-page (later-vers name))}]))
                    prunable (vec (for [{:keys [name version]} (:overrides pins-data)
                                        :let [a (:version (later-vers name))]
                                        :when (and a (not (ver/newer? version a)))]
                                    {:name name :override version :guix a}))]
                (mapv #(assoc % :impact impact :prunable prunable) checked))))
          (catch Exception e
            (mapv #(assoc % :error (last-line (ex-message e))) checked))
          (finally (fs/delete-tree dir)))))))
