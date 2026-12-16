(ns jjws
  "jj workspace inspection and safe cleanup (T362, T380). Shared by
  desktop/configs/skal/init.clj (interactive jjws command + fzf picker) and
  desktop/lib/jj_tidy.clj (programmatic planning and safe removal)."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- env-map [env] (or env (into {} (System/getenv))))
(defn- env-get [env k] (get (env-map env) k))

(defn data-dirs
  "Where varv may keep its super dir: XDG_DATA_HOME, then ~/.local/share by HOME
  and by the account's home, as a sandbox can move both."
  [& [env]]
  (let [e (env-map env)]
    (distinct (remove nil? [(get e "XDG_DATA_HOME")
                            (some-> (get e "HOME") (str "/.local/share"))
                            (str (System/getProperty "user.home") "/.local/share")]))))

(defn varv-ws-dirs [& [env]]
  (vec (for [d (data-dirs env) app ["varv" "bbh"]] (str d "/" app "/super/workspaces"))))

(defn jj! "Runs jj in dir; {:exit :out :err}." [env dir & args]
  (apply proc/sh {:dir (str dir) :env (env-map env) :continue true} "jj" "--no-pager" "--color=never" args))

(defn- under? [p dir] (and p (str/starts-with? (str p) (str dir "/"))))

(defn canon [p] (str (if (fs/exists? p) (fs/real-path p) (fs/absolutize p))))

(defn varv-live
  "{:orphans #{dir} :workers {thread worker}} from varv super, nil when it does not answer."
  [& [env]]
  (let [e (env-map env)
        call (fn [data cmd]
               (try (let [sub-env (assoc (dissoc e "VARV_SUPER_TOKEN" "VARV_ROLE") "XDG_DATA_HOME" data)
                          r (proc/sh {:env sub-env :continue true} "varv" "super" cmd "{}")]
                      (when (zero? (:exit r)) (:ok (edn/read-string {:default (fn [_ v] v)} (:out r)))))
                    (catch Exception _ nil)))]
    (when (fs/which "varv")
      (some (fn [data]
              (when-let [orphans (when (some #(fs/exists? (str data "/" % "/super/port")) ["varv" "bbh"])
                                   (call data "sweep!"))]
                (when-let [threads (call data "threads")]
                  {:orphans (set (map (comp canon :workspace) orphans))
                   :workers (into {} (keep #(when (:worker %) [(:id %) (:worker %)])) threads)})))
            (data-dirs e)))))

(defn main-checkout
  "The main checkout of the repo that the jj workspace at dir belongs to, nil outside jj."
  [dir & [env]]
  (let [r (jj! env dir "--ignore-working-copy" "root")]
    (when (zero? (:exit r))
      (let [root (str/trim (:out r)) ptr (fs/path root ".jj" "repo")]
        (canon (if (fs/regular-file? ptr)
                 (fs/parent (fs/parent (fs/normalize (fs/path root ".jj" (str/trim (slurp (str ptr)))))))
                 root))))))

(defn all-repos [& [env]]
  (let [home (or (env-get env "HOME") (str (fs/home)))]
    (->> (concat (some->> (str home "/projects") (#(when (fs/directory? %) (fs/list-dir %))) (sort-by str))
                 [(str home "/guix")])
         (filter #(fs/directory? (fs/path % ".jj" "repo")))
         (map canon) distinct)))

(def ^:private ws-template
  (str "name ++ \"\\t\" ++ root ++ \"\\t\" ++ target.change_id().short(8) ++ \"\\t\" ++ target.empty()"
       " ++ \"\\t\" ++ target.committer().timestamp().format(\"%s\") ++ \"\\t\" ++ target.description().first_line() ++ \"\\n\""))

(defn- keep-why [{:keys [name path]} main here live env]
  (let [p (canon path)
        base (str (fs/file-name p))
        varv-dir (some #(under? p (canon %)) (varv-ws-dirs env))
        thread (re-find #"^T\d+" base)
        worker (when live (get-in live [:workers thread]))]
    ;; Default and main checkout are filtered from the listing; kept here as a safety net.
    (cond (= "default" name) ["default workspace" nil]
          (= p main) ["main checkout" nil]
          (= p here) ["the workspace you are in" nil]
          (and (nil? live) (or varv-dir (re-find #"^T\d+-\d+" base))) ["varv super did not answer" nil]
          worker [(str "live Worker " worker) worker]
          (and varv-dir (fs/directory? p) (not ((:orphans live) p))) ["varv keeps it" nil])))

(defn workspaces
  "The jj workspaces of REPOS (main checkouts) as rows, without each repo's
  default workspace or main checkout. OPTS may specify :cwd and :env."
  ([repos] (workspaces repos {}))
  ([repos {:keys [cwd env]}]
   (let [e (env-map env)
         live (varv-live e)
         here (when cwd (some-> (jj! e cwd "--ignore-working-copy" "root") :out str/trim not-empty canon))]
     (vec (for [repo repos
                :let [r (jj! e repo "--ignore-working-copy" "workspace" "list" "-T" ws-template)]
                :when (zero? (:exit r))
                line (str/split-lines (:out r))
                :when (not (str/blank? line))
                :let [[name path change empty secs desc] (str/split line #"\t" 6)]
                :when (not (or (= "default" name) (= (canon path) repo)))
                :let [[why worker] (keep-why {:name name :path path} repo here live e)]]
            (array-map :name name :worker worker :keep why :exists (fs/directory? path)
                       :empty (= "true" empty) :change change :desc (or desc "")
                       :modified (java.time.Instant/ofEpochSecond (parse-long secs))
                       :path path :repo repo))))))

(defn- wc-state
  "Snapshots the workspace at path and returns {:empty :described}, nil when jj cannot."
  [env path]
  (let [r (jj! env path "log" "--no-graph" "-r" "@" "-T" "empty ++ \"\\t\" ++ description")]
    (when (zero? (:exit r))
      (let [[e d] (str/split (:out r) #"\t" 2)]
        {:empty (= "true" e) :described (not (str/blank? d))}))))

(defn decide
  "What removing the workspace row may do, snapshotting its working copy first:
  {:keep why}, {:act :forget|:delete :why why} or {:ask why}."
  ([ws] (decide ws nil))
  ([{:keys [path keep exists]} env]
   (if keep
     {:keep keep}
     (let [p (canon path)
           st (when exists (wc-state env p))
           safe-dir (or (some #(under? p (canon %)) (varv-ws-dirs env)) (under? p (canon "/tmp")) (under? p "/tmp"))
           clean (and st (or (:empty st) (:described st)))]
       (cond (not exists) {:act :forget :why "folder was gone"}
             (and safe-dir clean) {:act :delete}
             :else {:ask (cond (nil? st) "jj could not snapshot it"
                               (not clean) "unsaved, undescribed changes"
                               :else "outside varv's workspaces and /tmp")})))))

(defn settle
  "decision with an {:ask} resolved by answer (:forget, :delete or nil/:skip)."
  [decision answer]
  (if-let [why (:ask decision)]
    (case answer
      :delete {:act :delete :why why}
      :forget {:act :forget :why "folder kept"}
      {:skip why})
    decision))

(defn apply-decision!
  ([ws decision] (apply-decision! ws decision nil))
  ([{:keys [name path repo]} {:keys [keep skip act why]} env]
   (let [row #(array-map :name name :removed %1 :why %2 :path path)]
     (cond keep (row :no keep)
           skip (row :no (str "skipped: " skip))
           :else (let [f (jj! env repo "--ignore-working-copy" "workspace" "forget" name)]
                   (cond (not (zero? (:exit f))) (row :no (str/trim (:err f)))
                         (= :delete act) (do (fs/delete-tree (canon path)) (row :forgot+deleted why))
                         :else (row :forgot why)))))))

(defn named
  "REPO's workspace row called NAME, or a {:keep} row when it is the default
  workspace, the main checkout or not a workspace."
  [repo name & [opts]]
  (or (some #(when (= name (:name %)) %) (workspaces [repo] (or opts {})))
      {:name name :repo repo :path "" :keep (str "not a removable workspace of " repo)}))
