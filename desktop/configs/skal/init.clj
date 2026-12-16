;; skal config (T247): plain Clojure, loaded into the user namespace at start.
;; Functions from skal.api are referred: defalias, defcmd, set-prompt!, sh,
;; lines, run, getenv, setenv!, ls, ps, df, which, open, from, to, parse, http-get.

;; Your old fish aliases (fish's conf.d/aliases.fish, since removed), as in skal's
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
;; The rest of your old fish config (T285): its functions and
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

(require '[babashka.classpath :as classpath] '[clojure.edn :as edn])

;; Load the shared jjws engine from desktop/lib/jjws.clj (resolved through this
;; stowed init.clj symlink back into the repo checkout).
(let [lib-dir (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "lib")))]
  (when (fs/directory? lib-dir)
    (classpath/add-classpath lib-dir)))
(require '[jjws])

(defn varv-live [] (jjws/varv-live (getenv)))

(defn jj-workspaces [repos]
  (jjws/workspaces repos {:cwd (cwd) :env (getenv)}))

(defn- jjws-repos [all?]
  (if all?
    (jjws/all-repos (getenv))
    (or (some-> (jjws/main-checkout (cwd) (getenv)) vector)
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

(def ^:private answers
  "The answers to an {:ask} decision, in the order they are offered."
  [["skip" nil] ["forget, keep the folder" :forget] ["forget and delete the folder" :delete]])

(defn- remove-ws!
  "Removes the workspace row. An {:ask} decision takes answer (:forget or
  :delete), else asks in fzf."
  ([ws] (remove-ws! ws nil))
  ([{:keys [name path] :as ws} answer]
   (let [env (getenv)
         d (jjws/decide ws env)
         ask #(get (into {} answers) (ask! (str name " (" path "): " %) (map first answers)))]
     (jjws/apply-decision! ws (jjws/settle d (when-let [why (:ask d)] (or answer (ask why)))) env))))

(defn- jjws-named [name]
  (let [repo (first (jjws-repos false))]
    (jjws/named repo name {:cwd (cwd) :env (getenv)})))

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
                         (let [{:keys [keep act why ask]} (jjws/decide (jjws-named ws) (getenv))]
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
