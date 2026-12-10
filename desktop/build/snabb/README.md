# snabb is bb

snabb (/home/engstrand/projects/snabb, T249) replaced Babashka. `snabb` on
the laptop is snabb, and Babashka is on no profile (T256).

- `%bb` in modules/engstrand/packages/snabb.scm is `snabb-bb`: `bin/bb`
  and `bin/snabb` are links to snabb's `snabb`. The link is named bb, so ps,
  earlyoom, obs and stale still see `snabb`. Home's profile, the system's and
  skal (both its tests and its wrapper) use it.
- snabb is compiled for `neoverse_n1` (its guix.scm), which the M1 and the
  Neoverse offload builder both run, so packages whose builds run bb, such
  as skal's tests, may offload.

Babashka stays in two places, by design:

- snabb's own checks: Babashka is their oracle (bb's answers are the golden
  ones). check.sh takes `SNABB_ORACLE`, a real Babashka, such as a
  `guix build -L modules -e '(@ (engstrand packages babashka) babashka)'`.
- The builder machine (modules/engstrand/system/builder.scm and
  system/second-brain.scm), another machine with its own system
  configuration and deploy.

The rollout through a per-program switch (bb-switch, ~/.config/snabb/route)
and its measurements are in this file's history before T294.
