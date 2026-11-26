#!/usr/bin/env bb
;; desktop/lib/dusk/session.clj: which Hyprland events reach kanata and the
;; which-key panel, and that the scripts it loads stay quiet as libraries.
(require '[babashka.classpath :as cp] '[babashka.fs :as fs] '[clojure.test :refer [deftest is run-tests]])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(cp/add-classpath (str root "/desktop/lib"))
(require '[dusk.session :as s])

(deftest events
  (is (= [[:focus "google-chrome"]] (s/effects "activewindow>>google-chrome,New Tab")))
  (is (= [[:focus ""]] (s/effects "activewindow>>,")) "no window: kanata goes to base")
  (is (= [[:submap "local-chrome-t"]] (s/effects "submap>>local-chrome-t")))
  (is (= [[:submap ""]] (s/effects "submap>>")) "leaving a submap hides the panel")
  (is (= [] (s/effects "workspace>>2")))
  (is (= [] (s/effects "activewindowv2>>55d0")) "the v2 event carries no class"))

(deftest scripts-load-as-libraries
  (doseq [n ["hyprkan" "keyleader" "palette"]]
    (is (= "" (with-out-str (s/load-script! n))) n))
  (is (fn? @(resolve 'hyprkan/focus!)))
  (is (fn? @(resolve 'palette/open!))))

(deftest submap-panel
  ;; This checkout's leader.edn, through keyleader's KEYLEADER_CONFIG.
  (let [shown (atom :none)]
    (s/apply-effect! #(reset! shown %) [:submap "local-chrome-t"])
    (is (= "Alt+Space t" (:title @shown)))
    (is (some #{["n" "New tab"]} (:rows @shown)))
    (s/apply-effect! #(reset! shown %) [:submap "reset"])
    (is (nil? @shown) "a submap that is not a leader menu hides the panel")))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
