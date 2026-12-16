;; The malm command.
;;   malm check FILE              type-check; errors as file:line:col
;;   malm emit FILE               the Zig source
;;   malm emit-module FILE [-o OUT]
;;                                a Zig module of FILE's structs (pub, with
;;                                their :defaults and :methods) and functions
;;   malm run FILE                interpret main (the reference semantics)
;;   malm verify FILE             prove contracts & trap-freedom with Z3 (SMT)
;;   malm pbt FILE                auto-derived PBT + Z3 reach solving
;;   malm quint FILE              export defmachine to Quint (.qnt) and check it
;;   malm build FILE [-o OUT] [--mode safe|fast|small]
;;                                compile with Zig (MALM_ZIG or zig on PATH)
(ns malm.main
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as m]
            [malm.pbt :as pbt]
            [malm.quint :as q]
            [malm.smt :as smt]))

(def modes {"safe" "ReleaseSafe" "fast" "ReleaseFast" "small" "ReleaseSmall"})

(defn usage []
  (println "usage: malm check|emit|run|verify|pbt|quint FILE | malm build FILE [-o OUT] [--mode safe|fast|small] | malm emit-module FILE [-o OUT]")
  2)

(defn options
  "build's flags as a map, or nil when they are not -o OUT and --mode M pairs."
  [args]
  (when (even? (count args))
    (let [pairs (partition 2 args)]
      (when (and (every? #{"-o" "--mode"} (map first pairs)) (apply distinct? "" (map first pairs)))
        (into {} (map vec pairs))))))

(defn fs-name
  "The file name, without the directories: a generated file names its source
  the same from a checkout or a build sandbox."
  [file]
  (last (str/split file #"/")))

(defn file-dir [file] (str (or (fs/parent file) ".")))

(defn build [file s opts]
  (let [out (get opts "-o" (str/replace file #"\.malm$" ""))
        mode (modes (get opts "--mode" "safe"))
        zig-src (str out ".zig")]
    (if-not mode
      (usage)
      (do (spit zig-src (m/zig s (file-dir file)))
          (let [{:keys [exit err]} (apply sh/sh (or (System/getenv "MALM_ZIG") "zig") "build-exe" (str "-O" mode)
                                          (str "-femit-bin=" out)
                                          (concat (when (= mode "ReleaseSmall") ["-fstrip"]) [zig-src]))]
            (if (zero? exit) (do (println out) 0) (do (binding [*out* *err*] (print err)) 1)))))))

(defn run-verify [s dir]
  (let [chk (m/checked-library s dir)
        rs (smt/verify-program chk)]
    (doseq [{:keys [fn status ms checks args replay reason slice-max]} rs]
      (case status
        :proved (println (format "PROVED  %-22s (%d checks, %.1f ms%s)" fn checks ms
                                 (if slice-max (str ", slices up to " slice-max) "")))
        :counterexample (println (format "FAILED  %-22s counterexample %s -> %s (%.1f ms)" fn (pr-str args) (pr-str replay) ms))
        :skipped (println (format "SKIPPED %-22s (%s)" fn reason))
        (println (format "UNKNOWN %-22s (%s, %.1f ms)" fn reason ms))))
    (doseq [g (:generics chk) f (:fns g)]
      (println (format "SKIPPED %-22s (a generic's defns are not encoded for Z3 yet: not proved)" (str (:name g) "/" (:name f)))))
    (if (some #(= :counterexample (:status %)) rs) 1 0)))

(defn run-pbt [s dir]
  (let [chk (m/checked-library s dir)
        rs (mapv #(pbt/test-fn chk (:name %) {:trials 100 :solve-reach? true}) (:fns chk))]
    (doseq [{:keys [fn pass? tested reached total-reach smt-witnesses unreachable fail]} rs]
      (if pass?
        (println (format "PASS    %-22s (%d tested, reach %d/%d%s)"
                         fn tested reached total-reach
                         (if (seq smt-witnesses) (str ", smt-solved " (count smt-witnesses)) "")))
        (println (format "FAIL    %-22s %s" fn (pr-str fail))))
      (when (seq unreachable)
        (println (format "  WARN  %-22s unreachable :reach indices %s" fn (pr-str unreachable)))))
    (if (every? :pass? rs) 0 1)))

(defn run-quint [s dir]
  (let [chk (m/checked s dir)]
    (if (empty? (:machines chk))
      (do (println "no defmachine in file") 1)
      (let [rs (mapv (fn [mach]
                       (let [qr (q/run-quint chk {:machine mach :samples 1000 :steps 20})
                             sr (q/verify-machine-smt chk {:machine mach})
                             pr (q/test-machine-pbt chk {:machine mach :trials 100 :max-steps 20})]
                         (println (format "MACHINE %-20s quint:%s smt-inductive:%s pbt:%s (%s)"
                                          (:name mach)
                                          (if (:ok? qr) "OK" (str "FAIL(" (name (:stage qr)) ")"))
                                          (if (:proved? sr) "PROVED" "FAIL")
                                          (if (:pass? pr) "PASS" "FAIL")
                                          (:qnt qr)))
                         (when-not (:ok? qr) (println (:err qr) (:out qr)))
                         (and (:ok? qr) (:proved? sr) (:pass? pr))))
                     (:machines chk))]
        (if (every? true? rs) 0 1)))))

(defn -main [& [cmd file & more]]
  (if-not (and file (#{"check" "emit" "run" "verify" "pbt" "quint" "build" "emit-module"} cmd)
               (case cmd
                 "build" (options more)
                 "emit-module" (or (empty? more) (= ["-o"] (butlast more)))
                 (empty? more)))
    (usage)
    (let [s (slurp file)
          dir (file-dir file)]
      (try
        (case cmd
          "check" (do (m/checked s dir) (println (str file ": ok")) 0)
          "emit" (do (print (m/zig s dir)) (flush) 0)
          "emit-module" (let [z (m/zig-module s (fs-name file) dir)]
                          (if-let [out (second more)] (spit out z) (do (print z) (flush)))
                          0)
          "run" (let [r (m/interpret s dir)]
                  (if (contains? r :value) (do (println (str (:value r))) 0)
                      (do (binding [*out* *err*] (println (str "malm trap: " (name (:trap r))))) 70)))
          "verify" (run-verify s dir)
          "pbt" (run-pbt s dir)
          "quint" (run-quint s dir)
          "build" (build file s (options more)))
        (catch clojure.lang.ExceptionInfo x
          (if (:malm/error (ex-data x))
            (do (binding [*out* *err*] (println (m/explain file s x))) 1)
            (throw x)))))))
