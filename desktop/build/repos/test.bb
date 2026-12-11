#!/usr/bin/env snabb
;; repos (T365): status rows of throwaway jj repos, clean and dirty in each
;; way the picker reports, repo discovery, and the one jj tab whose jjui
;; switches repo in place, in a throwaway Rex server (rex-sandbox).
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[cheshire.core :as json] '[clojure.edn :as edn] '[clojure.string :as str])
(def root (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "..")))
(classpath/add-classpath (str (fs/path root "desktop" "lib")))
(require '[repos])

(def fails (atom 0))
(defn check [what ok? & [got]]
  (println (if ok? "ok  " "FAIL") what (if ok? "" (pr-str got)))
  (when-not ok? (swap! fails inc)))

(def tmp (str (fs/create-temp-dir {:prefix "repos-test-"})))
(def jj-config (str tmp "/jj.toml"))
(spit jj-config "[user]\nname = \"t\"\nemail = \"t@example.com\"\n[remotes.origin]\nauto-track-bookmarks = \"main\"\n[revset-aliases]\n'log' = 'all()'\n")
;; A plain environment: no Rex, segel or user jj config; HOME, so repos
;; discovers only the test's repos, and a runtime dir (the cache) of its own;
;; a segel socket that does not exist; no sway, so mux-tab cannot reach one.
(def env (merge (into {} (remove (fn [[k _]] (re-matches #"^(REX_.*|SEGEL_.*|BRYGGA_.*|TERM_PROGRAM.*|JJ_.*|JJUI_.*|SWAYSOCK|WAYLAND_DISPLAY)$" k))) (System/getenv))
                {"HOME" tmp "JJ_CONFIG" jj-config "XDG_RUNTIME_DIR" tmp "SEGEL_SOCKET" (str tmp "/no-segel.sock")}))

(defn jj [dir & args]
  (let [r (apply p/sh {:dir (str dir) :env env :continue true} "jj" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "jj " (str/join " " args) ": " (:err r)) {})))
    (:out r)))

(defn status [dir]
  ;; repos/status runs jj in the test's process, so JJ_CONFIG must reach it:
  ;; run it through bb with env.
  (edn/read-string (:out (p/sh {:env env} "snabb" "-cp" (str root "/desktop/lib") "-e"
                               (str "(require 'repos) (prn (repos/status (repos/repo " (pr-str (str dir)) ")))")))))

(defn repo!
  "A jj repo NAME under DIR with a.txt on main, pushed to its own bare
  origin unless ORIGIN is false, and an empty @ on top."
  [dir name & {:keys [origin] :or {origin true}}]
  (let [d (str (fs/path dir name))]
    (fs/create-dirs dir)
    (jj dir "git" "init" name)
    (spit (str d "/a.txt") "one\n")
    (jj d "commit" "-m" "base")
    (jj d "bookmark" "create" "main" "-r" "@-")
    (when origin
      (p/sh "git" "init" "--bare" "-q" (str d ".git"))
      (jj d "git" "remote" "add" "origin" (str d ".git"))
      (jj d "git" "push" "--bookmark" "main"))
    d))

(def base (str tmp "/repos"))

(let [d (repo! base "clean")
      s (status d)]
  (check "a pushed trunk with an empty @ is clean"
         (= [true 0 0 0 0 0 0] ((juxt :clean :off :conflicts :added :removed :workspaces :unpushed) s)) s))

(let [d (repo! base "wc")
      _ (spit (str d "/a.txt") "one\ntwo\nthree\n")
      s (status d)]
  (check "an edited working copy is dirty, with its lines counted"
         (and (not (:clean s)) (= 2 (:added s)) (= 0 (:removed s)) (= 1 (:off s))) s))

(let [d (repo! base "off")
      _ (spit (str d "/b.txt") "b\n")
      _ (jj d "commit" "-m" "side")
      s (status d)]
  (check "a committed change off trunk is dirty; the empty @ above it is not counted"
         (and (not (:clean s)) (= 1 (:off s)) (= 0 (:added s)) (= 0 (:unpushed s))) s))

(let [d (repo! base "ahead")
      _ (spit (str d "/b.txt") "b\n")
      _ (jj d "commit" "-m" "more")
      _ (jj d "bookmark" "set" "main" "-r" "@-")
      s (status d)]
  (check "main ahead of origin counts as unpushed" (and (not (:clean s)) (= 1 (:unpushed s))) s)
  ;; trunk() is main@origin here; local main is the trunk the person sees (T387).
  (check "a change on local main but not on origin is not off trunk" (= 0 (:off s)) s))

(let [d (repo! base "conflict")
      _ (jj d "new" "main" "-m" "a")
      _ (spit (str d "/a.txt") "A\n")
      a (str/trim (jj d "log" "--no-graph" "-r" "@" "-T" "change_id"))
      _ (jj d "new" "main" "-m" "b")
      _ (spit (str d "/a.txt") "B\n")
      _ (jj d "new" a "@")
      s (status d)]
  (check "a conflicted merge is counted" (and (not (:clean s)) (= 1 (:conflicts s))) s))

(let [d (repo! base "ws")
      _ (jj d "workspace" "add" "--name" "second" (str tmp "/ws-second"))
      s (status d)]
  (check "an extra workspace is dirty; its empty @ is not off trunk"
         (and (not (:clean s)) (= 1 (:workspaces s)) (= 0 (:off s))) s))

(let [d (repo! base "local" :origin false)
      s (status d)]
  (check "without an origin remote, unpushed is not counted" (nil? (:unpushed s)) s))

;; Discovery: the guix checkout, then jj repos with build.zig, or named as
;; varv is, by name.
(let [projects (str tmp "/projects")
      guix (repo! tmp "guix" :origin false)]
  (doseq [n ["zeta" "alpha"]] (spit (str (repo! projects n :origin false) "/build.zig") ""))
  (repo! projects "notzig" :origin false)
  (repo! projects "varv" :origin false)
  (fs/create-dirs (str projects "/nojj")) (spit (str projects "/nojj/build.zig") "")
  (let [found (repos/discover guix projects)]
    (check "discover lists guix, then the jj Zig projects and varv by name" (= ["guix" "alpha" "varv" "zeta"] (map :name found)) found))
  ;; The jjui runs below cycle over guix, alpha and zeta.
  (fs/delete-tree (str projects "/varv")))

;; The jj tab's model: cycling over the repos, which windows are the jj tab,
;; and the repo its title names.
(let [rs [(repos/repo "/r/guix") (repos/repo "/p/alpha") (repos/repo "/p/zeta")]]
  (check "step goes on and round both ends"
         (= ["/p/alpha" "/r/guix" "/p/zeta" "/r/guix"]
            [(repos/step rs "/r/guix" 1) (repos/step rs "/p/zeta" 1) (repos/step rs "/r/guix" -1) (repos/step rs "/p/alpha" -1)]))
  (check "step from a dir not among them starts at the first or the last"
         (= ["/r/guix" "/p/zeta"] [(repos/step rs "/elsewhere" 1) (repos/step rs "/elsewhere" -1)]))
  (check "the jj tab is labelled jj, jj and a repo, or jjui (the startup tab)"
         (= [true true true false false] (map #(repos/jj-tab? {:label %}) ["jj" "jj guix ✓" "jjui" "jjx" "shell"])))
  (check "the jj tab's title names its repo"
         (= "alpha" (:name (repos/tab-repo {:label (repos/title (assoc (second rs) :clean false :off 1 :conflicts 0 :added 0 :removed 0 :workspaces 0))} rs))))
  (check "the title is the repo and a clean, dirty or error mark, the counts left to the picker"
         (= ["jj guix ✓" "jj alpha ●" "jj zeta !"]
            [(repos/title (assoc (first rs) :clean true))
             (repos/title (assoc (second rs) :clean false :off 24 :added 87440 :removed 0 :workspaces 7))
             (repos/title (assoc (nth rs 2) :error "boom" :clean false))])))

;; The table jjui's w lists (T380): columns line up whatever the names and
;; counts, a zero leaves its cell blank, and a column only some rows need
;; (conflicted, @) shows only then.
(let [z {:off 0 :conflicts 0 :added 0 :removed 0 :workspaces 0 :unpushed 0}
      rows [(merge z {:name "guix" :off 3 :workspaces 2 :unpushed 14})
            (merge z {:name "segel" :off 1 :workspaces 1 :unpushed 3})
            (merge z {:name "skal" :off 1 :workspaces 1})
            (merge z {:name "virke" :clean true})]
      t (repos/table rows)]
  (check "the table aligns names and right-aligns counts under their headers"
         (= {:header "         off-trunk  extra ws  unpushed"
             :lines ["● guix           3         2        14"
                     "● segel          1         1         3"
                     "● skal           1         1"
                     "✓ virke                                 clean"]}
            t)
         t)
  (let [t (repos/table (conj rows (merge z {:name "w" :off 12 :conflicts 1 :added 5 :removed 1})
                             {:name "broken" :error "boom\nmore" :clean false}))
        col-end (fn [l word] (+ (str/index-of l word) (count word)))]
    (check "a conflicted or edited row adds its columns; an error shows last, marked !"
           (and (str/includes? (:header t) "conflicted") (str/includes? (:header t) "  @")
                (some #(str/starts-with? % "! broken") (:lines t))
                (some #(str/ends-with? % "error: boom") (:lines t)))
           t)
    (check "each count ends where its header ends"
           (let [w (some #(when (str/starts-with? % "● w ") %) (:lines t))
                 g (first (:lines t))]
             (and (= (col-end (:header t) "off-trunk") (col-end w "12") (col-end g "3"))
                  (= (col-end (:header t) "conflicted") (+ (str/index-of w " 1  +5") 2))
                  (= (col-end (:header t) "@") (col-end w "+5 -1"))
                  (= (col-end (:header t) "unpushed") (col-end g "14"))))
           t)
    (check "no line ends in spaces" (not-any? #(re-find #"\s$" %) (cons (:header t) (:lines t))) t)))

;; Rex: the jj tab in a throwaway Rex server, running the real jjui with
;; desktop/configs/jjui (its w, ] and [ keys) over the repos discovery found
;; under the test's HOME, each @ described here-NAME to tell them apart.
(defn fake-segel!
  "A stand-in for segel's control socket at PATH: it records each request
  and answers a palette with {:ok true :value PICK} and a window query with []."
  [path pick]
  (let [requests (atom [])
        server (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
                 (.bind (java.net.UnixDomainSocketAddress/of ^String path)))
        worker (future
                 (try
                   (loop []
                     (with-open [ch (.accept server)]
                       (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch)))
                             req (edn/read-string (.readLine in))
                             out (java.nio.channels.Channels/newOutputStream ch)]
                         (swap! requests conj req)
                         (.write out (.getBytes (str (if (map? req) (pr-str {:ok true :value pick}) "[]") "\n")))
                         (.flush out)))
                     (recur))
                   (catch Exception _ nil)))]
    {:requests requests :stop #(do (.close server) (future-cancel worker) (fs/delete-if-exists path))}))

(def names ["guix" "alpha" "zeta"])
(def dirs {"guix" (str tmp "/guix") "alpha" (str tmp "/projects/alpha") "zeta" (str tmp "/projects/zeta")})
(doseq [[n d] dirs] (jj d "describe" "-m" (str "here-" n)))

(def real-jjui
  (some #(when (str/includes? (str (fs/real-path %)) "-jjui-") (str (fs/real-path %))) (fs/which "jjui" {:all true})))
(def sandbox (str root "/desktop/bin/rex-sandbox"))
(def bin (str root "/desktop/bin/repos"))
(def rexctl (str root "/desktop/bin/rexctl"))
(let [rec (json/parse-string (:out (p/sh {:env env} sandbox "start" "--session" "t")) true)]
  (try
    (let [links (str (:root rec) "/links")
          renv (assoc env "REX_SERVER" (:address rec) "REX_AUTOSTART" "false")
          repos (fn [& args] (apply p/sh {:env renv} bin args))
          tabs (fn [] (json/parse-string (:out (p/sh {:env renv} rexctl "ls")) true))
          jj-tabs (fn [] (filter #(repos/jj-tab? {:label (:tab_label %)}) (tabs)))
          screen (fn [pane] (:out (p/sh {:env renv} rexctl "read" pane "--visible")))
          shows? (fn [n]
                   ;; Until the jj tab's jjui shows repo N alone, for up to 8 s.
                   (let [end (+ (System/currentTimeMillis) 8000)]
                     (loop []
                       (let [t (first (jj-tabs))
                             s (some-> t :pane screen)
                             ok (and s (str/includes? s (str "here-" n))
                                     (not-any? #(str/includes? s (str "here-" %)) (remove #{n} names)))]
                         (cond ok true
                               (< (System/currentTimeMillis) end) (do (Thread/sleep 50) (recur))
                               :else false)))))
          titled? (fn [n]
                    ;; Until the jj tab's title names repo N: the background retitle.
                    (let [end (+ (System/currentTimeMillis) 5000)]
                      (loop []
                        (cond (some-> (first (jj-tabs)) :tab_label (str/starts-with? (str "jj " n " "))) true
                              (< (System/currentTimeMillis) end) (do (Thread/sleep 50) (recur))
                              :else false))))
          press (fn [& ks] (apply p/sh {:env renv} rexctl "keys" (:pane (first (jj-tabs))) (concat ks ["--force"])))]
      ;; Panes start in a login shell under the sandbox's HOME: give it the
      ;; test's HOME, runtime dir and jj config, jjui's config from the
      ;; checkout, and the real jjui (not desktop/bin's launcher) before
      ;; desktop/bin (repos).
      (fs/create-dirs links)
      (fs/create-sym-link (str links "/jjui") real-jjui)
      (spit (str (:root rec) "/.bash_profile")
            (str "export HOME=" tmp " XDG_RUNTIME_DIR=" tmp " JJ_CONFIG=" jj-config
                 " JJUI_CONFIG_DIR=" root "/desktop/configs/jjui"
                 " PATH=" links ":" root "/desktop/bin:" (System/getenv "PATH") "\n"))
      (let [r1 (repos "tab")
            mine (jj-tabs)]
        (check "repos tab exits 0" (zero? (:exit r1)) (:err r1))
        (check "repos tab makes one jj tab, active, its jjui on guix"
               (and (= 1 (count mine)) (:tab_active (first mine)) (shows? "guix")) [mine (some-> mine first :pane screen)])
        (check "its title names guix" (titled? "guix") (jj-tabs)))
      (press "]")
      (check "] shows the next repo in the same jjui" (shows? "alpha") (some-> (first (jj-tabs)) :pane screen))
      (check "and titles the tab with it" (titled? "alpha") (jj-tabs))
      (press "[")
      (press "[")
      (check "[ goes back, round the start to the last repo" (shows? "zeta") (some-> (first (jj-tabs)) :pane screen))
      (press "w")
      (Thread/sleep 300)
      (let [s (some-> (first (jj-tabs)) :pane screen)
            [header & rows] (str/split-lines (:out (repos "ls" "--tsv")))
            col (fn [text] (some #(str/index-of % text) (str/split-lines (str s))))
            cols (cons (some-> (col (str "Repo" (subs header 1))) (+ 4))
                       (for [r rows] (col (second (str/split r #"\t")))))]
        (check "w lists each repo with its status"
               (every? #(re-find (re-pattern (str "[●✓] " % " ")) (str s)) names) s)
        (check "w's list is the table, its header in the title over the same columns"
               (and (= 3 (count rows)) (every? some? cols) (apply = cols)) [cols s]))
      (press "j" "enter")
      (check "picking a repo in the list shows it" (shows? "alpha") (some-> (first (jj-tabs)) :pane screen))
      ;; Leave the jj tab, then come back to it.
      (let [other (some #(when-not (repos/jj-tab? {:label (:tab_label %)}) %) (tabs))]
        (p/sh {:env renv} "rex" "--autostart=false" "api" "call" "-s" (:session other) "session.focus_window"
              (json/generate-string {:session_id (:session other) :window_id (:tab other)})))
      (let [away (first (jj-tabs))
            _ (repos "tab")
            back (jj-tabs)]
        (check "repos tab brings the jj tab back from another, making no second"
               (and (not (:tab_active away)) (= 1 (count back)) (:tab_active (first back))) [away back]))
      (let [before (:pane (first (jj-tabs)))
            r (repos "show" "zeta")]
        (check "repos show switches the running jjui, in the same pane"
               (and (zero? (:exit r)) (shows? "zeta") (= [before] (map :pane (jj-tabs)))) [(:err r) before (jj-tabs)]))
      ;; skal's repos: segel's palette, here a stand-in that picks guix.
      (spit (str tmp "/projects/alpha/build.zig") "// edited\n")
      (let [{:keys [requests stop]} (fake-segel! (str tmp "/segel.sock") (dirs "guix"))
            r (p/sh {:env (assoc renv "SEGEL_SOCKET" (str tmp "/segel.sock"))} bin)
            entries (some #(when (= :palette (get-in % [:name])) (get-in % [:args :entries])) @requests)]
        (stop)
        (check "the palette offers each discovered repo with its status"
               (and (= names (map #(str (fs/file-name (:value %))) entries))
                    (some #(and (= (dirs "alpha") (:value %)) (str/starts-with? (:label %) "● alpha")) entries))
               [entries (:err r)])
        (check "picking in it shows the pick in the jj tab" (and (zero? (:exit r)) (shows? "guix")) (:err r)))
      ;; With jjui quit, repos show makes the tab again.
      (press "q")
      (Thread/sleep 500)
      (let [r (repos "show" "alpha")]
        (check "repos show remakes a jj tab whose jjui quit" (and (zero? (:exit r)) (shows? "alpha") (= 1 (count (jj-tabs)))) [(:err r) (jj-tabs)])))
    (finally (p/sh {:env env} sandbox "stop" (:root rec)))))

(fs/delete-tree tmp)
(System/exit (if (zero? @fails) 0 1))
