;; snabb test: every gate of check.sh that runs in snabb, fast ones first.
;; malm.scratch first: the others then find a temp directory of this run's own.
(require 'malm.scratch)
(require 'malm.read-test 'malm.surface-test 'malm.errors-test 'malm.cli-test 'malm.module-test 'malm.examples-test 'malm.verify-test 'malm.rattle-features-test 'malm.m4-test 'malm.verify-diff-test 'malm.p1-test 'malm.quint-export-test 'malm.gates-test 'malm.hotswap-test 'malm.glsl-test 'malm.snabb-bridge-test 'malm.site-test 'malm.diff-test)

(let [results [(malm.read-test/-main)
               (malm.surface-test/-main)
               (malm.errors-test/-main)
               (malm.cli-test/-main)
               (malm.module-test/-main)
               (malm.examples-test/-main)
               (malm.verify-test/-main)
               (malm.rattle-features-test/-main)
               (malm.m4-test/-main)
               (malm.verify-diff-test/-main)
               (malm.p1-test/-main)
               (malm.quint-export-test/-main)
               (malm.gates-test/-main)
               (malm.hotswap-test/-main)
               (malm.glsl-test/-main)
               (malm.snabb-bridge-test/-main)
               (malm.site-test/-main)
               (malm.diff-test/-main)]]
  (System/exit (if (every? true? results) 0 1)))
