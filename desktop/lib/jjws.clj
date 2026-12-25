(ns jjws
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- env-map [env] (or env (into {} (System/getenv))))
(defn- env-get [env k] (get (env-map env) k))

(defn data-dirs [& [env]]
  (let [e (env-map env)]
    (distinct (remove nil? [(get e "XDG_DATA_HOME")
                            (some-> (get e "HOME") (str "/.local/share"))
                            (str (System/getProperty "user.home") "/.local/share")]))))

(defn varv-ws-dirs [& [env]]
  (vec (for [d (data-dirs env) app ["varv" "bbh"]] (str d "/" app "/super/workspaces"))))

(defn- pool-dirs
  "[dir why] of the workspaces varv reuses, so an idle one is still wanted."
  [env]
  (for [d (data-dirs env) app ["varv" "bbh"]
        [sub why] [["train" "varv's merge train"] ["bazel-runners" "a Bazel runner slot"]]]
    [(str d "/" app "/super/" sub) why]))

(defn jj! [env dir & args]
  (apply proc/sh {:dir (str dir) :env (env-map env) :continue true} "jj" "--no-pager" "--color=never" args))

(defn- under? [p dir] (and p (str/starts-with? (str p) (str dir "/"))))

(defn canon [p] (str (if (fs/exists? p) (fs/real-path p) (fs/absolutize p))))

(defn varv-live [& [env]]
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
                   :unfinished (set (keep #(when (and (not (:resolved-at %)) (#{:failed :cancelled} (:execution %))) (:id %)) threads))
                   :workers (into {} (keep #(when (:worker %) [(:id %) (:worker %)])) threads)})))
            (data-dirs e)))))

(defn main-checkout [dir & [env]]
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

;; agy (Antigravity) starts its own workspaces as <repo>/.jj-workspaces/agy-<slug>
;; (desktop/configs/antigravity/AGENTS.md). Its sessions cannot be told apart from
;; outside, so one counts as in use while its working copy moved recently.
(def agy-idle-days 7)

(defn agy-workspace? [{:keys [name path repo]}]
  (boolean (and (str/starts-with? (str name) "agy-") repo
                (under? (canon path) (str (canon repo) "/.jj-workspaces")))))

(defn- agy-active? [modified now]
  (and modified (.isAfter ^java.time.Instant modified (.minus ^java.time.Instant now (java.time.Duration/ofDays agy-idle-days)))))

;; varv runs a Worker's jj with JJ_OP_USERNAME=<thread>/<worker> (varv.super.workspace/op-user), so
;; the op log says whose a workspace outside varv's own folder is, such as a scratch copy in /tmp.
(def ^:private added-template
  "if(description.starts_with(\"add workspace '\"), user ++ \"\\t\" ++ description.first_line() ++ \"\\n\")")

(defn- makers
  "The thread whose Worker last added each workspace of REPO, by workspace name."
  [env repo]
  (into {} (keep (fn [line]
                   (when-let [[_ user name] (re-matches #"(.*?)\tadd workspace '(.*)'" line)]
                     [name (second (re-find #"^(T\d+)/W\d+@" user))])))
        ;; Newest first in the log, so the last addition of a reused name wins.
        (reverse (str/split-lines (:out (jj! env repo "--ignore-working-copy" "op" "log" "--no-graph" "-T" added-template))))))

(defn- cwds
  "[pid directory] of each process whose directory we may read."
  []
  (vec (for [d (fs/list-dir "/proc")
             :let [pid (parse-long (str (fs/file-name d)))
                   cwd (when pid (try (str (fs/read-link (fs/path d "cwd"))) (catch Exception _ nil)))]
             :when cwd]
         [pid cwd])))

(defn- busy [p cwds]
  (when-let [pid (some (fn [[pid cwd]] (when (or (= p cwd) (under? cwd p)) pid)) cwds)]
    (str "in use by " (try (str/trim (slurp (str "/proc/" pid "/comm"))) (catch Exception _ "a process")) " (pid " pid ")")))

(defn- keep-why [{:keys [name path modified] :as ws} main here live env now makers cwds]
  (let [p (canon path)
        base (str (fs/file-name p))
        varv-dir (some #(under? p (canon %)) (varv-ws-dirs env))
        thread (re-find #"^T\d+" base)
        worker (when live (get-in live [:workers thread]))
        pool (when (fs/directory? p) (some (fn [[d why]] (when (under? p (canon d)) why)) (pool-dirs env)))
        ;; Workers started before JJ_OP_USERNAME name theirs after the thread.
        maker (delay (when-not varv-dir
                       (or (@makers name) (some->> (re-find #"(?i)^t(\d+)-" name) second (str "T")))))
        maker-worker (delay (when live (get-in live [:workers @maker])))]
    (cond (= "default" name) ["default workspace" nil]
          (= p main) ["main checkout" nil]
          (= p here) ["the workspace you are in" nil]
          (and (agy-workspace? (assoc ws :repo main)) (agy-active? modified now))
          [(str "agy's, active " (subs (str modified) 0 10)) nil]
          pool [pool nil]
          (and (nil? live) (or varv-dir (re-find #"^T\d+-\d+" base))) ["varv super did not answer" nil]
          worker [(str "live Worker " worker) worker]
          (and varv-dir (fs/directory? p) (not ((:orphans live) p))) ["varv keeps it" nil]
          (and @maker (nil? live)) ["varv super did not answer" nil]
          @maker-worker [(str "live Worker " @maker-worker) @maker-worker]
          (and @maker ((:unfinished live) @maker)) ["varv keeps it" nil]
          :else (when-let [why (busy p @cwds)] [why nil]))))

(defn workspaces
  ([repos] (workspaces repos {}))
  ([repos {:keys [cwd env now]}]
   (let [e (env-map env)
         now (or now (java.time.Instant/now))
         live (varv-live e)
         cwds (delay (cwds))
         here (when cwd (some-> (jj! e cwd "--ignore-working-copy" "root") :out str/trim not-empty canon))]
     (vec (for [repo repos
                :let [makers (delay (makers e repo))
                      r (jj! e repo "--ignore-working-copy" "workspace" "list" "-T" ws-template)]
                :when (zero? (:exit r))
                line (str/split-lines (:out r))
                :when (not (str/blank? line))
                :let [[name path change empty secs desc] (str/split line #"\t" 6)]
                :when (not (or (= "default" name) (= (canon path) repo)))
                 :let [modified (java.time.Instant/ofEpochSecond (parse-long secs))
                       [why worker] (keep-why {:name name :path path :modified modified} repo here live e now makers cwds)]]
            (array-map :name name :worker worker :keep why :exists (fs/directory? path)
                       :empty (= "true" empty) :change change :desc (or desc "")
                       :modified modified :path path :repo repo))))))

(defn- wc-state [env path]
  (let [r (jj! env path "log" "--no-graph" "-r" "@" "-T" "empty ++ \"\\t\" ++ description")]
    (when (zero? (:exit r))
      (let [[e d] (str/split (:out r) #"\t" 2)]
        {:empty (= "true" e) :described (not (str/blank? d))}))))

(defn decide
  ([ws] (decide ws nil))
  ([{:keys [path keep exists] :as ws} env]
   (if keep
     {:keep keep}
     (let [p (canon path)
           st (when exists (wc-state env p))
           safe-dir (or (some #(under? p (canon %)) (varv-ws-dirs env)) (under? p (canon "/tmp")) (under? p "/tmp")
                        (agy-workspace? ws))
           clean (and st (or (:empty st) (:described st)))]
       (cond (not exists) {:act :forget :why "folder was gone"}
             (and safe-dir clean) {:act :delete}
             :else {:ask (cond (nil? st) "jj could not snapshot it"
                               (not clean) "unsaved, undescribed changes"
                               :else "outside varv's and agy's workspaces and /tmp")})))))

(defn settle [decision answer]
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

(defn named [repo name & [opts]]
  (or (some #(when (= name (:name %)) %) (workspaces [repo] (or opts {})))
      {:name name :repo repo :path "" :keep (str "not a removable workspace of " repo)}))
