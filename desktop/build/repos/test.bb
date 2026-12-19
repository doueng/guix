#!/usr/bin/env snabb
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
(def env (merge (into {} (remove (fn [[k _]] (re-matches #"^(REX_.*|SEGEL_.*|BRYGGA_.*|TERM_PROGRAM.*|JJ_.*|JJUI_.*|SWAYSOCK|WAYLAND_DISPLAY)$" k))) (System/getenv))
                {"HOME" tmp "JJ_CONFIG" jj-config "XDG_RUNTIME_DIR" tmp "SEGEL_SOCKET" (str tmp "/no-segel.sock")}))

(defn jj [dir & args]
  (let [r (apply p/sh {:dir (str dir) :env env :continue true} "jj" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "jj " (str/join " " args) ": " (:err r)) {})))
    (:out r)))

(defn status [dir]
  (edn/read-string (:out (p/sh {:env env} "snabb" "-cp" (str root "/desktop/lib") "-e"
                               (str "(require 'repos) (prn (repos/status (repos/repo " (pr-str (str dir)) ")))")))))

(defn repo!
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

(let [projects (str tmp "/projects")
      guix (repo! tmp "guix" :origin false)]
  (doseq [n ["zeta" "alpha"]] (spit (str (repo! projects n :origin false) "/build.zig") ""))
  (repo! projects "notzig" :origin false)
  (repo! projects "varv" :origin false)
  (fs/create-dirs (str projects "/nojj")) (spit (str projects "/nojj/build.zig") "")
  (let [found (repos/discover guix projects)]
    (check "discover lists guix, then the jj Zig projects and varv by name" (= ["guix" "alpha" "varv" "zeta"] (map :name found)) found))
  (fs/delete-tree (str projects "/varv")))

(let [rs [(repos/repo "/r/guix") (repos/repo "/p/alpha") (repos/repo "/p/zeta")]]
  (check "step goes on and round both ends"
         (= ["/p/alpha" "/r/guix" "/p/zeta" "/r/guix"]
            [(repos/step rs "/r/guix" 1) (repos/step rs "/p/zeta" 1) (repos/step rs "/r/guix" -1) (repos/step rs "/p/alpha" -1)]))
  (check "step from a dir not among them starts at the first or the last"
         (= ["/r/guix" "/p/zeta"] [(repos/step rs "/elsewhere" 1) (repos/step rs "/elsewhere" -1)]))
  (check "the jj tab is labelled jj, jj and a repo, or jjui (the startup tab)"
         (= [true true true false false] (map #(repos/jj-tab? {:label %}) ["jj" "jj guix ✓" "jjui" "jjx" "shell"])))
  (check "the jj tab is titled plainly jjui, no repo or mark (T439), and is found by it"
         (and (= "jjui" repos/title) (repos/jj-tab? {:label repos/title}))))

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

(defn fake-segel!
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

(require '[mux])

(def real-jjui
  (some #(when (str/includes? (str (fs/real-path %)) "-jjui-") (str (fs/real-path %))) (fs/which "jjui" {:all true})))
(def bin (str root "/desktop/bin/repos"))
(let [rt (str tmp "/kaj-run")
      khome (str tmp "/kaj-home")
      links (str tmp "/links")
      ksock (str rt "/kaj/kaj.sock")
      _ (doseq [d [rt khome links]] (fs/create-dirs d))
      _ (fs/create-sym-link (str links "/jjui") real-jjui)
      kenv (assoc env
                  "XDG_RUNTIME_DIR" rt
                  "KAJ_SOCKET" ksock
                  "XDG_CONFIG_HOME" (str tmp "/cfg")
                  "JJUI_CONFIG_DIR" (str root "/desktop/configs/jjui")
                  "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" "" "SEGEL_SOCKET" ""
                  "PATH" (str links ":" root "/desktop/bin:" (System/getenv "PATH")))
      kproc (p/process ["kaj" "server"] {:env kenv :out :discard :err :discard})]
  (try
    (let [kctl (fn [& args]
                 (let [r (apply p/sh {:env kenv :continue true} "kaj" "ctl" args)]
                   (when (zero? (:exit r))
                     (if (= "read" (first args)) (:out r) (json/parse-string (:out r) true)))))
          _ (loop [i 0]
              (when (and (< i 80) (not (kctl "status")))
                (Thread/sleep 50) ; test-hygiene: ok, poll live kaj server startup
                (recur (inc i))))
          repos (fn [& args] (apply p/sh {:env kenv :continue true} bin args))
          status (fn [] (kctl "status"))
          jj-tabs (fn [] (let [st (status)]
                           (keep-indexed (fn [i t]
                                           (when (repos/jj-tab? t)
                                             (assoc t :tab_active (= i (:active st)))))
                                         (:tabs st))))
          screen (fn [pane] (str (kctl "read" (str pane))))
          shows? (fn [n]
                   (let [end (+ (System/currentTimeMillis) 8000)]
                     (loop []
                       (let [t (first (jj-tabs))
                             s (some-> t :id screen)
                             ok (and s (str/includes? s (str "here-" n))
                                     (not-any? #(str/includes? s (str "here-" %)) (remove #{n} names)))]
                         (cond ok true
                               (< (System/currentTimeMillis) end) (do (Thread/sleep 50) (recur)) ; test-hygiene: ok, poll live jjui TUI screen
                               :else false)))))
          titled? (fn [] (= ["jjui"] (map :title (jj-tabs))))
          press (fn [& ks]
                  (when-let [id (:id (first (jj-tabs)))]
                    (doseq [k ks]
                      (kctl "input" (str id) (mux/b64 (case k "enter" "\r" k))))))]
      (let [r1 (repos "tab")
            mine (jj-tabs)]
        (check "repos tab exits 0" (zero? (:exit r1)) (:err r1))
        (check "repos tab makes one jj tab, active, its jjui on guix"
               (and (= 1 (count mine)) (:tab_active (first mine)) (shows? "guix")) [mine (some-> mine first :id screen)])
        (check "it is titled plainly jjui" (titled?) (jj-tabs)))
      (press "]")
      (check "] shows the next repo in the same jjui" (shows? "alpha") (some-> (first (jj-tabs)) :id screen))
      (check "and the title stays jjui, naming no repo" (titled?) (jj-tabs))
      (press "[")
      (shows? "guix")
      (press "[")
      (check "[ goes back, round the start to the last repo" (shows? "zeta") (some-> (first (jj-tabs)) :id screen))
      (press "w")
      (Thread/sleep 300) ; test-hygiene: ok, wait for live jjui workspace picker render
      (let [s (some-> (first (jj-tabs)) :id screen)
            [header & rows] (str/split-lines (:out (repos "ls" "--tsv")))
            col (fn [text] (some #(str/index-of % text) (str/split-lines (str s))))
            cols (cons (some-> (col (str "Repo" (subs header 1))) (+ 4))
                       (for [r rows] (col (second (str/split r #"\t")))))]
        (check "w lists each repo with its status"
               (every? #(re-find (re-pattern (str "[●✓] " % " ")) (str s)) names) s)
        (check "w's list is the table, its header in the title over the same columns"
               (and (= 3 (count rows)) (every? some? cols) (apply = cols)) [cols s]))
      (press "j" "enter")
      (check "picking a repo in the list shows it" (shows? "alpha") (some-> (first (jj-tabs)) :id screen))
      (kctl "tab.select" "1")
      (let [away (first (jj-tabs))
            _ (repos "tab")
            back (jj-tabs)]
        (check "repos tab brings the jj tab back from another, making no second"
               (and (not (:tab_active away)) (= 1 (count back)) (:tab_active (first back))) [away back]))
      (let [before (:id (first (jj-tabs)))
            r (repos "show" "zeta")]
        (check "repos show switches the running jjui, in the same pane"
               (and (zero? (:exit r)) (shows? "zeta") (= [before] (map :id (jj-tabs)))) [(:err r) before (jj-tabs)]))
      (spit (str tmp "/projects/alpha/build.zig") "// edited\n")
      (let [{:keys [requests stop]} (fake-segel! (str tmp "/segel.sock") (dirs "guix"))
            r (p/sh {:env (assoc kenv "SEGEL_SOCKET" (str tmp "/segel.sock")) :continue true} bin)
            entries (some #(when (= :palette (get-in % [:name])) (get-in % [:args :entries])) @requests)]
        (stop)
        (check "the palette offers each discovered repo with its status"
               (and (= names (map #(str (fs/file-name (:value %))) entries))
                    (some #(and (= (dirs "alpha") (:value %)) (str/starts-with? (:label %) "● alpha")) entries))
               [entries (:err r)])
        (check "picking in it shows the pick in the jj tab" (and (zero? (:exit r)) (shows? "guix")) (:err r)))
      (press "q")
      (Thread/sleep 500) ; test-hygiene: ok, wait for live jjui process exit after quit
      (let [r (repos "show" "alpha")]
        (check "repos show remakes a jj tab whose jjui quit" (and (zero? (:exit r)) (shows? "alpha") (= 1 (count (jj-tabs)))) [(:err r) (jj-tabs)])))
    (finally
      (p/destroy-tree kproc)
      (deref kproc 3000 nil))))

(fs/delete-tree tmp)
(System/exit (if (zero? @fails) 0 1))
