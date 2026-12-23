#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p])

(def here (str (fs/parent (fs/absolutize *file*))))
(def root (str (fs/parent (fs/parent (fs/parent here)))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[checkouts])
(def roder (str here "/zig-out/bin/roder"))

(defn step [title & cmd]
  (println "==" title)
  (let [{:keys [exit]} (apply p/shell {:continue true :dir here} cmd)]
    (when-not (zero? exit) (System/exit exit))))

(def zig ["guix" "shell" "-L" (str root "/modules") "-e" "(@ (engstrand packages zig) zig-0.17)" "--"])

(checkouts/link-pinned! root "VIRKE_DIR" "virke" (str here "/deps/virke"))

(apply step "build" (concat zig ["zig" "build" "--release=safe"]))
(apply step "unit tests" (concat zig ["zig" "build" "test"]))
(apply step "simulation" (concat zig ["zig" "build" "sim-test"]))
;; The Zig engine.zig wraps is emitted from roder_engine.malm, and the sizes
;; config.zig shares from limits.malm: both must match a fresh emit, and
;; verify/roder_machine.malm's RoderMachine proofs must pass on the small limits.
(apply step "malm proofs and freshness"
       (concat zig ["snabb" (str root "/desktop/build/checks/malm-verify.bb") "--fresh"
                    "src/roder_engine.malm" "-I" "verify/small" "--emit-I" "src/limits"
                    "src/limits/limits.malm"]))
(apply step "malm RoderMachine verification"
       (concat zig ["snabb" (str root "/desktop/build/checks/malm-verify.bb")
                    "verify/roder_machine.malm" "-I" "verify/small" "-I" "src"]))
(apply step "microbenchmarks" (concat zig ["sh" "-c" "cd bench && zig build check-allocations && zig build perf"]))
(step "remap.edn compiles" roder "check" "-c" (str root "/desktop/configs/keybindings/remap.edn"))
(step "chords" "bb" (str here "/chords.bb") roder)
(step "property tests" "snabb" "-cp" "test" "-e"
      "(require 'roder.property-test) (let [{:keys [fail error]} (clojure.test/run-tests 'roder.property-test)] (System/exit (+ fail error)))")
