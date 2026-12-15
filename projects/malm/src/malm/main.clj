;; The malm command.
;;   malm check FILE              type-check; errors as file:line:col
;;   malm emit FILE               the Zig source
;;   malm run FILE                interpret main (the reference semantics)
;;   malm build FILE [-o OUT] [--mode safe|fast|small]
;;                                compile with Zig (MALM_ZIG or zig on PATH)
(ns malm.main
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as m]))

(def modes {"safe" "ReleaseSafe" "fast" "ReleaseFast" "small" "ReleaseSmall"})

(defn usage []
  (println "usage: malm check|emit|run FILE | malm build FILE [-o OUT] [--mode safe|fast|small]")
  2)

(defn options
  "build's flags as a map, or nil when they are not -o OUT and --mode M pairs."
  [args]
  (when (even? (count args))
    (let [pairs (partition 2 args)]
      (when (and (every? #{"-o" "--mode"} (map first pairs)) (apply distinct? "" (map first pairs)))
        (into {} (map vec pairs))))))

(defn build [file s opts]
  (let [out (get opts "-o" (str/replace file #"\.malm$" ""))
        mode (modes (get opts "--mode" "safe"))
        zig-src (str out ".zig")]
    (if-not mode
      (usage)
      (do (spit zig-src (m/zig s))
          (let [{:keys [exit err]} (apply sh/sh (or (System/getenv "MALM_ZIG") "zig") "build-exe" (str "-O" mode)
                                          (str "-femit-bin=" out)
                                          (concat (when (= mode "ReleaseSmall") ["-fstrip"]) [zig-src]))]
            (if (zero? exit) (do (println out) 0) (do (binding [*out* *err*] (print err)) 1)))))))

(defn -main [& [cmd file & more]]
  (if-not (and file (#{"check" "emit" "run" "build"} cmd)
               (if (= cmd "build") (options more) (empty? more)))
    (usage)
    (let [s (slurp file)]
      (try
        (case cmd
          "check" (do (m/checked s) (println (str file ": ok")) 0)
          "emit" (do (print (m/zig s)) (flush) 0)
          "run" (let [r (m/interpret s)]
                  (if (contains? r :value) (do (println (str (:value r))) 0)
                      (do (binding [*out* *err*] (println (str "malm trap: " (name (:trap r))))) 70)))
          "build" (build file s (options more)))
        (catch clojure.lang.ExceptionInfo x
          (if (:malm/error (ex-data x))
            (do (binding [*out* *err*] (println (m/explain file s x))) 1)
            (throw x)))))))
