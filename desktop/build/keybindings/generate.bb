#!/usr/bin/env snabb
(ns generate-leaders
  (:require [clojure.edn :as edn]))
(load-file "desktop/bin/keyleader")
(load-file "desktop/build/keybindings/reference.clj")

(defn outputs [grammar]
  {"desktop/configs/keybindings/reference.html"
   (keybindings-reference/html (keybindings-reference/sources "." grammar))})

(let [grammar (keyleader/validate! (edn/read-string (slurp "desktop/configs/keybindings/leader.edn")))
      check? (= "--check" (first *command-line-args*))
      stale (for [[path content] (outputs grammar)
                  :when (if check?
                          (not= content (try (slurp path) (catch Exception _ nil)))
                          (do (spit path content) false))]
              path)]
  (when (seq stale)
    (binding [*out* *err*]
      (println "Generated keybinding files are stale. Run bb desktop/build/keybindings/generate.bb:")
      (run! println stale))
    (System/exit 1)))
