(ns varv.tern-rex-e2e
  "Tern's varv module in a real Rex pane (T346): the controller and seed of
  varv.tern-e2e, but Tern runs on a throwaway Rex server as a rexdrive
  scenario (desktop/build/rexdrive), read through Rex's own terminal emulator
  and typed into with Rex's key events, and every wait is for a state. The
  Inbox lists the thread and its ask; the Router shows a reply's path and URL
  whole and its tool call and result as frames (T284); what you write to the
  Router is queued as [tern].

    bb test:tern-rex-e2e [--keep]"
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [varv.hermetic :as hermetic]
            [varv.tern-e2e :as e2e]))

(def ^:private inside-var "VARV_TERN_REX_E2E_ROOT")
(def ^:private varv-dir (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(cp/add-classpath (str (fs/path hermetic/guix-dir "desktop" "build" "rexdrive" "src")))
(require '[rexdrive :as rd])

(defn scenario [root]
  (let [env (merge (hermetic/env) (hermetic/dirs root)
                   {"TERM" "xterm-256color" "TERN_VARV" "inbox" "SHELL" "/bin/sh"
                    "TERN_VARV_SRC" (str (fs/path varv-dir "src"))
                    "VARV_IMAGE_DIR" (str (fs/path root "images"))
                    "TERN_LEADER" "/dev/null"
                    "PATH" (str (fs/path root ".local" "bin") ":" (System/getenv "PATH"))})
        ex (fn [cmd] [[:key "escape"] [:visible "NORMAL"] [:type (str ":" cmd)] [:key "enter"]])]
    {:name "tern-varv" :cmd [(System/getenv "VARV_TERN")] :cwd root :size [160 40] :env env :clear-env true :timeout 15
     :steps (vec (concat
                  [[:raw] [:screen "q001 ship the larch?"] [:snap "inbox"]]
                  (ex "varv-router")
                  [[:screen-re "\n%s*%d*%s+/tmp/tern%-e2e%-plan%.html\n"]
                   [:screen-re "\n%s*%d*%s+https://example%.org/run/1\n"]
                   [:screen "╭─ clojure"] [:screen "╭─ result"] [:no-screen "#+begin_"] [:no-screen "#+end_"]
                   [:snap "router"]
                   [:type "i"] [:screen "To the Router"] [:type "hello from tern"] [:key "ctrl+n"]
                   [:screen "sent to the Router"]]))}))

(defn- inside! [args]
  (let [root (System/getenv inside-var)
        ctl (#'e2e/controller! root)
        srv (rd/server!)
        pass (try
               (#'e2e/seed! root ctl)
               (let [r (rd/run! srv (scenario root))
                     ok (rd/report r)
                     said (some #(re-find #"\[tern\] hello from tern" (str %)) (vals (:outbox @(:state ctl))))]
                 (println (if said "ok  " "FAIL") "what you write to the Router is queued as [tern]")
                 (spit (str (fs/path root "results.edn")) (pr-str r))
                 (and ok said))
               (finally (rd/stop! srv) ((:stop ctl))))]
    (when (and pass (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if pass 0 1))))

(defn- outside! [args]
  (when-not (e2e/tern-bin)
    (binding [*out* *err*] (println "varv tern rex e2e: no Tern to test (see bb test:tern-e2e)"))
    (System/exit 2))
  (let [root (str (fs/create-temp-dir {:prefix "varv-tern-rex-e2e"}))]
    (apply p/exec {:env (merge (hermetic/env) (hermetic/dirs root) {inside-var root}
                              {"VARV_TERN" (e2e/tern-bin)}
                              (let [sqlite (fs/path (System/getProperty "user.home") ".guix-home/profile/lib/libsqlite3.so.0")]
                                (when (fs/exists? sqlite) {"VARV_SQLITE_LIB" (str sqlite)})))
                   :dir varv-dir}
           "snabb" "--config" (str (fs/path varv-dir "bb.edn")) (str "-Duser.home=" root)
           "-m" "varv.tern-rex-e2e" args)))

(defn -main [& args]
  (if (System/getenv inside-var) (inside! args) (outside! args)))
