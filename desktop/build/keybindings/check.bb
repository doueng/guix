#!/usr/bin/env bb
;; Every keybinding test: generated binds, Hyprland's config, the launcher,
;; leader and coach (keyway's chords are in desktop/build/keyway/check.bb). Tests
;; must not write the real keybinding log. Each runs as from a plain shell, without the
;; Rex or Hyprland variables of the pane that ran make test; the tests set
;; the context they cover themselves.
(load-file (str (babashka.fs/parent *file*) "/../checks/common.clj"))
(require '[checks.common :as c] '[babashka.process :as p] '[clojure.string :as str])

(def env (c/hermetic-env {"KEYLOG_FILE" "/dev/null"}))
(defn step! [& argv]
  (println "==>" (str/join " " argv))
  (let [{:keys [exit]} (apply p/shell {:continue true :env env} argv)]
    (when-not (zero? exit) (System/exit exit))))

(step! "bb" "desktop/build/keybindings/generate.bb" "--check")
(step! "Hyprland" "--verify-config" "-c" "desktop/configs/hypr/hyprland.lua")
(doseq [t ["test" "leader-test" "review-test" "palette-test" "winhint-test" "usage-test"]]
  (step! "bb" (str "desktop/build/keybindings/" t ".clj")))

