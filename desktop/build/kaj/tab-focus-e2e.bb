#!/usr/bin/env snabb
;; Coming back to a Kaj tab gives the keyboard to the pane that had it: the Inbox is a
;; pair of panes, the thread over the thread list, and after Cmd+E the next j or k must move in
;; the list. A headless segel with the repo's init.clj, a scratch kaj, a shell tab and a pair
;; tab; a random walk leaves and comes back by Cmd+E, Cmd+Return, Cmd+U, Ctrl+1, Ctrl+2,
;; Alt+Space t h/l, Alt+, and Alt+., and types k after every step. Every way back must be walked.
;; The move walk (tab_move_scenario.clj) moves tabs with Alt+Space t H/L and then H and L alone,
;; which must go on moving the tab until Escape, another key or the timeout, and never reach it.
;;   snabb desktop/build/kaj/tab-focus-e2e.bb [focus|move]    TAB_FOCUS_SEED=n replays a walk
;; SEGEL_BIN must draw on the GPU, as Guix builds it: Bazel's segel_soft takes seconds a frame,
;; and Kaj's tab lists then reach segel too late for the move walk.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def here (fs/parent (fs/real-path *file*)))
(def root (str (fs/canonicalize (fs/path here "../../.."))))
(def seed (or (System/getenv "TAB_FOCUS_SEED") (str (rand-int 1000000))))
(def segel-bin (or (System/getenv "SEGEL_BIN") (some-> (fs/which "segel") str)))
(def kaj-bin (or (System/getenv "KAJ_BIN") (some-> (fs/which "kaj") str)))

(when-not (and segel-bin kaj-bin)
  (println "FAIL needs segel and kaj on PATH")
  (System/exit 2))

(defn run! [scenario]
 (let [tmp (str (fs/create-temp-dir {:prefix "tabf-"}))
       rt (str tmp "/rt")]
   (try
     (doseq [d ["home" "cfg/segel"]] (fs/create-dirs (fs/path tmp d)))
     (fs/create-dirs rt {:posix-file-permissions "rwx------"})
     (fs/copy (str root "/desktop/configs/segel/init.clj") (str tmp "/cfg/segel/init.clj"))
     (println scenario "seed" seed)
     (let [{:keys [out err]}
           (p/shell {:out :string :err :string :continue true :dir tmp
                     :extra-env {"HOME" (str tmp "/home") "XDG_RUNTIME_DIR" rt "XDG_CONFIG_HOME" (str tmp "/cfg")
                                 "XDG_STATE_HOME" (str tmp "/state") "WAYLAND_DISPLAY" "" "SEGEL_SOCKET" ""
                                 "SGTG2_SOCKET" "" "KAJ_SOCKET" (str rt "/kaj/kaj.sock") "KAJ_BIN" kaj-bin
                                 "RODER_SOCKET" (str tmp "/roder.sock") "SEGEL_NO_AUTOSTART" "1" "KEYLOG_FILE" "/dev/null"
                                 "TAB_FOCUS_TMP" tmp "TAB_FOCUS_SEED" seed}}
                    "timeout" "150" segel-bin "--headless-eval"
                    (str "(do (load-file " (pr-str (str here "/tab_harness.clj")) ")"
                         " (load-file " (pr-str (str here "/tab_" scenario "_scenario.clj")) "))"))
           done (str "TAB-" (str/upper-case scenario) "-E2E")
           ok? (str/includes? out (str done " OK"))]
       (println (str/trim out))
       (when-not (str/includes? out done)
         (println "FAIL the scenario did not finish")
         (println (str/join "\n" (take-last 30 (str/split-lines err)))))
       ok?)
     (finally (fs/delete-tree tmp {:force true})))))

(System/exit (if (every? true? (mapv run! (or (seq *command-line-args*) ["focus" "move"]))) 0 1))
