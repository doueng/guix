# snabb is bb

`%bb` in `modules/engstrand/packages/snabb.scm` provides `snabb-bb` (`bin/bb` and `bin/snabb` symlinked to `snabb`, compiled for `neoverse_n1` so builds offload to the Neoverse builder).

Babashka remains only for:
- `snabb`'s own oracle tests (`SNABB_ORACLE`, via `(@ (engstrand packages babashka) babashka)`)
- The builder machine (`modules/engstrand/system/{builder,second-brain}.scm`)
