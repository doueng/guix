(ns repos
  "The repos picker (T365): the guix checkout and the Zig projects and varv beside it,
  each with how clean its trunk is, and jjui in a Rex tab named after the
  repo. A status row is {:name :dir :off :conflicts :added :removed
  :workspaces :unpushed :clean}: changes off trunk (local main or master, else trunk(); empty, undescribed working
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

(def named
  "Projects shown though they have no build.zig: varv, the agent harness
  (T380)."
  #{"varv"})

(defn discover
  "GUIX and every jj repo under PROJECTS with a build.zig or in named, by
  name; by default ~/guix and ~/projects, from HOME so a test's HOME keeps
  it off the person's repos."
  ([] (let [home (or (not-empty (System/getenv "HOME")) (str (fs/home)))]
        (discover (str home "/guix") (str home "/projects"))))
  ([guix projects]
   (into (if (fs/exists? (fs/path guix ".jj")) [(repo guix)] [])
         (->> (when (fs/directory? projects) (fs/list-dir projects))
              (filter #(and (or (fs/exists? (fs/path % "build.zig")) (named (str (fs/file-name %))))
                            (fs/exists? (fs/path % ".jj"))))
              (map repo)
              (sort-by :name)))))

(defn discover-jj
  "GUIX and every jj repo under PROJECTS, Zig or not (jj-tidy, T387)."
  ([] (let [home (or (not-empty (System/getenv "HOME")) (str (fs/home)))]
        (discover-jj (str home "/guix") (str home "/projects"))))
  ([guix projects]
   (into (if (fs/exists? (fs/path guix ".jj")) [(repo guix)] [])
         (->> (when (fs/directory? projects) (fs/list-dir projects))
              (filter #(fs/directory? (fs/path % ".jj" "repo")))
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
   "-r" (str "(mutable() ~ ::(" trunks ")) | @" (when origin (str " | " unpushed-revset)))
   "-T" (str "separate(\" \","
             " if(current_working_copy, \"wc:\" ++ self.diff().stat().total_added() ++ \":\" ++ self.diff().stat().total_removed()),"
             " if(!self.contained_in(" (pr-str (str "::(" trunks ")")) ") && !(empty && description == \"\" && self.contained_in(\"working_copies()\")), \"off\"),"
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

(def ^:private columns
  "The count columns of a table, in order: header and cell of a row, the cell
  empty when there is nothing to count. :always columns stay when every row
  is empty there; the others show only when some row needs them."
  [{:head "off-trunk" :cell #(when (pos? (:off % 0)) (str (:off %))) :always true}
   {:head "conflicted" :cell #(when (pos? (:conflicts % 0)) (str (:conflicts %)))}
   {:head "@" :cell #(when (pos? (+ (:added % 0) (:removed % 0))) (str "+" (:added %) " -" (:removed %)))}
   {:head "extra ws" :cell #(when (pos? (:workspaces % 0)) (str (:workspaces %))) :always true}
   {:head "unpushed" :cell #(when (pos? (or (:unpushed %) 0)) (str (:unpushed %))) :always true}])

(defn- pad-left [s w] (str (apply str (repeat (- w (count s)) \space)) s))
(defn- pad-right [s w] (str s (apply str (repeat (- w (count s)) \space))))

(defn table
  "ROWS as aligned lines: {:header line :lines [line ...]}, a line per row in
  order. Each line holds the mark (✓ clean, ● dirty, ! unreadable), the name
  padded to the longest, a right-aligned cell per count column (blank when
  zero), and clean or the error last. The header names the columns over the
  same widths. Widths come from the content, and no line ends in spaces."
  [rows]
  (let [cols (filter #(or (:always %) (some (:cell %) rows)) columns)
        name-w (apply max 4 (map (comp count :name) rows))
        widths (for [c cols] (apply max (count (:head c)) (map (comp count str (:cell c)) rows)))
        render (fn [mark name cells status]
                 (str/trimr (str/join "  " (concat [(str mark " " (pad-right name name-w))]
                                                   (map pad-left cells widths)
                                                   [status]))))]
    {:header (render " " "" (map :head cols) "")
     :lines (vec (for [r rows]
                   (render (cond (:error r) "!" (:clean r) "✓" :else "●")
                           (:name r)
                           (for [c cols] (str ((:cell c) r)))
                           (cond (:error r) (str "error: " (first (str/split-lines (:error r))))
                                 (:clean r) "clean"
                                 :else ""))))}))

;; Rex

(defn viewed-session
  "The caller's session inside Rex, else the session a Rex app (brygga) shows, else
  the first session."
  []
  (or (rexctl/self-session)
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

(defn step
  "The dir after CURRENT among REPOS, DELTA places on and round the end; from a
  dir not among them, the first (forward) or the last."
  [repos current delta]
  (let [dirs (mapv :dir repos)
        i (.indexOf dirs current)]
    (when (seq dirs)
      (nth dirs (mod (if (neg? i) (if (pos? delta) 0 -1) (+ i delta)) (count dirs))))))

(defn jj-tab?
  "Whether a Rex window is the jj tab: labelled jj, with the shown repo after
  it, or jjui, the startup tab it takes over."
  [window]
  (boolean (re-find #"^jj(ui)?( |$)" (str (:label window)))))

(defn title
  "The jj tab's title for ROW: the repo and whether it is clean (✓), dirty (●)
  or unreadable (!). What is dirty stays in the picker's line, as a tab has
  room for a few words only."
  [row]
  (str "jj " (:name row) " " (cond (:error row) "!" (:clean row) "✓" :else "●")))

(defn tab-repo
  "The repo the jj tab's title names, among REPOS."
  [window repos]
  (when-let [[_ name] (re-find #"^jj (\S+)" (str (:label window)))]
    (some #(when (= name (:name %)) %) repos)))

(defn- block-ids [window] (for [l (:layers window) b (:blocks l)] (:block_id b)))

(defn jj-tab
  "SESSION's jj tab, as session inspect gives a window, and its position from 1."
  [session]
  (first (keep-indexed (fn [i w] (when (jj-tab? w) (assoc w :position (inc i))))
                       (:windows (rexctl/inspect-session session)))))

(defn new-tab!
  "A jj tab in SESSION running jjui in DIR, made active."
  [session dir]
  (api session "session.new_window"
       {:session_id session :window_label "jj"
        :layout {:block {:flavor "com.superlogical.terminal.shell" :label "jjui"
                         :options {:command ["jjui"] :cwd dir}}}})
  (jj-tab session))

(defn focus-tab! [session window]
  (api session "session.focus_window" {:session_id session :window_id (:window_id window)}))

(defn close-tab! [session window]
  (api session "session.close_window" {:session_id session :window_id (:window_id window)}))

(defn set-title! [session window row]
  (api session "session.set_window_label" {:session_id session :window_id (:window_id window) :label (title row)}))

(defn block-window
  "The window that holds BLOCK, with its :session (a pane knows only its
  block)."
  [block]
  (some (fn [{:keys [session_id]}]
          (some #(when (some #{block} (block-ids %)) (assoc % :session session_id))
                (:windows (rexctl/inspect-session session_id))))
        (rexctl/sessions)))

(defn tab-block [window] (first (block-ids window)))

(defn jjui? [block]
  (= "jjui" (:fg (rexctl/pane-facts {:pane block}))))
