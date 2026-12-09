;; The Zig projects' performance tools, for when they are needed:
;;   guix shell -L ~/guix/modules -m ~/guix/manifests/zig-perf.scm
;; docs/zig-perf-tooling.html says which answers what. Zig itself and perf
;; and hyperfine come with Home (development.scm). bpftrace is left out: its
;; cereal input fails its tests under GCC 14 on aarch64 (December 2026), and
;; it needs root besides.
(use-modules (gnu packages)
             (guix profiles)
             (engstrand packages zig-perf))

(concatenate-manifests
 (list
  (packages->manifest (list poop samply tracy-tools))
  (specifications->manifest
   '("perf"            ; counters, sampling (perf stat, record, report, annotate)
     "valgrind"        ; cachegrind, callgrind, massif: a simulated cache and exact counts
     "kcachegrind"     ; reads callgrind and cachegrind output
     "massif-visualizer"
     "uftrace"         ; function-entry tracing (-pg builds)
     "llvm"            ; llvm-mca, llvm-objdump, llvm-nm, llvm-size
     "hyperfine"))))
