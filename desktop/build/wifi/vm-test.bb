#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[vm-accel :as va])

(def log (or (first *command-line-args*) (str (fs/create-temp-dir {:prefix "wifi-vm-"}) "/console.log")))
(def accel (va/local-accel {:smp 4}))
(def script (str/trim (:out (p/shell {:out :string} "guix" "system" "vm" "--no-graphic" "-L" (str root "/modules")
                                     (str "--expose=" root "=/repo") (str root "/desktop/build/wifi/vm.scm")))))
(println "console:" log)
(println "accel:  " (:mode accel) (or (:cpulist accel) "all-cpus"))

(let [cmd (vec (concat (:prefix accel)
                       ["timeout" "1500" script "-M" "virt"]
                       (:args accel)
                       ["-m" "1536" "-nic" "none"]))
      vm (p/process cmd {:in "" :err :out})
      done (with-open [out (java.io.BufferedReader. (java.io.InputStreamReader. (:out vm)))
                       w (clojure.java.io/writer log)]
             (loop []
               (when-let [line (.readLine out)]
                 (.write w (str line "\n")) (.flush w)
                 (if-let [[_ text] (re-find #"WIFI-VM (.*)" line)]
                   (do (println (str/trim text))
                       (or (second (re-find #"^DONE (\d+)" text)) (recur)))
                   (recur)))))]
  (p/destroy-tree vm)
  (System/exit (if (= "0" done) 0 1)))
