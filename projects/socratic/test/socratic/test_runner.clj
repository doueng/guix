(ns socratic.test-runner
  (:require [clojure.test :as t]))

(def namespaces
  '[socratic.refs-test socratic.tutor-test socratic.guide-test socratic.sync-property-test socratic.deck-property-test
    socratic.extra-property-test socratic.server-test])

(defn -main [& only]
  (let [nss (if (seq only) (map symbol only) namespaces)]
    (apply require nss)
    (let [{:keys [fail error]} (apply t/run-tests nss)]
      (System/exit (if (zero? (+ fail error)) 0 1)))))
