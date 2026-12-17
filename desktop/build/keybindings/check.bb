#!/usr/bin/env snabb
(load-file (str (babashka.fs/parent *file*) "/../checks/common.clj"))
(require '[checks.common :as c] '[babashka.process :as p] '[clojure.string :as str])

(def env (c/hermetic-env {"KEYLOG_FILE" "/dev/null"
                           "KEYGUIDE_CONFIG" "desktop/configs/keybindings/bindings.edn"
                           "KEYLEADER_CONFIG" "desktop/configs/keybindings/leader.edn"}))
(defn step! [& argv]
  (println "==>" (str/join " " argv))
  (let [{:keys [exit]} (apply p/shell {:continue true :env env} argv)]
    (when-not (zero? exit) (System/exit exit))))

(step! "snabb" "desktop/build/keybindings/generate.bb" "--check")
(doseq [t ["test" "leader-test" "review-test" "palette-test" "winhint-test" "kaj-hints-test" "usage-test" "chrome-table-test"]]
  (step! "snabb" (str "desktop/build/keybindings/" t ".clj")))
