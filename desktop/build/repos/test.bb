#!/usr/bin/env bb
;; repos (T365): status rows of throwaway jj repos, clean and dirty in each
;; way the picker reports, repo discovery, and the Rex tab that repos open
;; makes once and then reuses, in a throwaway Rex server (rex-sandbox).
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
(spit jj-config "[user]\nname = \"t\"\nemail = \"t@example.com\"\n[remotes.origin]\nauto-track-bookmarks = \"main\"\n")
;; A plain environment: no Rex, segel or user jj config; HOME, so repos
;; discovers only the test's repos, and a runtime dir (the cache) of its own;
;; a segel socket that does not exist.
(def env (merge (into {} (remove (fn [[k _]] (re-matches #"^(REX_.*|SEGEL_.*|BRYGGA_.*|TERM_PROGRAM.*|JJ_.*)$" k))) (System/getenv))
                {"HOME" tmp "JJ_CONFIG" jj-config "XDG_RUNTIME_DIR" tmp "SEGEL_SOCKET" (str tmp "/no-segel.sock")}))

(defn jj [dir & args]
  (let [r (apply p/sh {:dir (str dir) :env env :continue true} "jj" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "jj " (str/join " " args) ": " (:err r)) {})))
    (:out r)))

(defn status [dir]
  ;; repos/status runs jj in the test's process, so JJ_CONFIG must reach it:
  ;; run it through bb with env.
  (edn/read-string (:out (p/sh {:env env} "bb" "-cp" (str root "/desktop/lib") "-e"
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
  (check "main ahead of origin counts as unpushed" (and (not (:clean s)) (= 1 (:unpushed s))) s))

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

;; Discovery: the guix checkout, then repos with build.zig and .jj by name.
(let [projects (str tmp "/projects")
      guix (repo! tmp "guix" :origin false)]
  (doseq [n ["zeta" "alpha"]] (spit (str (repo! projects n :origin false) "/build.zig") ""))
  (repo! projects "notzig" :origin false)
  (fs/create-dirs (str projects "/nojj")) (spit (str projects "/nojj/build.zig") "")
  (let [found (repos/discover guix projects)]
    (check "discover lists guix, then the jj Zig projects by name" (= ["guix" "alpha" "zeta"] (map :name found)) found)))

;; Rex: repos open makes a tab named after the repo running jjui in it,
;; and a second open focuses that tab instead of making another.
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

(def sandbox (str root "/desktop/bin/rex-sandbox"))
(def bin (str root "/desktop/bin/repos"))
(let [rec (json/parse-string (:out (p/sh {:env env} sandbox "start" "--session" "t")) true)]
  (try
    (let [stubs (str (:root rec) "/stubs")
          renv (assoc env "REX_SERVER" (:address rec) "REX_AUTOSTART" "false")
          tabs (fn [] (let [r (p/sh {:env renv} (str root "/desktop/bin/rexctl") "ls")]
                        (json/parse-string (:out r) true)))
          d (str base "/clean")
          open (fn [] (p/sh {:env renv} bin "open" d))]
      ;; Blocks start in a login shell under the sandbox's HOME: put a jjui
      ;; stand-in first on its PATH.
      (fs/create-dirs stubs)
      (spit (str stubs "/jjui") "#!/bin/sh\necho STUB-JJUI\nexec sleep 600\n")
      (fs/set-posix-file-permissions (str stubs "/jjui") "rwxr-xr-x")
      (spit (str (:root rec) "/.bash_profile") (str "export PATH=" stubs ":$PATH\n"))
      (let [r1 (open)
            after1 (tabs)
            mine (filter #(= "clean" (:tab_label %)) after1)
            _ (p/sh {:env renv} (str root "/desktop/bin/rexctl") "wait" (:pane (first mine)) "--match" "STUB-JJUI" "--timeout" "10000")
            screen (:out (p/sh {:env renv} (str root "/desktop/bin/rexctl") "read" (:pane (first mine))))
            r2 (open)
            after2 (tabs)]
        (check "open exits 0" (= [0 0] [(:exit r1) (:exit r2)]) [(:err r1) (:err r2)])
        (check "open makes one tab named after the repo, active" (and (= 1 (count mine)) (:tab_active (first mine))) after1)
        (check "the tab runs jjui in the repo" (and (str/includes? screen "STUB-JJUI") (= d (:cwd (first mine)))) [screen (first mine)])
        (check "a second open reuses that tab" (= 1 (count (filter #(= "clean" (:tab_label %)) after2))) after2)
        ;; Leave the repo's tab, then come back to it.
        (let [other (some #(when (not= "clean" (:tab_label %)) %) after2)]
          (p/sh {:env renv} "rex" "--autostart=false" "api" "call" "-s" (:session other) "session.focus_window"
                (json/generate-string {:session_id (:session other) :window_id (:tab other)})))
        (let [away (some #(when (= "clean" (:tab_label %)) %) (tabs))
              _ (open)
              back (some #(when (= "clean" (:tab_label %)) %) (tabs))]
          (check "open brings back the repo's tab from another" (and (not (:tab_active away)) (:tab_active back)) [away back]))
        ;; The picker, as Cmd+Shift+G runs it, over the repos discovery found
        ;; under the test's HOME (never the person's): a stand-in segel answers
        ;; the palette with alpha, dirtied here, and the window list (the Rex
        ;; window to raise) with none.
        (spit (str tmp "/projects/alpha/build.zig") "// edited\n")
        (let [{:keys [requests stop]} (fake-segel! (str tmp "/segel.sock") (str tmp "/projects/alpha"))
              r (p/sh {:env (assoc renv "SEGEL_SOCKET" (str tmp "/segel.sock"))} bin)
              entries (some #(when (= :palette (get-in % [:name])) (get-in % [:args :entries])) @requests)
              wc-tab (filter #(= "alpha" (:tab_label %)) (tabs))]
          (stop)
          (check "the picker offers each discovered repo with its status"
                 (and (= ["guix" "alpha" "zeta"] (map #(str (fs/file-name (:value %))) entries))
                      (some #(and (= (str tmp "/projects/alpha") (:value %)) (str/starts-with? (:label %) "● alpha")) entries))
                 [entries (:err r)])
          (check "picking a repo opens its tab" (and (zero? (:exit r)) (= 1 (count wc-tab)) (:tab_active (first wc-tab))) [(:err r) wc-tab]))))
    (finally (p/sh {:env env} sandbox "stop" (:root rec)))))

(fs/delete-tree tmp)
(System/exit (if (zero? @fails) 0 1))
