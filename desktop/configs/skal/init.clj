(defalias "ll" "ls -l")
(defalias "l" "ls -l")
(defalias "la" "ls -a")
(defalias "lla" "ls -la")
(defalias "sl" "ls")
(defalias "dc" "cd")
(defalias "vi" "tern")
(defalias "iv" "tern")
(defalias "vim" "tern")
(defalias "wa" "which -a")
(defalias "tree" "find -exclude node_modules -exclude '.*'")
(defalias "cdd" "cd ~/Downloads")

;; Babashka lacks java.time.temporal.IsoFields.
(defn iso-week [^java.time.LocalDate d]
  (let [weeks (fn [y] (let [jan1 (.getValue (.getDayOfWeek (java.time.LocalDate/of (int y) 1 1)))]
                        (if (or (= 4 jan1) (and (= 3 jan1) (.isLeapYear (java.time.LocalDate/of (int y) 1 1)))) 53 52)))
        y (.getYear d)
        w (quot (+ (- (.getDayOfYear d) (.getValue (.getDayOfWeek d))) 10) 7)]
    (cond (< w 1) (weeks (dec y))
          (> w (weeks y)) 1
          :else w)))
(defcmd "week" (fn [& _] (iso-week (java.time.LocalDate/now))))

(defcmd "exe" (fn [& files]
                (doseq [f files]
                  (java.nio.file.Files/setPosixFilePermissions
                   (.resolve (java.nio.file.Paths/get (cwd) (into-array String [])) ^String f)
                   (java.nio.file.attribute.PosixFilePermissions/fromString "rwxr-xr-x")))
                (apply ls files)))

(defcmd "gg" (fn [& _] (run (str "cd " (clojure.string/trim (sh "git rev-parse --show-toplevel")))) nil))

(defcmd "battery" (fn [& _] (when-let [dir (->> (seq (.listFiles (java.io.File. "/sys/class/power_supply")))
                                                (filter #(.canRead (java.io.File. % "capacity")))
                                                first)]
                               (let [field #(clojure.string/trim (slurp (java.io.File. dir %)))]
                                 (str (field "capacity") "% " (clojure.string/lower-case (field "status")))))))

(require '[babashka.fs :as fs] '[babashka.process :as proc] '[clojure.string :as str])

(defn shq [words]
  (str/join " " (for [w words] (str "'" (str/replace (str w) "'" "'\\''") "'"))))

(defn cd! [dir]
  (run (str "cd " (shq [dir]))) nil)

(defn clip []
  (let [r (proc/sh {:env (getenv)} "wl-paste" "--no-newline")]
    (if (zero? (:exit r)) (:out r) (throw (ex-info (str "wl-paste: " (str/trim (:err r))) {:exit 1})))))

(defn copy! [s]
  (when-not (zero? (:exit (proc/shell {:env (getenv) :in s :continue true} "wl-copy")))
    (throw (ex-info "wl-copy: could not copy" {:exit 1})))
  s)

;; zoxide's default preview runs `command -p ls`, which fails on Guix PATH.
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

(defcmd "mk" (fn [dir] (fs/create-dirs (fs/path (cwd) dir)) (cd! (str (fs/path (cwd) dir)))))

(defcmd "paste" (fn [& _] (clip)))

(defn- json-path-step [v seg]
  (cond
    (nil? v) nil
    (= seg "[]") (if (sequential? v) (vec v) (vals v))
    (re-matches #"^\d+$" seg) (let [i (parse-long seg)]
                                (if (sequential? v) (nth v i nil) (get v seg)))
    (map? v) (or (get v (keyword seg)) (get v seg))
    (sequential? v) (mapv #(json-path-step % seg) v)
    :else nil))

(defcmd "pj" (fn [& [filt]]
               (let [text (clip)]
                 (try (let [v (from :json text)]
                        (if (and filt (not (str/blank? filt)) (not= "." filt))
                          (reduce json-path-step v (remove str/blank? (str/split (str/replace filt #"^\." "") #"\.")))
                          v))
                      (catch Exception _ text)))))

(defcmd "coln" (fn [n & [in]]
                 (let [n (parse-long n)
                       ls (if (string? in) (str/split-lines in) (map str in))]
                   (vec (for [l ls] (get (str/split (str/trim l) #"\s+") (dec n)))))))

(defcmd "uuid" (fn [& _] (str (java.util.UUID/randomUUID))))

(defcmd "copy_full_current_path" (fn [& _] (copy! (str (fs/real-path (cwd))))))

(defn clip-path [text dir]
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

(defcmd "nvim_resume" (fn [& args] (run (str "NVIM_RESTORE_LAST_SESSION=1 nvim " (shq args))) nil))

(defalias "bluetooth_airpods" "connect-airpods")

;; chrome-guard: ok, user-invoked logout.
(defcmd "logout" (fn [& _] (proc/shell {:env (getenv)} "segel" "ctl" "(segel.core/quit!)") nil))

(require '[babashka.classpath :as classpath] '[clojure.edn :as edn])

(let [lib-dir (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "lib")))]
  (when (fs/directory? lib-dir)
    (classpath/add-classpath lib-dir)))
(require '[jjws])

(def ^:private jjws-file (str (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "lib" "jjws.clj")))
(defn- jjws-stamp [] (when (fs/exists? jjws-file) (str (fs/last-modified-time jjws-file))))
(def ^:private jjws-loaded (atom (jjws-stamp)))

(defn- refresh-jjws! []
  (let [now (jjws-stamp)]
    (when (not= now (first (reset-vals! jjws-loaded now)))
      (try (require 'jjws :reload)
           (catch Exception e (binding [*out* *err*] (println "jjws: kept the loaded version:" (ex-message e))))))))

(defn varv-live [] (jjws/varv-live (getenv)))

(defn jj-workspaces [repos]
  (jjws/workspaces repos {:cwd (cwd) :env (getenv)}))

(defn- jjws-repos [all?]
  (if all?
    (jjws/all-repos (getenv))
    (or (some-> (jjws/main-checkout (cwd) (getenv)) vector)
        (throw (ex-info "jjws: not in a jj repo (-a for all of ~/projects and ~/guix)" {:exit 1})))))

(defn- fzf! [lines & opts]
  (let [r (apply proc/sh {:in (str/join "\n" lines) :err :inherit :dir (cwd)
                          :env (assoc (getenv) "SHELL" (str (or (fs/which "bash") "/bin/sh")))}
                 "fzf" opts)]
    (if (zero? (:exit r)) (remove str/blank? (str/split-lines (:out r))) [])))

(defn- ask! [header choices]
  (first (fzf! choices "--height=~10" "--layout=reverse" "--border=sharp" "--no-sort"
               (str "--header=" header) "--prompt=? ")))

(def ^:private answers
  [["skip" nil] ["forget, keep the folder" :forget] ["forget and delete the folder" :delete]])

(defn- remove-ws!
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
                 (refresh-jjws!)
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

(defcmd "repos" (fn [& [sub]]
                  (let [r (apply proc/sh {:env (getenv)} "repos" (cond (= "ls" sub) ["ls" "--edn"]
                                                                       sub ["show" sub]))]
                    (when-not (zero? (:exit r)) (throw (ex-info (str "repos: " (str/trim (:err r))) {:exit 1})))
                    (when (= "ls" sub) (edn/read-string (:out r))))))

(when-let [f (resolve 'set-prompt-symbol!)] (f "λ"))
