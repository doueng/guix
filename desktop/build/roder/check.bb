#!/usr/bin/env snabb
;; roder's checks without root: build, unit tests, the microbenchmarks'
;; allocation check and perf gate, the config compiles, its chords come out
;; as written, and the property suite.
(require '[babashka.fs :as fs] '[babashka.process :as p])

(def here (str (fs/parent (fs/absolutize *file*))))
(def root (str (fs/parent (fs/parent (fs/parent here)))))
(def roder (str here "/zig-out/bin/roder"))

(defn step [title & cmd]
  (println "==" title)
  (let [{:keys [exit]} (apply p/shell {:continue true :dir here} cmd)]
    (when-not (zero? exit) (System/exit exit))))

(def zig ["guix" "shell" "-L" (str root "/modules") "-e" "(@ (engstrand packages zig) zig-0.17)" "--"])

(apply step "build" (concat zig ["zig" "build" "--release=safe"]))
(apply step "unit tests" (concat zig ["zig" "build" "test"]))
;; bench/main.zig (its own package) on a P-core: the engine allocates nothing and no case
;; regresses against bench/baseline.json (~1 s). A deliberate change:
;; zig build bench -- --save-baseline.
(apply step "microbenchmarks" (concat zig ["sh" "-c" "cd bench && zig build check-allocations && zig build perf"]))
(step "remap.edn compiles" roder "check" "-c" (str root "/desktop/configs/keybindings/remap.edn"))
(step "chords" "bb" (str here "/chords.bb") roder)
(step "property tests" "snabb" "-cp" "test" "-e"
      "(require 'roder.property-test) (let [{:keys [fail error]} (clojure.test/run-tests 'roder.property-test)] (System/exit (+ fail error)))")
