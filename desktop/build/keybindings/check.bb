#!/usr/bin/env snabb
;; Every keybinding test: the generated reference, the launcher, leader and
;; coach (roder's chords are in desktop/build/roder/check.bb). Tests must not
;; write the real keybinding log. Each runs as from a plain shell, without the
;; Rex or segel variables of the pane that ran make test; the tests set
;; the context they cover themselves.
(load-file (str (babashka.fs/parent *file*) "/../checks/common.clj"))
(require '[checks.common :as c] '[babashka.process :as p] '[clojure.string :as str])

(def env (c/hermetic-env {"KEYLOG_FILE" "/dev/null"
                           ;; This checkout's registries, not the ones ~/.config links to.
                           "KEYGUIDE_CONFIG" "desktop/configs/keybindings/bindings.edn"
                           "KEYLEADER_CONFIG" "desktop/configs/keybindings/leader.edn"}))
(defn step! [& argv]
  (println "==>" (str/join " " argv))
  (let [{:keys [exit]} (apply p/shell {:continue true :env env} argv)]
    (when-not (zero? exit) (System/exit exit))))

(step! "snabb" "desktop/build/keybindings/generate.bb" "--check")
(doseq [t ["test" "leader-test" "review-test" "palette-test" "winhint-test" "usage-test" "chrome-table-test"]]
  (step! "snabb" (str "desktop/build/keybindings/" t ".clj")))
