#!/usr/bin/env snabb
;; Comprehensive E2E oracle suite for jjui (Malm + Zig) ported from upstream jjui's e2e/ scenarios,
;; plus a live background-tab 0.00 Hz idle-wakeup verification inside an isolated throwaway kaj daemon.
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (or (System/getenv "REPO_ROOT")
              (str (fs/canonicalize (fs/path (fs/parent *file*) "../../..")))))
(cp/add-classpath (str root "/desktop/lib"))
(require '[mux] '[test-env :as te])

(def jjui-bin (or (System/getenv "JJUI_BIN")
                  (throw (ex-info "JJUI_BIN env var is required" {}))))
(def kaj-bin (or (System/getenv "KAJ_BIN") "kaj"))

(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "jjui-oracle-"}))))
(def rt (str tmp "/run"))
(def khome (str tmp "/home"))
(def ksock (str rt "/kaj/kaj.sock"))
(def failures (atom 0))

(defn check [what ok & [detail]]
  (if ok
    (println "ok  " what)
    (do (println "FAIL" what (or detail ""))
        (swap! failures inc))))

(def base-env
  (-> (into {} (remove (fn [[k _]]
                         (re-matches #"^(JJ_.*|KAJ_.*|SEGEL_.*|SGTG2_.*|SWAYSOCK|WAYLAND_DISPLAY|JJUI_.*)$" k)))
            (System/getenv))
      (assoc "XDG_RUNTIME_DIR" rt
             "HOME" khome
             "KAJ_SOCKET" ksock
             "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" "" "SEGEL_SOCKET" "")))

(defn sh! [dir env & args]
  (let [r (apply proc/sh {:dir dir :in "" :env env} args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "cmd failed: " (str/join " " args) "\n" (:err r)) r)))
    (:out r)))

(defn kctl [& args]
  (let [r (apply proc/sh {:env base-env :continue true} kaj-bin "ctl" args)]
    (when (zero? (:exit r))
      (if (= "read" (first args)) (:out r) (json/parse-string (:out r) true)))))

(defn screen [pane] (str (kctl "read" (str pane))))

(defn wait-for [pane pred-or-re]
  (let [pred (if (fn? pred-or-re)
               pred-or-re
               #(re-find (re-pattern pred-or-re) %))]
    (or (te/eventually #(let [s (screen pane)] (when (pred s) s)))
        (do (println "  wait timed out; screen:\n" (screen pane))
            nil))))

(defn wait-gone [pane re]
  (te/eventually #(let [s (screen pane)] (and (seq s) (not (re-find (re-pattern re) s))))))

(defn press [pane & keys]
  (doseq [k keys]
    (kctl "input" (str pane)
          (mux/b64 (case k
                     "enter" "\r"
                     "alt+enter" "\u001b\r"
                     "alt+j" "\u001bj"
                     "alt+k" "\u001bk"
                     "esc" "\u001b"
                     "left" "\u001b[D"
                     "right" "\u001b[C"
                     "up" "\u001b[A"
                     "down" "\u001b[B"
                     "tab" "\t"
                     "f1" "\u001bOP"
                     "ctrl+n" "\u000e"
                     "ctrl+p" "\u0010"
                     "ctrl+t" "\u0014"
                     "focus-in" "\u001b[I"
                     "focus-out" "\u001b[O"
                     k)))))

(defn make-repo [slug & {:keys [config-toml jj-extra]}]
  (let [dir (str tmp "/" slug)
        repo (str dir "/repo")
        cfg-home (str dir "/xdg")
        jjui-cfg (str dir "/jjui-cfg")
        clip-bin (str dir "/clip-bin")
        clip-file (str dir "/clipboard")
        renv (assoc base-env
                    "HOME" (str dir "/home")
                    "XDG_CONFIG_HOME" cfg-home
                    "JJUI_CONFIG_DIR" jjui-cfg
                    "JJUI_TEST_CLIPBOARD" clip-file
                    "PATH" (str clip-bin ":" (get base-env "PATH")))]
    (doseq [d [repo (str dir "/home") cfg-home jjui-cfg clip-bin]] (fs/create-dirs d))
    (spit (str clip-bin "/xclip") "#!/bin/sh\ncat > \"$JJUI_TEST_CLIPBOARD\"\n")
    (fs/set-posix-file-permissions (str clip-bin "/xclip") "rwxr-xr-x")
    (when config-toml (spit (str jjui-cfg "/config.toml") config-toml))
    (sh! dir renv "jj" "config" "set" "--user" "user.name" "PTY Test")
    (sh! dir renv "jj" "config" "set" "--user" "user.email" "pty@example.com")
    (sh! dir renv "jj" "git" "init" repo)
    (spit (str repo "/README.md") "created by the PTY test\n")
    (sh! repo renv "jj" "commit" "-m" "initial")
    (when jj-extra
      (spit (str cfg-home "/jj/config.toml") jj-extra :append true))
    {:dir dir :repo repo :env renv :jjui-cfg jjui-cfg :clip-file clip-file}))

(defn launch-jjui [pane r & [extra-args]]
  (let [cmd (str "cd " (:repo r)
                 " && HOME=" (get (:env r) "HOME")
                 " XDG_CONFIG_HOME=" (get (:env r) "XDG_CONFIG_HOME")
                 " JJUI_CONFIG_DIR=" (:jjui-cfg r)
                 " JJUI_TEST_CLIPBOARD=" (:clip-file r)
                 " PATH=" (get (:env r) "PATH")
                 " " jjui-bin " " (or extra-args "") "\r")]
    (kctl "input" (str pane) (mux/b64 cmd))))

(defn quit-jjui [pane]
  (press pane "q")
  (te/eventually #(not (re-find #"revisions|diff|oplog|annotation" (screen pane)))))

(defn row-index-of [s needle]
  (first (keep-indexed (fn [i line] (when (str/includes? line needle) i))
                       (str/split-lines s))))

(defn proc-ctxt-switches [pid]
  (let [task-dir (str "/proc/" pid "/task")]
    (when (fs/exists? task-dir)
      (reduce (fn [acc tid-path]
                (let [txt (try (slurp (str tid-path "/status")) (catch Exception _ ""))
                      v (or (some->> (re-find #"voluntary_ctxt_switches:\s+(\d+)" txt) second parse-long) 0)
                      nv (or (some->> (re-find #"nonvoluntary_ctxt_switches:\s+(\d+)" txt) second parse-long) 0)]
                  (+ acc v nv)))
              0
              (fs/list-dir task-dir)))))

(defn find-child-jjui-pid [parent-pid]
  ;; Walk /proc to find a `jjui` descendant of our throwaway kaj server.
  (let [entries (for [p (fs/list-dir "/proc")
                      :let [name (str (fs/file-name p))]
                      :when (re-matches #"\d+" name)
                      :let [st (try (slurp (str p "/status")) (catch Exception _ ""))]
                      :when (seq st)
                      :let [comm (second (re-find #"Name:\s+(\S+)" st))
                            ppid (some-> (second (re-find #"PPid:\s+(\d+)" st)) parse-long)]]
                  [(parse-long name) {:comm comm :ppid ppid}])
        by-pid (into {} entries)
        desc? (fn [pid]
                (loop [cur pid depth 0]
                  (cond
                    (= cur parent-pid) true
                    (or (nil? cur) (<= cur 1) (> depth 8)) false
                    :else (recur (:ppid (get by-pid cur)) (inc depth)))))]
    (first (for [[pid {:keys [comm]}] by-pid
                 :when (and comm (str/starts-with? comm "jjui") (desc? pid))]
             pid))))

(doseq [d [rt khome]] (fs/create-dirs d))
(def kproc (proc/process [kaj-bin "server"] {:env base-env :out :discard :err :discard}))

(try
  (te/eventually #(kctl "status"))
  (let [kaj-pid (.pid (:proc kproc))
        bg-pane (:id (first (:tabs (kctl "status"))))
        bg-repo (make-repo "bg-idle")]
    ;; Tab 1: Start background jjui and verify it renders, then verify OSC 7577 checkpoint!
    (launch-jjui bg-pane bg-repo)
    (check "background tab jjui starts" (boolean (wait-for bg-pane "initial")))
    (kctl "checkpoint")
    (let [ckpt-path (str khome "/.local/state/kaj/checkpoint.edn")
          ckpt (te/eventually #(when (fs/exists? ckpt-path)
                                 (let [txt (slurp ckpt-path)]
                                   (when (str/includes? txt "jjui") txt))))]
      (check "OSC 7577: kaj checkpoint records jjui argv and live cwd"
             (and (some? ckpt) (str/includes? ckpt "jjui") (str/includes? ckpt (:repo bg-repo)))
             ckpt))
    (def bg-pid (te/eventually #(find-child-jjui-pid kaj-pid)))
    ;; Simulate tab blur (CSI O) just like Kaj's Wayland focus-out, then switch to work tab.
    (press bg-pane "focus-out")
    (let [nt (kctl "tab.new")]
      (def work-pane (or (:pane_id nt) (:id nt) (:id (second (:tabs (kctl "status")))))))
    ;; Allow focus-out frame to settle, then record background jjui wakeup count & wall time.
    (te/eventually #(let [s (kctl "status")] (= work-pane (:id (second (:tabs s))))))
    (def bg-t0 (System/nanoTime))
    (def bg-sw0 (when bg-pid (proc-ctxt-switches bg-pid)))
    ;; Mutate bg-repo externally while bg-pane is unfocused; jjui must stay asleep until focused.
    (spit (str (:repo bg-repo) "/external.txt") "changed while unfocused\n")
    (sh! (:repo bg-repo) (:env bg-repo) "jj" "commit" "-m" "bg external change")

    ;; 1. Selection & New Revision Parent Order (scenario_selection_test + scenario_new_revision_parent_order_test)
    (let [r (make-repo "sel-order")]
      (spit (str (:repo r) "/README.md") "older\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "older")
      (sh! (:repo r) (:env r) "jj" "new" "@--")
      (spit (str (:repo r) "/other.txt") "newer\n")
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "newer")
      (launch-jjui work-pane r)
      (check "selection: renders newer & older" (boolean (wait-for work-pane #(and (str/includes? % "newer") (str/includes? % "older")))))
      (press work-pane "j" " ")
      (check "selection: space puts checkmark" (boolean (wait-for work-pane "✓")))
      (press work-pane "esc")
      (check "selection: esc clears checkmark" (boolean (wait-gone work-pane "✓")))
      ;; Cursor is already on row 2 (older); select older, move up twice to row 1 (newer), select newer, press n
      (press work-pane " " "k" "k" " ")
      (wait-for work-pane #(>= (count (re-seq #"✓" %)) 2))
      (press work-pane "n")
      (check "new revision keeps selection order for parents (older,newer)"
             (boolean (te/eventually
                       #(= "older,newer"
                           (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "@" "--no-graph" "--color" "never" "--quiet"
                                          "-T" "parents.map(|c| c.description().first_line()).join(\",\")"))))))
      (quit-jjui work-pane))

    ;; 2. Abandon Conflicted Revision (scenario_abandon_conflict_test)
    (let [r (make-repo "abandon-conflict")]
      (spit (str (:repo r) "/README.md") "left\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "left")
      (sh! (:repo r) (:env r) "jj" "bookmark" "create" "left" "-r" "@-")
      (sh! (:repo r) (:env r) "jj" "new" "@--")
      (spit (str (:repo r) "/README.md") "right\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "right")
      (sh! (:repo r) (:env r) "jj" "bookmark" "create" "right" "-r" "@-")
      (sh! (:repo r) (:env r) "jj" "new" "left" "right")
      (let [cid (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "@" "--no-graph" "--color" "never" "-T" "change_id"))]
        (launch-jjui work-pane r)
        (wait-for work-pane "left")
        (press work-pane "a")
        (check "abandon: shows abandon prompt" (boolean (wait-for work-pane #(and (str/includes? % "abandon") (str/includes? % "enter")))))
        (press work-pane "enter")
        (check "abandon: conflicted revision removed"
               (boolean (te/eventually
                         #(not (str/includes? (sh! (:repo r) (:env r) "jj" "log" "-r" "all()" "--no-graph" "--color" "never" "-T" "change_id") cid)))))
        (quit-jjui work-pane)))

    ;; 3. Rebase Source with Insert-Between (scenario_rebase_insert_source_test)
    (let [r (make-repo "rebase-between")]
      (spit (str (:repo r) "/README.md") "base\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "base")
      (spit (str (:repo r) "/README.md") "source\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "source")
      (sh! (:repo r) (:env r) "jj" "new" "@--")
      (spit (str (:repo r) "/README.md") "target\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "target")
      (launch-jjui work-pane r)
      (wait-for work-pane "target")
      ;; Select source (row 2), press r -> s -> i -> k -> k -> enter
      (press work-pane "j" "j" " " "r")
      (check "rebase: shows << onto >>" (boolean (wait-for work-pane "<< onto >>")))
      (press work-pane "s" "i")
      (check "rebase: shows between & << before this >>"
             (boolean (wait-for work-pane #(and (str/includes? % "between") (str/includes? % "<< before this >>")))))
      (press work-pane "k" "k")
      (check "rebase: shows << after this >> on parent" (boolean (wait-for work-pane "<< after this >>")))
      (press work-pane "enter")
      (check "rebase insert-between rewires target->source->base"
             (boolean (te/eventually
                       #(let [tp (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "description(substring:\"target\")-" "--no-graph" "--color" "never" "-T" "description.first_line()"))
                              sp (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "description(substring:\"source\")-" "--no-graph" "--color" "never" "-T" "description.first_line()"))]
                          (and (= tp "source") (= sp "base"))))))
      (quit-jjui work-pane))

    ;; 4. Preview navigation, quick-search cycling, squash target, and preview hotkeys under diff
    (let [r (make-repo "preview-ops")]
      (spit (str (:repo r) "/long.txt") (apply str (for [i (range 1 121)] (format "preview-line-%03d\n" i))))
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "alpha-one")
      (spit (str (:repo r) "/README.md") "alpha-two-line\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "alpha-two")
      (launch-jjui work-pane r)
      (wait-for work-pane "alpha-two")
      (press work-pane "j" "p")
      (check "preview: shows alpha-two-line" (boolean (wait-for work-pane "alpha-two-line")))
      (press work-pane "j")
      (check "preview: updates on j to alpha-one" (boolean (wait-for work-pane "preview-line-001")))
      ;; Preview hotkeys under diff must NOT scroll preview!
      (press work-pane "d")
      (check "diff: opens diff mode" (boolean (wait-for work-pane "diff")))
      (dotimes [_ 20] (press work-pane "ctrl+n" "alt+j"))
      (press work-pane "esc")
      (check "preview: ctrl+n and alt+j under diff did NOT scroll preview"
             (boolean (wait-for work-pane #(and (str/includes? % "revisions") (str/includes? % "preview-line-001")))))
      ;; Preview hotkeys in revisions DO scroll preview!
      (dotimes [_ 20] (press work-pane "ctrl+n"))
      (check "preview: ctrl+n in revisions scrolls preview" (boolean (wait-gone work-pane "preview-line-001")))
      (dotimes [_ 20] (press work-pane "alt+k"))
      (check "preview: alt+k scrolls back up" (boolean (wait-for work-pane "preview-line-001")))
      (dotimes [_ 20] (press work-pane "alt+j"))
      (check "preview: alt+j scrolls down" (boolean (wait-gone work-pane "preview-line-001")))
      ;; Quick search cycling updates preview
      (press work-pane "k" "/" "alpha" "enter")
      (check "quick search: shows quick search mode" (boolean (wait-for work-pane "quick search")))
      (press work-pane "'")
      (check "quick search: ' cycles to next match and updates preview" (boolean (wait-for work-pane "preview-line-001")))
      (press work-pane "esc")
      (wait-for work-pane "revisions")
      ;; Squash opens << into >> and previews target
      (press work-pane "S")
      (check "squash: shows << into >> and previews parent"
             (boolean (wait-for work-pane #(and (str/includes? % "<< into >>") (str/includes? % "created by the PTY test")))))
      (press work-pane "esc")
      (quit-jjui work-pane))

    ;; 5. Inline Describe (leading dash + oneline unsaved discard)
    (let [r (make-repo "inline-desc")]
      (launch-jjui work-pane r)
      (wait-for work-pane "initial")
      (press work-pane "enter" "-foo" "alt+enter")
      (check "inline describe: accepts leading dash -foo"
             (boolean (te/eventually
                       #(= "-foo" (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "@" "--no-graph" "--color" "never" "-T" "description"))))))
      (quit-jjui work-pane)
      (sh! (:repo r) (:env r) "jj" "config" "set" "--repo" "templates.log" "builtin_log_oneline")
      (launch-jjui work-pane r)
      (wait-for work-pane "initial")
      (press work-pane "j" "enter" " extra" "esc")
      (check "inline describe: esc asks to discard unsaved changes"
             (boolean (wait-for work-pane "You have unsaved changes\\. Discard them\\?")))
      (press work-pane "y")
      (check "inline describe: y discards draft" (boolean (wait-gone work-pane "You have unsaved changes")))
      (quit-jjui work-pane))

    ;; 6. Details before elided marker (scenario_details_elided_test)
    (let [r (make-repo "details-elided" :config-toml "[revisions]\nrevset = \"bookmarks() | @ | immutable_heads()\"\n")]
      (spit (str (:repo r) "/README.md") "second\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "second")
      (sh! (:repo r) (:env r) "jj" "bookmark" "create" "main" "-r" "@-")
      (launch-jjui work-pane r)
      (wait-for work-pane "elided revisions")
      (press work-pane "j" "l")
      (let [s (wait-for work-pane #(and (str/includes? % "README.md") (str/includes? % "elided revisions")))]
        (check "details: README.md renders before elided revisions marker"
               (and (some? s) (< (row-index-of s "README.md") (row-index-of s "elided revisions")))))
      (press work-pane "esc")
      (check "details: esc closes details" (boolean (wait-gone work-pane "README.md")))
      (quit-jjui work-pane))

    ;; 7. Revset editor + Bookmarks + Status Help + Git push + Diff tabs + View Stack
    (let [r (make-repo "revset-bm-git")
          bare (str (:dir r) "/remote.git")]
      (spit (str (:repo r) "/README.md") "\tindented line\n" :append true)
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "tabs")
      (let [cid (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "@-" "--no-graph" "--color" "never" "-T" "commit_id"))]
        (sh! (:repo r) (:env r) "git" "branch" "1.3.63-+-json-length-fix" cid)
        (sh! (:repo r) (:env r) "jj" "git" "import"))
      (sh! (:dir r) (:env r) "git" "init" "--bare" bare)
      (sh! (:repo r) (:env r) "jj" "git" "remote" "add" "origin" bare)
      (sh! (:repo r) (:env r) "jj" "describe" "-m" "remote main")
      (sh! (:repo r) (:env r) "jj" "bookmark" "create" "main" "-r" "@")
      (launch-jjui work-pane r)
      (wait-for work-pane "tabs")
      ;; Revset editor cursor insertion
      (press work-pane "L" "builtin_log()" "left" "left" "X")
      (check "revset editor: inserts inside expression" (boolean (wait-for work-pane "revset: builtin_logX\\(\\)")))
      (press work-pane "esc")
      ;; Bookmark create via B
      (press work-pane "B" "visible-bookmark" "enter")
      (check "bookmarks: B creates visible-bookmark"
             (boolean (te/eventually #(str/includes? (sh! (:repo r) (:env r) "jj" "bookmark" "list" "--color" "never") "visible-bookmark"))))
      ;; Bookmarks modal + ? status help (no Revset) + dialog blocks 'n' + delete special name
      (let [before-cnt (count (str/split-lines (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "all()" "--no-graph" "--color" "never" "-T" "change_id ++ \"\\n\""))))]
        (press work-pane "b")
        (check "bookmarks modal opens with special bookmark" (boolean (wait-for work-pane "1\\.3\\.63-\\+-json-length-fix")))
        (press work-pane "?")
        (let [hs (wait-for work-pane "tab next remote")]
          (check "status help in bookmarks shows Bookmarks and NOT Revset"
                 (and (some? hs) (str/includes? hs "Bookmarks") (not (str/includes? hs "Revset")))))
        (press work-pane "esc")
        (wait-gone work-pane "tab next remote")
        (press work-pane "n")
        (let [after-cnt (count (str/split-lines (str/trim (sh! (:repo r) (:env r) "jj" "log" "-r" "all()" "--no-graph" "--color" "never" "-T" "change_id ++ \"\\n\""))))]
          (check "view stack: 'n' inside bookmarks dialog does NOT create revision" (= before-cnt after-cnt)))
        (press work-pane "d")
        (check "bookmarks: d confirms delete special name" (boolean (wait-for work-pane "delete '1\\.3\\.63-\\+-json-length-fix'")))
        (press work-pane "enter")
        (check "bookmarks: special bookmark deleted"
               (boolean (te/eventually #(not (str/includes? (sh! (:repo r) (:env r) "jj" "bookmark" "list" "--color" "never") "1.3.63-+-json-length-fix"))))))
      ;; Diff preserves 8-col tab indentation & F1 does not open help over diff
      (press work-pane "j" "d")
      (let [ds (wait-for work-pane "indented line")]
        (check "diff: preserves >= 8 col tab indentation"
               (and (some? ds)
                    (some #(when-let [idx (str/index-of % "indented line")] (>= idx 8))
                          (str/split-lines ds)))))
      (press work-pane "f1")
      (check "view stack: F1 does not open help over diff" (boolean (wait-for work-pane "diff")))
      (press work-pane "esc")
      (check "view stack: esc closes diff back to revisions" (boolean (wait-for work-pane "revisions")))
      (press work-pane "k")
      ;; Git push to bare remote: g -> git modal -> p -> bookmark list -> push selected bookmark
      (press work-pane "g")
      (check "git: modal shows origin" (boolean (wait-for work-pane "origin")))
      (press work-pane "p")
      (check "git: p opens bookmark list with main and visible-bookmark"
             (boolean (wait-for work-pane #(and (str/includes? % "Git Push")
                                                (str/includes? % "main")
                                                (str/includes? % "visible-bookmark")))))
      (press work-pane "enter")
      (check "git: enter pushes highlighted bookmark main"
             (boolean (te/eventually #(zero? (:exit (proc/sh {:dir (:dir r) :env (:env r) :continue true} "git" "--git-dir" bare "show-ref" "--verify" "--quiet" "refs/heads/main"))))))
      (check "git: unpicked visible-bookmark was not pushed yet"
             (not (zero? (:exit (proc/sh {:dir (:dir r) :env (:env r) :continue true} "git" "--git-dir" bare "show-ref" "--verify" "--quiet" "refs/heads/visible-bookmark")))))
      (wait-for work-pane "revisions")
      (press work-pane "g")
      (wait-for work-pane "git push")
      (press work-pane "p")
      (wait-for work-pane "visible-bookmark")
      (press work-pane "j" "enter")
      (check "git: j + enter pushes second bookmark visible-bookmark"
             (boolean (te/eventually #(zero? (:exit (proc/sh {:dir (:dir r) :env (:env r) :continue true} "git" "--git-dir" bare "show-ref" "--verify" "--quiet" "refs/heads/visible-bookmark"))))))
      (wait-for work-pane "revisions")
      ;; OpLog -> Diff -> OpLog -> Revisions stack
      (press work-pane "o")
      (check "oplog: opens oplog view" (boolean (wait-for work-pane "oplog")))
      (press work-pane "d")
      (check "oplog: d opens diff view" (boolean (wait-for work-pane "diff")))
      (press work-pane "esc")
      (check "oplog: esc pops diff back to oplog" (boolean (wait-for work-pane "oplog")))
      (press work-pane "esc")
      (check "oplog: second esc pops back to revisions" (boolean (wait-for work-pane "revisions")))
      (quit-jjui work-pane))

    ;; 8. Annotation Review Mode (scenario_annotation_test)
    (let [r (make-repo "annot")]
      (spit (str (:repo r) "/review.go") "first line\nsecond line\nthird line\n")
      (sh! (:repo r) (:env r) "jj" "commit" "-m" "review target")
      (launch-jjui work-pane r)
      (wait-for work-pane "review target")
      (press work-pane "j" "C")
      (check "annotation: opens review.go with 0 annotations"
             (boolean (wait-for work-pane #(and (str/includes? % "review.go") (str/includes? % "0 annotations")))))
      (press work-pane "J" "c" "check both lines" "alt+enter")
      (check "annotation: adds comment on lines 1-2"
             (boolean (wait-for work-pane #(and (str/includes? % "comment: check both lines") (str/includes? % "1 annotations")))))
      (press work-pane "y")
      (check "annotation: y copies markdown diff to clipboard"
             (boolean (te/eventually #(and (fs/exists? (:clip-file r))
                                           (let [txt (slurp (:clip-file r))]
                                             (and (str/includes? txt "### @review.go")
                                                  (str/includes? txt "new 1-2")
                                                  (str/includes? txt "+first line")
                                                  (str/includes? txt "check both lines")))))))
      (press work-pane "x")
      (check "annotation: x deletes comment -> 0 annotations" (boolean (wait-for work-pane "0 annotations")))
      (press work-pane "v")
      (check "annotation: v toggles [full] mode" (boolean (wait-for work-pane "review\\.go \\[full\\]")))
      (press work-pane "esc")
      (check "annotation: esc closes cleanly" (boolean (wait-gone work-pane "0 annotations")))
      (quit-jjui work-pane))

    ;; 9. Background tab idle wakeups + focus-gain auto-refresh check (NO Thread/sleep — elapsed across all 8 E2E scenarios!)
    (let [bg-t1 (System/nanoTime)
          bg-sw1 (when bg-pid (proc-ctxt-switches bg-pid))
          dur-s (/ (double (- bg-t1 bg-t0)) 1e9)
          dsw (if (and bg-sw0 bg-sw1) (- bg-sw1 bg-sw0) -1)
          hz (if (and (>= dsw 0) (> dur-s 0)) (/ (double dsw) dur-s) 999.0)]
      (println (format "info background-tab jjui (pid=%s): %.2f Hz (%d wakeups over %.2fs)" bg-pid hz dsw dur-s))
      (check "background tab jjui has < 0.5 Hz idle wakeups (zero polling)"
             (and (some? bg-pid) (>= dsw 0) (< hz 0.5))
             (format "got %.2f Hz (%d switches / %.2fs)" hz dsw dur-s)))

    (check "unfocused bg jjui did not poll external commit before focus"
           (not (str/includes? (screen bg-pane) "bg external change")))
    (kctl "tab.select" "1")
    (press bg-pane "focus-in")
    (check "focus-in automatically refreshes revisions and shows external commit"
           (boolean (wait-for bg-pane "bg external change")))

    ;; Focus-in must not disrupt an open dialog (inline describe)
    (press bg-pane "enter" "draft-in-progress")
    (check "focus-in dialog guard: inline describe open"
           (boolean (wait-for bg-pane "draft-in-progress")))
    (press bg-pane "focus-out")
    (spit (str (:repo bg-repo) "/during-dialog.txt") "x\n")
    (sh! (:repo bg-repo) (:env bg-repo) "jj" "commit" "-m" "commit during dialog")
    (press bg-pane "focus-in")
    (let [s (screen bg-pane)]
      (check "focus-in dialog guard: preserves open inline describe text"
             (and (str/includes? s "draft-in-progress")
                  (not (str/includes? s "commit during dialog")))
             s))
    (press bg-pane "esc" "y")
    (wait-gone bg-pane "draft-in-progress")
    (quit-jjui bg-pane)
    (kctl "checkpoint")
    (let [ckpt-path (str khome "/.local/state/kaj/checkpoint.edn")
          cleared (te/eventually #(do (kctl "checkpoint")
                                      (and (fs/exists? ckpt-path)
                                           (not (str/includes? (slurp ckpt-path) "\"jjui\"")))))]
      (check "OSC 7577: clean quit clears jjui resume record from kaj checkpoint" (boolean cleared))))
  (finally
    (te/stop! kproc)
    (deref kproc 3000 nil)
    (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
