(ns usage-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]))
(load-file "desktop/build/keybindings/usage.clj")
(require '[keybindings-usage :as usage] '[keylog])

(def grammar
  (keyleader/validate! (edn/read-string (slurp "desktop/configs/keybindings/leader.edn"))))

(deftest program-ids-are-stable
  (is (= "emacs" (keylog/program-id ".emacs-31.1-rea")) "Linux truncates Guix's Emacs wrapper")
  (is (= "emacs" (keylog/program-id "Emacs")))
  (is (= "neovim" (keylog/program-id "nvim")))
  (is (= "neovim" (keylog/program-id "Neovim")))
  (is (= "winhint" (keylog/program-id "Winhint"))))

(deftest rows-round-trip-with-their-schema
  (let [line (keylog/line "2026-10-26T10:00:00" "forward" "Rex" "Ctrl+l" "Forwarded\tto skal")]
    (is (= "2026-10-26T10:00:00\trex\tCtrl+l\tForwarded to skal\tforward\t2\n" line))
    (is (= {:time "2026-10-26T10:00:00" :program "rex" :keys "Ctrl+l" :effect "Forwarded to skal"
            :kind "forward" :version 2}
           (keylog/parse-line (str/trim-newline line)))))
  (is (thrown? clojure.lang.ExceptionInfo (keylog/line "t" "pressed" "x" "k" "e")))
  (is (nil? (keylog/parse-line "t\tx\tk\te\taction\t3")) "an unknown schema is not guessed at"))

(deftest older-rows-are-skipped-and-counted
  (let [file (str (fs/create-temp-file {:prefix "keylog"}))]
    (try
      (spit file (str "2026-10-21T11:35:03\tHyprland\tCmd+Space\tHerdr leader menu\n"
                      "2026-10-28T09:00:00\thyprland\tAlt+Space\tForwarded to herdr\tforward\t2\n"
                      "2026-10-28T09:00:01\therdr\tCtrl+b Space e\tEdit scrollback\taction\t2\n"
                      "2026-12-05T10:15:26\tdesktop\tCmd+T\tNew tab\taction\t2\n"
                      "garbage\n"))
      (is (= {:rows [{:time "2026-12-05T10:15:26" :program "desktop" :keys "Cmd+T" :effect "New tab" :kind "action" :version 2}]
              :old 3 :unreadable 1}
             (keylog/read-log file))
          "schema 1 rows and rows of Hyprland and Herdr are skipped, not misread")
      (let [r (usage/read-rows file nil nil)
            text (usage/render (usage/report (:rows r) grammar {}) r)]
        (is (str/includes? text "1 rows from 2026-12-05T10:15:26"))
        (is (str/includes? text "older rows skipped 3"))
        (is (str/includes? text "unreadable lines 1")))
      (let [{:keys [out]} (p/shell {:out :string :extra-env {"KEYLOG_FILE" file}} "desktop/bin/keylog")]
        (is (= 2 (count (str/split-lines out))) "keylog lists the current row under its header")
        (is (not (str/includes? out "herdr"))))
      (finally (fs/delete file)))))

(deftest the-shell-writer-writes-schema-2
  (let [file (str (fs/create-temp-file {:prefix "keylog"}))
        add #(apply p/shell {:continue true :out :string :err :string :extra-env {"KEYLOG_FILE" file}}
                    "desktop/bin/keylog" "add" %&)]
    (try
      (is (zero? (:exit (add "cancel" "desktop" "Alt+Space w" "Cancelled by an unbound key"))))
      (is (= 2 (:exit (add "pressed" "desktop" "x" "y"))) "unknown kinds are refused")
      (is (= 2 (:exit (add "action" "Desktop" "x" "y"))) "display names are refused")
      (is (= [{:program "desktop" :keys "Alt+Space w" :effect "Cancelled by an unbound key" :kind "cancel" :version 2}]
             (map #(dissoc (keylog/parse-line %) :time) (fs/read-all-lines file))))
      (finally (fs/delete file)))))

(deftest cost-counts-every-key-pressed
  (is (= 5 (usage/presses "Ctrl+b Space w h")))
  (is (= 3 (usage/presses "CTRL+ALT+0")))
  (is (= "1.91" (format "%.2f" (usage/klm-seconds 2)))))

(defn row [time program keys effect kind]
  {:time time :program program :keys keys :effect effect :kind kind :version 2})

(def rows
  [(row "2026-12-06T09:00:00" "desktop" "Alt+Space" "Desktop leader menu" "leader")
   (row "2026-12-06T09:00:01" "desktop" "Alt+Space w h" "Focus left" "action")
   (row "2026-12-06T09:00:02" "desktop" "Alt+Space" "Desktop leader menu" "leader")
   (row "2026-12-06T09:00:03" "desktop" "Alt+Space w" "Cancelled by an unbound key" "cancel")
   (row "2026-12-06T09:00:04" "desktop" "Cmd+Space" "Desktop leader menu" "leader")
   (row "2026-12-06T09:00:05" "desktop" "Cmd+Space w l" "Focus right window" "action")
   (row "2026-12-06T09:00:07" "emacs" "Space w k" "Focus up" "action")
   (row "2026-12-06T09:00:08" "emacs" "Space w k" "Focus up" "action")
   (row "2026-12-06T09:00:09" "rex" "Ctrl+l" "Forwarded to skal" "forward")])

(deftest bindings-are-matched-to-leader-edn-by-the-leader-they-came-through
  (is (= [:desktop ["w" "l"]] (usage/leader-binding (nth rows 5))))
  (is (= [:doom ["w" "k"]] (usage/leader-binding (nth rows 6))))
  (is (nil? (usage/leader-binding (row "t" "skal" "Space x" "x" "action"))))
  (is (= {[:desktop ["w" "h"]] 1 [:desktop ["w" "l"]] 1 [:doom ["w" "k"]] 2}
         (usage/binding-uses rows))))

(deftest the-report-weights-cost-by-use
  (let [r (usage/report rows grammar {})]
    (is (= {:actions 4 :presses-per-action 3.5} (select-keys (:cost r) [:actions :presses-per-action])))
    (is (= {:keys ["w" "k"] :label "Focus up" :uses 2 :nav "up"} (first (:promote r)))
        "Space w k ran more often than an unused one-key binding")
    (is (= [{:program "desktop" :keys "Cmd+Space" :opens 1 :actions 1 :cancels 0 :cancel-rate 0.0}
            {:program "desktop" :keys "Alt+Space" :opens 2 :actions 1 :cancels 1 :cancel-rate 0.5}]
           (:leaders r)))
    (is (= [[["rex" "skal"] 1]] (:forwards r)))
    (is (str/includes? (usage/render r {}) "Weighted cost: 3.50 presses per action"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
