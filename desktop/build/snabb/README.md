# snabb is bb

`%bb` in `modules/engstrand/packages/snabb.scm` provides `snabb-bb` (`bin/bb` and `bin/snabb` symlinked to `snabb`, compiled for `neoverse_n1` so builds offload to the Neoverse builder).

Babashka (`(@ (engstrand packages babashka) babashka)`) remains only for `snabb`'s own oracle tests (`SNABB_ORACLE`).
