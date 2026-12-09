;; skal config (T247): plain Clojure, loaded into the user namespace at start.
;; Functions from skal.api are referred: defalias, defcmd, set-prompt!, sh,
;; lines, run, getenv, setenv!, ls, ps, df, which, open, from, to, parse, http-get.

;; Your fish aliases (desktop/configs/fish/conf.d/aliases.fish), as in skal's
;; config/init.clj (T276): each runs skal's data commands so it returns data,
;; as ls does: ls -l adds :user :group, which and find are skal's too. ^ls,
;; ^which, ^tree and ^date are the programs.
(defalias "ll" "ls -l")
(defalias "l" "ls -l")
(defalias "la" "ls -a")
(defalias "lla" "ls -la")
(defalias "sl" "ls")
(defalias "dc" "cd")
;; vi, its typo iv and vim open Tern, the editor since vim left (T294, T304).
(defalias "vi" "tern")
(defalias "iv" "tern")
(defalias "vim" "tern")
(defalias "wa" "which -a")
;; tree: every file below as a map with :path, node_modules and hidden ones left out.
(defalias "tree" "find -exclude node_modules -exclude '.*'")
(defalias "cdd" "cd ~/Downloads")

;; week: the ISO week number, a number.
(defn iso-week
  "The ISO 8601 week of date (a java.time.LocalDate), by hand: bb has no IsoFields."
  [^java.time.LocalDate d]
  (let [weeks (fn [y] (let [jan1 (.getValue (.getDayOfWeek (java.time.LocalDate/of (int y) 1 1)))]
                        (if (or (= 4 jan1) (and (= 3 jan1) (.isLeapYear (java.time.LocalDate/of (int y) 1 1)))) 53 52)))
        y (.getYear d)
        w (quot (+ (- (.getDayOfYear d) (.getValue (.getDayOfWeek d))) 10) 7)]
    (cond (< w 1) (weeks (dec y))
          (> w (weeks y)) 1
          :else w)))
(defcmd "week" (fn [& _] (iso-week (java.time.LocalDate/now))))

;; exe: chmod 755, then the files as ls shows them.
(defcmd "exe" (fn [& files]
                (doseq [f files]
                  (java.nio.file.Files/setPosixFilePermissions
                   (.resolve (java.nio.file.Paths/get (cwd) (into-array String [])) ^String f)
                   (java.nio.file.attribute.PosixFilePermissions/fromString "rwxr-xr-x")))
                (apply ls files)))

;; gg: cd to the root of the git work tree.
(defcmd "gg" (fn [& _] (run (str "cd " (clojure.string/trim (sh "git rev-parse --show-toplevel")))) nil))

;; battery: the charge and whether it charges, as "25% charging".
(defcmd "battery" (fn [& _] (when-let [dir (->> (seq (.listFiles (java.io.File. "/sys/class/power_supply")))
                                                (filter #(.canRead (java.io.File. % "capacity")))
                                                first)]
                               (let [field #(clojure.string/trim (slurp (java.io.File. dir %)))]
                                 (str (field "capacity") "% " (clojure.string/lower-case (field "status")))))))

;; ---------------------------------------------------------------------------
;; The rest of your fish config (T285): desktop/configs/fish/functions and
;; conf.d/aliases.fish. .. and ..., prevd/nextd (Ctrl+O, Tab), !! and !$,
;; Ctrl+L, z and the prompt are skal's own; Ctrl+F is in keymap.edn.

(require '[babashka.fs :as fs] '[babashka.process :as proc] '[clojure.string :as str])

(defn shq
  "words as one command line, each single-quoted, for run and sh."
  [words]
  (str/join " " (for [w words] (str "'" (str/replace (str w) "'" "'\\''") "'"))))

(defn cd! "cd to dir as typing cd would (folder history, zoxide); nil." [dir]
  (run (str "cd " (shq [dir]))) nil)

(defn clip "The clipboard as a string." []
  (let [r (proc/sh {:env (getenv)} "wl-paste" "--no-newline")]
    (if (zero? (:exit r)) (:out r) (throw (ex-info (str "wl-paste: " (str/trim (:err r))) {:exit 1})))))

(defn copy! "Puts s on the clipboard; returns s." [s]
  (when-not (zero? (:exit (proc/shell {:env (getenv) :in s :continue true} "wl-copy")))
    (throw (ex-info "wl-copy: could not copy" {:exit 1})))
  s)

;; zi: pick a folder from zoxide's list in fzf and cd there; words narrow it.
;; zoxide's own preview runs command -p ls, which Guix's default PATH lacks, so
;; zi passes zoxide's fzf options with a plain ls.
(def zi-fzf-opts
  (str "--exact --no-sort --bind=ctrl-z:ignore,btab:up,tab:down --cycle --keep-right"
       " --border=sharp --height=45% --info=inline --layout=reverse --tabstop=1 --exit-0"
       " --preview='ls -Cp --color=always --group-directories-first {2..}'"
       " --preview-window=down,30%,sharp"))

(defcmd "zi" (fn [& words]
               (let [r (apply proc/sh {:dir (cwd) :env (merge {"_ZO_FZF_OPTS" zi-fzf-opts} (getenv))
                                       :in :inherit :err :inherit}
                                "zoxide" "query" "-i" "--exclude" (cwd) "--" words)
                     dir (str/trim (:out r))]
                 (when (and (zero? (:exit r)) (seq dir)) (cd! dir)))))

;; mk DIR: make it (and its parents), then cd into it.
(defcmd "mk" (fn [dir] (fs/create-dirs (fs/path (cwd) dir)) (cd! (str (fs/path (cwd) dir)))))

;; paste: the clipboard, a string.
(defcmd "paste" (fn [& _] (clip)))

;; pj [JQ-FILTER]: the clipboard's JSON as data, through jq's filter when given;
;; the raw text when it is not JSON.
(defcmd "pj" (fn [& [filt]]
               (let [text (clip)]
                 (try (if filt
                        (let [vs (mapv #(from :json %) (str/split-lines (:out (proc/sh {:env (getenv) :in text} "jq" "-c" filt))))]
                          (if (= 1 (count vs)) (first vs) vs))
                        (from :json text))
                      (catch Exception _ text)))))

;; coln N: the Nth whitespace-separated column of each input line, 1-based.
(defcmd "coln" (fn [n & [in]]
                 (let [n (parse-long n)
                       ls (if (string? in) (str/split-lines in) (map str in))]
                   (vec (for [l ls] (get (str/split (str/trim l) #"\s+") (dec n)))))))

;; uuid: a random lowercase UUID, a string.
(defcmd "uuid" (fn [& _] (str (java.util.UUID/randomUUID))))

;; copy_full_current_path: the current folder, fully resolved, copied and returned.
(defcmd "copy_full_current_path" (fn [& _] (copy! (str (fs/real-path (cwd))))))

;; copy_full_path: the first path in the clipboard (quotes, bullets and odd
;; spaces stripped, with any quotes around it; ~ and repo-name/... understood)
;; fully resolved, copied back.
(defn clip-path
  "The first line of text that looks like a path, resolved against dir; nil when none."
  [text dir]
  (let [trim #(str/replace % #"^[\s\u00A0\u2007\u202F]+|[\s\u00A0\u2007\u202F]+$" "")
        unquote #(if (and (> (count %) 1) (#{[\' \'] [\" \"]} [(first %) (last %)])) (subs % 1 (dec (count %))) %)
        cand (some (fn [l] (let [l (-> l trim unquote (str/replace #"^[^~/\p{Alnum}_.-]+" "") (str/replace #"[\"'`,;]+$" "") trim)]
                             (when (re-find #"^(~|/|\./|\.\./|\S+/)" l) l)))
                   (str/split-lines (str/replace text "\r" "")))
        root (when cand (let [r (proc/sh {:dir dir :env (getenv)} "git" "rev-parse" "--show-toplevel")]
                          (when (zero? (:exit r)) (str/trim (:out r)))))
        base (some-> root fs/file-name str)
        p (cond (nil? cand) nil
                (= "~" cand) (fs/home)
                (str/starts-with? cand "~/") (fs/path (fs/home) (subs cand 2))
                (str/starts-with? cand "/") cand
                (and base (= cand base)) root
                (and base (str/starts-with? cand (str base "/"))) (fs/path root (subs cand (inc (count base))))
                :else (fs/path dir cand))]
    (when p (str (fs/canonicalize p)))))

(defcmd "copy_full_path" (fn [& _]
                           (if-let [p (clip-path (clip) (cwd))]
                             (copy! p)
                             (throw (ex-info "copy_full_path: clipboard does not contain a path" {:exit 1})))))

;; nvim_resume: Neovim, resuming the project's last session. A defcmd, since
;; skal drops an alias's own VAR=value prefix.
(defcmd "nvim_resume" (fn [& args] (run (str "NVIM_RESTORE_LAST_SESSION=1 nvim " (shq args))) nil))

;; ssh: in a Rex pane, through rex-ssh, so a Rex restart brings it back (T234).
(defalias "ssh" (if (and (getenv "OSC7577_TOKEN") (fs/which "rex-ssh")) "rex-ssh" "^ssh"))

(defalias "bluetooth_airpods" "connect-airpods")

;; logout: quit segel over its IPC socket, which ends the session and returns to the greeter.
;; chrome-guard: ok, ending the person's own session is the point, and only they run it.
(defcmd "logout" (fn [& _] (proc/shell {:env (getenv)} "segel" "ctl" "(segel.core/quit!)") nil))

;; ---------------------------------------------------------------------------
;; jj workspaces (T362). Workers and cleanups leave them behind.
;;   jjws [-a]     this repo's workspaces as data; -a every repo under
;;                 ~/projects plus ~/guix.
;;   jjws rm [-a]  pick in fzf (Tab marks several, the preview is its log and
;;                 diff stat), then jj workspace forget each and delete its
;;                 folder; returns what it removed.
;;   jjws plan NAME       what jjws rm NAME would do, as one tab-separated line:
;;                        keep, delete, forget or ask, then why (T380, for jjui's X).
;;   jjws rm NAME [delete|forget|safe]  removes NAME, the answer settling an
;;                        ask (safe skips it; fzf asks without one); prints
;;                        removed, then why.
;; The default workspace, the main checkout and the workspace you are in are
;; never removed. :keep says why a row is never removed: a running varv Worker owns
;; it (from varv super's threads and its dry-run sweep!; when varv super does
;; not answer, every varv workspace is kept). A folder goes without asking only under a varv workspaces dir or /tmp
;; and when its working copy is empty or described; otherwise fzf asks.
;; jjws reads without snapshotting, so :empty is as of each workspace's last
;; jj command; jjws rm snapshots a workspace before it decides.

(require '[clojure.edn :as edn])

(defn- data-dirs
  "Where varv may keep its super dir: XDG_DATA_HOME, then ~/.local/share by HOME
  and by the account's home, as a sandbox can move both."
  []
  (distinct (remove nil? [(getenv "XDG_DATA_HOME")
                          (some-> (getenv "HOME") (str "/.local/share"))
                          (str (System/getProperty "user.home") "/.local/share")])))

(defn- varv-ws-dirs []
  (vec (for [d (data-dirs) app ["bbh" "varv"]] (str d "/" app "/super/workspaces"))))

(defn- jj! "Runs jj in dir; {:exit :out :err}." [dir & args]
  (apply proc/sh {:dir (str dir) :env (getenv)} "jj" "--no-pager" "--color=never" args))

(defn- under? [p dir] (and p (str/starts-with? (str p) (str dir "/"))))

(defn- canon [p] (str (if (fs/exists? p) (fs/real-path p) (fs/absolutize p))))

(defn varv-live
  "{:orphans #{dir} :workers {thread worker}} from varv super, nil when it does not answer."
  []
  (let [call (fn [data cmd]
               (try (let [env (assoc (dissoc (getenv) "VARV_SUPER_TOKEN" "VARV_ROLE") "XDG_DATA_HOME" data)
                          r (proc/sh {:env env} "varv" "super" cmd "{}")]
                      (when (zero? (:exit r)) (:ok (edn/read-string {:default (fn [_ v] v)} (:out r)))))
                    (catch Exception _ nil)))]
    (when (fs/which "varv")
      (some (fn [data]
              (when-let [orphans (when (some #(fs/exists? (str data "/" % "/super/port")) ["bbh" "varv"])
                                   (call data "sweep!"))]
                (when-let [threads (call data "threads")]
                  {:orphans (set (map (comp canon :workspace) orphans))
                   :workers (into {} (keep #(when (:worker %) [(:id %) (:worker %)])) threads)})))
            (data-dirs)))))

(defn- main-checkout
  "The main checkout of the repo that the jj workspace at dir belongs to, nil outside jj."
  [dir]
  (let [r (jj! dir "--ignore-working-copy" "root")]
    (when (zero? (:exit r))
      (let [root (str/trim (:out r)) ptr (fs/path root ".jj" "repo")]
        (canon (if (fs/regular-file? ptr)
                 (fs/parent (fs/parent (fs/normalize (fs/path root ".jj" (str/trim (slurp (str ptr)))))))
                 root))))))

(defn- all-repos []
  (->> (concat (some->> (str (fs/home) "/projects") fs/list-dir (sort-by str)) [(str (fs/home) "/guix")])
       (filter #(fs/directory? (fs/path % ".jj" "repo")))
       (map canon) distinct))

(def ^:private ws-template
  (str "name ++ \"\\t\" ++ root ++ \"\\t\" ++ target.change_id().short(8) ++ \"\\t\" ++ target.empty()"
       " ++ \"\\t\" ++ target.committer().timestamp().format(\"%s\") ++ \"\\t\" ++ target.description().first_line() ++ \"\\n\""))

(defn- keep-why [{:keys [name path]} main here live]
  (let [p (canon path)
        base (str (fs/file-name p))
        varv-dir (some #(under? p (canon %)) (varv-ws-dirs))
        thread (re-find #"^T\d+" base)
        worker (when live (get-in live [:workers thread]))]
    ;; Default and main checkout are filtered from the listing; kept here as a safety net.
    (cond (= "default" name) ["default workspace" nil]
          (= p main) ["main checkout" nil]
          (= p here) ["the workspace you are in" nil]
          (and (nil? live) (or varv-dir (re-find #"^T\d+-\d+" base))) ["varv super did not answer" nil]
          worker [(str "live Worker " worker) worker]
          (and varv-dir (fs/directory? p) (not ((:orphans live) p))) ["varv keeps it" nil])))

(defn jj-workspaces
  "The jj workspaces of repos (main checkouts) as rows, without each repo's
  default workspace or main checkout."
  [repos]
  (let [live (varv-live)
        here (some-> (jj! (cwd) "--ignore-working-copy" "root") :out str/trim not-empty canon)]
    (vec (for [repo repos
               :let [r (jj! repo "--ignore-working-copy" "workspace" "list" "-T" ws-template)]
               :when (zero? (:exit r))
               line (str/split-lines (:out r))
               :let [[name path change empty secs desc] (str/split line #"\t" 6)]
               :when (not (or (= "default" name) (= (canon path) repo)))
               :let [[why worker] (keep-why {:name name :path path} repo here live)]]
           (array-map :name name :worker worker :keep why :exists (fs/directory? path)
                      :empty (= "true" empty) :change change :desc (or desc "")
                      :modified (java.time.Instant/ofEpochSecond (parse-long secs))
                      :path path :repo repo)))))

(defn- jjws-repos [all?]
  (if all?
    (all-repos)
    (or (some-> (main-checkout (cwd)) vector)
        (throw (ex-info "jjws: not in a jj repo (-a for all of ~/projects and ~/guix)" {:exit 1})))))

(defn- fzf!
  "Lines picked in fzf from lines with opts, [] when cancelled."
  [lines & opts]
  (let [r (apply proc/sh {:in (str/join "\n" lines) :err :inherit :dir (cwd)
                          :env (assoc (getenv) "SHELL" (str (or (fs/which "bash") "/bin/sh")))}
                 "fzf" opts)]
    (if (zero? (:exit r)) (remove str/blank? (str/split-lines (:out r))) [])))

(defn- ask! [header choices]
  (first (fzf! choices "--height=~10" "--layout=reverse" "--border=sharp" "--no-sort"
               (str "--header=" header) "--prompt=? ")))

(defn- wc-state
  "Snapshots the workspace at path and returns {:empty :described}, nil when jj cannot."
  [path]
  (let [r (jj! path "log" "--no-graph" "-r" "@" "-T" "empty ++ \"\\t\" ++ description")]
    (when (zero? (:exit r))
      (let [[e d] (str/split (:out r) #"\t" 2)]
        {:empty (= "true" e) :described (not (str/blank? d))}))))

(defn- decide
  "What removing the workspace row may do, snapshotting its working copy first:
  {:keep why}, {:act :forget|:delete :why why} or {:ask why}."
  [{:keys [path keep exists]}]
  (if keep
    {:keep keep}
    (let [p (canon path)
          st (when exists (wc-state p))
          safe-dir (or (some #(under? p (canon %)) (varv-ws-dirs)) (under? p (canon "/tmp")) (under? p "/tmp"))
          clean (and st (or (:empty st) (:described st)))]
      (cond (not exists) {:act :forget :why "folder was gone"}
            (and safe-dir clean) {:act :delete}
            :else {:ask (cond (nil? st) "jj could not snapshot it"
                              (not clean) "unsaved, undescribed changes"
                              :else "outside varv's workspaces and /tmp")}))))

(def ^:private answers
  "The answers to an {:ask} decision, in the order they are offered."
  [["skip" nil] ["forget, keep the folder" :forget] ["forget and delete the folder" :delete]])

(defn- settle
  "decision with an {:ask} resolved by answer (:forget, :delete or nil to skip)."
  [decision answer]
  (if-let [why (:ask decision)]
    (case answer
      :delete {:act :delete :why why}
      :forget {:act :forget :why "folder kept"}
      {:skip why})
    decision))

(defn- apply-decision! [{:keys [name path repo]} {:keys [keep skip act why]}]
  (let [row #(array-map :name name :removed %1 :why %2 :path path)]
    (cond keep (row :no keep)
          skip (row :no (str "skipped: " skip))
          :else (let [f (jj! repo "--ignore-working-copy" "workspace" "forget" name)]
                  (cond (not (zero? (:exit f))) (row :no (str/trim (:err f)))
                        (= :delete act) (do (fs/delete-tree (canon path)) (row :forgot+deleted why))
                        :else (row :forgot why))))))

(defn- remove-ws!
  "Removes the workspace row. An {:ask} decision takes answer (:forget or
  :delete), else asks in fzf."
  ([ws] (remove-ws! ws nil))
  ([{:keys [name path] :as ws} answer]
   (let [d (decide ws)
         ask #(get (into {} answers) (ask! (str name " (" path "): " %) (map first answers)))]
     (apply-decision! ws (settle d (when-let [why (:ask d)] (or answer (ask why))))))))

(defn- jjws-named
  "This repo's workspace row called name, or a {:keep} row when it is the
  default workspace, the main checkout or not a workspace."
  [name]
  (let [repo (first (jjws-repos false))]
    (or (some #(when (= name (:name %)) %) (jj-workspaces [repo]))
        {:name name :repo repo :path "" :keep (str "not a removable workspace of " repo)})))

(defn- tsv [& cols] (str/join "\t" (map #(if (keyword? %) (clojure.core/name %) (str %)) cols)))

(defn- jjws-pick [rows]
  (let [cols (for [{:keys [name worker keep exists empty change desc modified path repo]} rows]
               [(if keep "🔒" "  ") (str (fs/file-name repo)) name (or worker keep "")
                (cond (not exists) "missing" empty "empty" :else "changed") change
                (str (.toLocalDate (java.time.LocalDateTime/ofInstant modified (java.time.ZoneId/systemDefault))))
                (subs desc 0 (min 50 (count desc))) path])
        widths (apply map (fn [& cs] (apply max (map count cs))) cols)
        pad (fn [s w] (str s (apply str (repeat (- w (count s)) \space))))
        line (fn [i {:keys [name repo]} cs]
               (str/join "\t" [i repo name (str/join " " (map pad cs widths))]))
        picked (fzf! (map line (range) rows cols) "--multi" "--delimiter=\t" "--with-nth=4" "--layout=reverse"
                     "--height=80%" "--border=sharp"
                     "--header=Tab marks, Enter removes; 🔒 rows are kept"
                     (str "--preview=jj --no-pager --ignore-working-copy --color=always -R {2} log -r 'ancestors('{3}'@, 6)';"
                          " jj --no-pager --ignore-working-copy --color=always -R {2} show --stat -r {3}@")
                     "--preview-window=right,50%,sharp,<120(down,50%,sharp)")]
    (mapv #(rows (parse-long (first (str/split % #"\t" 2)))) picked)))

(defcmd "jjws" (fn [& args]
                 (let [all? (some #{"-a" "--all"} args)
                       [sub ws answer] (remove #{"-a" "--all"} args)]
                   (cond (and (= "plan" sub) ws)
                         (let [{:keys [keep act why ask]} (decide (jjws-named ws))]
                           (cond keep (tsv :keep keep) act (tsv act why) :else (tsv :ask ask)))
                         (and (= "rm" sub) ws)
                         (let [{:keys [removed why]} (remove-ws! (jjws-named ws) ({"forget" :forget "delete" :delete "safe" :skip} answer))]
                           (tsv removed why))
                         (= "rm" sub) (mapv remove-ws! (jjws-pick (jj-workspaces (jjws-repos all?))))
                         :else (jj-workspaces (jjws-repos all?))))))

;; repos (T365): the guix checkout and the Zig projects, each with how clean
;; its trunk is, in the one jj tab (Cmd+G). repos opens segel's picker and
;; shows the pick there, repos NAME shows NAME, and repos ls returns the
;; status rows.
(defcmd "repos" (fn [& [sub]]
                  (let [r (apply proc/sh {:env (getenv)} "repos" (cond (= "ls" sub) ["ls" "--edn"]
                                                                       sub ["show" sub]))]
                    (when-not (zero? (:exit r)) (throw (ex-info (str "repos: " (str/trim (:err r))) {:exit 1})))
                    (when (= "ls" sub) (edn/read-string (:out r))))))

;; The prompt is fish's (cell markers, folder in bold magenta) with λ in place
;; of its 🐟 (T291). To replace it: (set-prompt! (fn [] (str (cwd) " λ ")))
;; resolve: a skal older than set-prompt-symbol! keeps its 🐟, without an error.
(when-let [f (resolve 'set-prompt-symbol!)] (f "λ"))
