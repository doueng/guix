#!/usr/bin/env snabb
(ns antigravity-update
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]))

(def repo (-> *file* fs/real-path fs/parent fs/parent fs/parent fs/parent str))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[updates.apply :as ap]
         '[updates.check :as check]
         '[updates.cli :as cli]
         '[updates.pins :as pins])

(let [check? (some #{"--check"} *command-line-args*)
      ctx (cli/make-context repo {:no-build? true})
      pkg (some #(when (= "antigravity-cli" (:name %)) %) (:packages (pins/read-pins (:pins-file ctx))))
      checked (check/check-json-manifest (assoc pkg :source "package" :current (:version pkg)))]
  (when (:error checked)
    (binding [*out* *err*] (println "antigravity-cli check failed:" (:error checked)))
    (System/exit 1))
  (println "antigravity-cli" (:current checked) "->" (:latest checked))
  (cond
    (not (cli/outdated? checked)) (println "up to date")
    check? (System/exit 1)
    :else
    (do (ap/apply-package! ctx checked)
        (println "updated pins.lock; build with make build NAME=home"))))
