#!/usr/bin/env bb
;; keyway's checks without root: build, unit tests, the config compiles, its
;; chords come out as written, and the property suite.
(require '[babashka.fs :as fs] '[babashka.process :as p])

(def here (str (fs/parent (fs/absolutize *file*))))
(def root (str (fs/parent (fs/parent (fs/parent here)))))
(def keyway (str here "/zig-out/bin/keyway"))

(defn step [title & cmd]
  (println "==" title)
  (let [{:keys [exit]} (apply p/shell {:continue true :dir here} cmd)]
    (when-not (zero? exit) (System/exit exit))))

(def zig ["guix" "shell" "-L" (str root "/modules") "-e" "(@ (engstrand packages zig) zig-0.17)" "--"])

(apply step "build" (concat zig ["zig" "build" "--release=safe"]))
(apply step "unit tests" (concat zig ["zig" "build" "test"]))
(step "remap.edn compiles" keyway "check" "-c" (str root "/desktop/configs/keybindings/remap.edn"))
(step "chords" "bb" (str here "/chords.bb") keyway)
(step "property tests" "bb" "-cp" "test" "-e"
      "(require 'keyway.property-test) (let [{:keys [fail error]} (clojure.test/run-tests 'keyway.property-test)] (System/exit (+ fail error)))")
