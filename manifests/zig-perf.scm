;; bpftrace omitted: its cereal dependency fails tests under GCC 14 on aarch64.
(use-modules (gnu packages)
             (guix profiles)
             (engstrand packages zig-perf))

(concatenate-manifests
 (list
  (packages->manifest (list poop samply tracy-tools))
  (specifications->manifest
   '("perf"
     "valgrind"
     "kcachegrind"
     "massif-visualizer"
     "uftrace"
     "llvm"
     "hyperfine"))))
