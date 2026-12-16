;; The malm command's argument handling: anything but the usage line's
;; shapes gets the usage message and exit 2, never a host exception (T500:
;; 'malm build f.malm --mode' threw).
(ns malm.cli-test
  (:require [clojure.string :as str]
            [malm.main :as main]))

(def bad-args
  [[] ["run"] ["frob" "f.malm"] ["build" "f.malm" "--mode"] ["build" "f.malm" "-o"]
   ["build" "f.malm" "--opt" "x"] ["build" "f.malm" "-o" "a" "-o" "b"] ["run" "f.malm" "extra"]
   ["build" "f.malm" "--mode" "turbo"] ["emit-module" "f.malm" "-o"]
   ["emit-module" "f.malm" "extra"] ["emit-module" "f.malm" "-x" "out"]])

(defn -main []
  (let [f (str (System/getProperty "java.io.tmpdir") "/malm-cli-test.malm")
        _ (spit f "(defn ^i32 main [] 1i32)")
        bad (for [args bad-args
                  :let [args (mapv #(if (= % "f.malm") f %) args)
                        [code out] (try (let [o (java.io.StringWriter.)
                                              c (binding [*out* o] (apply main/-main args))]
                                          [c (str o)])
                                        (catch Exception x [:threw (str x)]))]
                  :when (not (and (= 2 code) (str/starts-with? out "usage:")))]
              (str "  malm " (str/join " " args) " gave " code " " (pr-str out)))]
    (if (seq bad)
      (do (println "FAIL cli:") (run! println bad) false)
      (do (println (str "ok   cli: " (count bad-args) " bad argument lists")) true))))
