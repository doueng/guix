#!/usr/bin/env snabb
(ns generate-leaders
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]))

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(load-file (str repo "/desktop/bin/keyleader"))
(load-file (str repo "/desktop/build/keybindings/reference.clj"))

(defn outputs [grammar]
  {(str repo "/desktop/configs/keybindings/reference.html")
   (keybindings-reference/html (keybindings-reference/sources repo grammar))})

(let [grammar (keyleader/validate! (edn/read-string (slurp (str repo "/desktop/configs/keybindings/leader.edn"))))
      check? (= "--check" (first *command-line-args*))
      stale (for [[path content] (outputs grammar)
                  :when (if check?
                          (not= content (try (slurp path) (catch Exception _ nil)))
                          (do (spit path content) false))]
              path)]
  (when (seq stale)
    (binding [*out* *err*]
      (println "Generated keybinding files are stale. Run snabb desktop/build/keybindings/generate.bb:")
      (run! println stale))
    (System/exit 1)))
