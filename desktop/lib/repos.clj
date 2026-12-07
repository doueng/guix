(ns repos
  "The repos picker (T365): the guix checkout and the Zig projects beside it,
  each with how clean its trunk is, and jjui in a Rex tab named after the
  repo. A status row is {:name :dir :off :conflicts :added :removed
  :workspaces :unpushed :clean}: changes off trunk (empty, undescribed working
  copies aside), conflicted ones, @'s diff in lines, workspaces beyond
  default, and trunk changes origin lacks (nil without an origin remote)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rexctl]))

;; Repos

(defn repo [dir] {:name (str (fs/file-name dir)) :dir (str dir)})

(defn discover
  "GUIX and every jj repo under PROJECTS with a build.zig, by name; by
  default ~/guix and ~/projects, from HOME so a test's HOME keeps it off
  the person's repos."
  ([] (let [home (or (not-empty (System/getenv "HOME")) (str (fs/home)))]
        (discover (str home "/guix") (str home "/projects"))))
  ([guix projects]
   (into (if (fs/exists? (fs/path guix ".jj")) [(repo guix)] [])
         (->> (when (fs/directory? projects) (fs/list-dir projects))
              (filter #(and (fs/exists? (fs/path % "build.zig")) (fs/exists? (fs/path % ".jj"))))
              (map repo)
              (sort-by :name)))))

(defn origin?
  "Whether DIR's git store has a remote named origin, read from its git
  config rather than through jj, to save a process."
  [dir]
  (let [store (fs/path dir ".jj" "repo" "store")
        target (fs/path store "git_target")
        git (when (fs/exists? target) (fs/path store (str/trim (slurp (str target)))))
        config (some-> git (fs/path "config") str)]
    (boolean (and config (fs/exists? config) (str/includes? (slurp config) "[remote \"origin\"]")))))

;; Status

(def trunks "trunk() | bookmarks(exact:\"main\") | bookmarks(exact:\"master\")")
(def unpushed-revset (str "(::(" trunks ") ~ ::remote_bookmarks(remote=exact:\"origin\"))"))

(defn log-args
  "jj log printing one line of flags per change: wc:ADDED:REMOVED for @,
  off, conflict and, with ORIGIN, unpushed."
  [origin]
  ["log" "--no-graph" "--color=never"
   "-r" (str "(mutable() ~ ::trunk()) | @" (when origin (str " | " unpushed-revset)))
   "-T" (str "separate(\" \","
             " if(current_working_copy, \"wc:\" ++ self.diff().stat().total_added() ++ \":\" ++ self.diff().stat().total_removed()),"
             " if(!self.contained_in(\"::trunk()\") && !(empty && description == \"\" && self.contained_in(\"working_copies()\")), \"off\"),"
             " if(conflict, \"conflict\")"
             (when origin (str ", if(self.contained_in(" (pr-str unpushed-revset) "), \"unpushed\")"))
             ") ++ \"\\n\"")])

(defn row
  "The status row of REPO from FLAGS, jj log's output for log-args, and
  WORKSPACES, the names jj workspace list prints; ORIGIN says whether
  unpushed counts."
  [repo flags workspaces origin]
  (let [lines (map #(str/split % #" ") (remove str/blank? (str/split-lines flags)))
        has (fn [flag] (count (filter #(some #{flag} %) lines)))
        [_ a r] (some #(some (fn [w] (when (str/starts-with? w "wc:") (str/split w #":"))) %) lines)
        s (assoc repo
                 :off (has "off") :conflicts (has "conflict")
                 :added (or (some-> a parse-long) 0) :removed (or (some-> r parse-long) 0)
                 :workspaces (max 0 (dec (count (remove str/blank? (str/split-lines workspaces)))))
                 :unpushed (when origin (has "unpushed")))]
    (assoc s :clean (every? zero? (keep s [:off :conflicts :added :removed :workspaces :unpushed])))))

(defn- jj [dir & args]
  (let [{:keys [exit out err]} (apply p/sh {:dir dir :continue true} "jj" args)]
    (if (zero? exit) out (throw (ex-info (str/trim err) {:dir dir})))))

(defn status
  "REPO's status row; {:error msg} in it when jj fails. jj log snapshots,
  so the working copy is current; the workspace list need not."
  [{:keys [dir] :as repo}]
  (try
    (let [origin (origin? dir)
          flags (future (apply jj dir (log-args origin)))
          ws (jj dir "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\n\"")]
      (row repo @flags ws origin))
    (catch Exception e (assoc repo :error (ex-message e) :clean false))))

(defn statuses [repos] (vec (pmap status repos)))

(def ttl-ms 5000)

(defn cache-file []
  (str (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir")) "/repos-status.edn"))

(defn cached-statuses
  "statuses of REPOS, reused from the cache file when under TTL-MS old and
  for the same repos."
  [repos]
  (let [f (cache-file)
        c (try (edn/read-string (slurp f)) (catch Exception _ nil))
        now (System/currentTimeMillis)]
    (if (and c (< (- now (:at c 0)) ttl-ms) (= (map :dir repos) (map :dir (:rows c))))
      (:rows c)
      (let [rows (statuses repos)]
        (spit f (pr-str {:at now :rows rows}))
        rows))))

(defn summary
  "One line for row S: clean, or what is dirty."
  [{:keys [error off conflicts added removed workspaces unpushed clean]}]
  (cond
    error (str "error: " (first (str/split-lines error)))
    clean "clean"
    :else (str/join " · " (remove nil? [(when (pos? off) (str off " off-trunk"))
                                        (when (pos? conflicts) (str conflicts " conflicted"))
                                        (when (pos? (+ added removed)) (str "@ +" added " -" removed))
                                        (when (pos? workspaces) (str workspaces " extra ws"))
                                        (when (pos? (or unpushed 0)) (str unpushed " unpushed"))]))))

(defn line [s] (str (if (:clean s) "✓ " "● ") (:name s) "  " (summary s)))

;; Rex

(defn viewed-session
  "REX_SESSION inside Rex, else the session a Rex app (brygga) shows, else
  the first session."
  []
  (or (not-empty (System/getenv "REX_SESSION"))
      (let [ids (map :session_id (rexctl/sessions))]
        (or (some (fn [id]
                    (when (some #(and (= "app" (get-in % [:info :kind])) (= "connected" (:connection_state %)))
                                (:clients (rexctl/inspect-session id)))
                      id))
                  ids)
            (first ids)
            (throw (ex-info "no Rex session" {}))))))

(defn- api [session method params]
  (rexctl/rexj "api" "call" "-s" session method (json/generate-string params)))

(defn open!
  "Show jjui for REPO in SESSION's tab labelled with its name: the tab
  there is, else a new one. Returns {:tab :created}."
  [session {:keys [name dir]}]
  (if-let [w (some #(when (= name (:label %)) %) (:windows (rexctl/inspect-session session)))]
    (do (api session "session.focus_window" {:session_id session :window_id (:window_id w)})
        {:tab (:window_id w) :created false})
    (let [r (api session "session.new_window"
                 {:session_id session :window_label name
                  :layout {:block {:flavor "com.superlogical.terminal.shell" :label name
                                   :options {:command ["jjui"] :cwd dir}}}})]
      {:tab (:window_id r) :created true})))
