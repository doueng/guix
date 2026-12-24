#!/usr/bin/env snabb
;; Alt+W closes the focused window: one Chrome or other window by itself, and from any
;; pane of a Kaj tab the whole Kaj window, every tab and shell of it. A headless segel with the
;; repo's init.clj, a scratch kaj and foot under the other app ids; each round draws its tabs and
;; which window has the keyboard. cmd-w-e2e.bb presses Alt+W in a real Chrome.
;;   snabb desktop/build/kaj/close-window-e2e.bb        CLOSE_WINDOW_SEED=n replays a run
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def here (fs/parent (fs/real-path *file*)))
(def root (str (fs/canonicalize (fs/path here "../../.."))))
(def seed (or (System/getenv "CLOSE_WINDOW_SEED") (str (rand-int 1000000))))
(def segel-bin (or (System/getenv "SEGEL_BIN") (some-> (fs/which "segel") str)))
(def kaj-bin (or (System/getenv "KAJ_BIN") (some-> (fs/which "kaj") str)))

(when-not (and segel-bin kaj-bin (fs/which "foot"))
  (println "FAIL needs segel, kaj and foot on PATH")
  (System/exit 2))

(defn run! []
  (let [tmp (str (fs/create-temp-dir {:prefix "closew-"}))
        rt (str tmp "/rt")]
    (try
      (doseq [d ["home" "cfg/segel"]] (fs/create-dirs (fs/path tmp d)))
      (fs/create-dirs rt {:posix-file-permissions "rwx------"})
      (fs/copy (str root "/desktop/configs/segel/init.clj") (str tmp "/cfg/segel/init.clj"))
      (println "seed" seed)
      (let [{:keys [out err]}
            (p/shell {:out :string :err :string :continue true :dir tmp
                      :extra-env {"HOME" (str tmp "/home") "XDG_RUNTIME_DIR" rt "XDG_CONFIG_HOME" (str tmp "/cfg")
                                  "XDG_STATE_HOME" (str tmp "/state") "WAYLAND_DISPLAY" "" "SEGEL_SOCKET" ""
                                  "SGTG2_SOCKET" "" "KAJ_SOCKET" (str rt "/kaj/kaj.sock") "KAJ_BIN" kaj-bin
                                  "RODER_SOCKET" (str tmp "/roder.sock") "SEGEL_NO_AUTOSTART" "1" "KEYLOG_FILE" "/dev/null"
                                  "CLOSE_WINDOW_TMP" tmp "CLOSE_WINDOW_SEED" seed}}
                     "timeout" "150" segel-bin "--headless-eval"
                     (str "(load-file " (pr-str (str here "/close_window_scenario.clj")) ")"))]
        (println (str/trim out))
        (when-not (str/includes? out "CLOSE-WINDOW-E2E")
          (println "FAIL the scenario did not finish")
          (println (str/join "\n" (take-last 30 (str/split-lines err)))))
        (str/includes? out "CLOSE-WINDOW-E2E OK"))
      (finally (fs/delete-tree tmp {:force true})))))

(System/exit (if (run!) 0 1))
