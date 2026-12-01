(ns socratic.spec
  "defspec for runtimes whose test.check lacks clojure-test: a deftest that
  runs quick-check and reports the shrunk failure and its seed."
  (:require [clojure.test :as t]
            [clojure.test.check :as tc]))

(defmacro defspec [name n property]
  `(t/deftest ~name
     (let [r# (tc/quick-check ~n ~property)]
       (t/is (true? (:pass? r#))
             (str "seed " (:seed r#) ", smallest failing input: " (pr-str (get-in r# [:shrunk :smallest])))))))
