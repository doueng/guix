(ns keyguide-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.edn :as edn]
            [clojure.string :as str]))
(load-file "desktop/bin/keyguide")
(require '[segel-ipc :as segel])

(def registry
  (keyguide/validate!
   (keyguide/groups (edn/read-string (slurp "desktop/configs/keybindings/bindings.edn")))))

(deftest workspace-digits-expand-to-dispatchers
  (let [workspaces (:entries (second registry))]
    (is (= ["focus" {:workspace 10}] (keyguide/dispatcher (first workspaces))))
    (is (= ["window.move" {:workspace 3}] (keyguide/dispatcher (nth workspaces 13))))
    (is (= ["ALT SHIFT" "3"] (subvec (:bind (nth workspaces 13)) 0 2)))))

(deftest actions-become-segel-forms
  (is (= '(segel.main/focus-dir! :left) (segel/form ["focus" {:direction "left"}])))
  (is (= '(segel.main/switch-workspace! 2) (segel/form ["focus" {:workspace 2}])))
  (is (= '(segel.main/move-to-workspace! 3) (segel/form ["window.move" {:workspace 3}])))
  (is (= '(segel.main/focus! 42) (segel/form ["focus" {:window "address:0x2a"}])))
  (is (= '(segel.main/close-focused!) (segel/form ["window.close"])))
  (is (nil? (segel/form ["window.cycle_next"])) "segel has no such action")
  (is (every? segel/valid? (keep keyguide/dispatcher (mapcat :entries registry)))
      "segel can run every action bindings.edn names"))

(deftest display-and-tips
  (is (= "h  Left   [CTRL+ALT+H]"
         (keyguide/line {:id "h" :label "Left" :bind ["CTRL ALT" "H" ["focus" {:direction "left"}]]})))
  (is (= ["notify-send" "-a" "Keyguide" "-t" "12000" "Search" "Use / instead"]
         (keyguide/argv {:label "Search" :tip "Use / instead"}))))

(deftest reject-ambiguous-and-invalid-entries
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate guide key"
        (keyguide/validate! [{:id "w"} {:id "w"}])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly one action"
        (keyguide/validate! [{:id "w" :entries [{:id "h" :tip "tip" :command ["true"]}]}])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate desktop shortcut"
        (keyguide/validate! [{:id "w" :entries [{:id "h" :bind ["CTRL ALT" "H" ["focus" {:direction "left"}]]}
                                                {:id "j" :bind ["CTRL ALT" "H" ["focus" {:direction "down"}]]}]}])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid desktop binding"
        (keyguide/validate! [{:id "w" :entries [{:id "h" :bind ["CTRL ALT" "H" "movefocus" "l"]}]}]))
      "the old dispatcher strings are rejected"))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
