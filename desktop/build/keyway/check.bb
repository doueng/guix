#!/usr/bin/env bb
;; keyway's checks without root: build, unit tests, the config compiles, the
;; differential test against kanata's simulator, and the property suite.
;; FAST=1 runs 200 random sequences instead of 1000.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def root (str (fs/parent (fs/parent (fs/parent here)))))
(def keyway (str here "/zig-out/bin/keyway"))

(defn step [title & cmd]
  (println "==" title)
  (let [{:keys [exit]} (apply p/shell {:continue true :dir here} cmd)]
    (when-not (zero? exit) (System/exit exit))))

(step "build" "guix" "shell" "zig@0.15" "--" "zig" "build" "--release=safe")
(step "unit tests" "guix" "shell" "zig@0.15" "--" "zig" "build" "test")
(step "remap.edn compiles" keyway "check" "-c" (str root "/desktop/configs/keybindings/remap.edn"))
(let [[sim libdir] (str/split (str/trim (:out (p/sh {:dir root} "bb" "desktop/build/keybindings/kanata-check.bb" "--sim"))) #" ")]
  (when-not (and sim (fs/exists? sim)) (println "kanata's simulator did not build") (System/exit 1))
  (println "== differential test against kanata-sim")
  (let [{:keys [exit]} (p/shell {:continue true :extra-env {"LD_LIBRARY_PATH" libdir}}
                                "bb" (str here "/diff.bb") keyway sim (if (System/getenv "FAST") "200" "1000"))]
    (when-not (zero? exit) (System/exit exit))))
(step "property tests" "bb" "-cp" "test" "-e"
      "(require 'keyway.property-test) (let [{:keys [fail error]} (clojure.test/run-tests 'keyway.property-test)] (System/exit (+ fail error)))")
