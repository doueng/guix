;; Each examples/*.malm names its result on the first line (Expect: 42, or
;; Expect: trap overflow); the interpreter and the ReleaseSafe binary give it.
(ns malm.examples-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [malm.core :as m]
            [malm.zig :as z]))

(defn expected [s]
  (let [[_ e] (re-find #"Expect: (.*)" s)]
    (if-let [[_ k] (re-matches #"trap (.*)" e)] {:trap (keyword k)} {:value e})))

(defn -main []
  (let [bad (for [f (sort (map str (fs/glob "examples" "*.malm")))
                  :let [s (slurp f)
                        want (expected s)
                        interp (let [r (m/interpret s)] (if (:trap r) r {:value (str (:value r))}))
                        {:keys [bin error]} (z/build! (m/zig s) (str "example-" (fs/strip-ext (fs/file-name f))) "ReleaseSafe")
                        native (if error {:zig-error error} (z/outcome bin))]
                  :when (not= want interp native)]
              (str "  " f ": want " want ", interpreter " interp ", native " native))]
    (if (seq bad)
      (do (println "FAIL examples:") (run! println bad) false)
      (do (println (str "ok   examples: " (count (fs/glob "examples" "*.malm")) " files")) true))))
