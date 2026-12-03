# fastbb is bb

fastbb (/home/engstrand/projects/fastbb, T249) replaced Babashka. `bb` on
the laptop is fastbb, and Babashka is on no profile (T256).

- `%bb` in modules/engstrand/packages/fastbb.scm is `fastbb-bb`: `bin/bb`
  and `bin/fbb` are links to fastbb's `fbb`. The link is named bb, so ps,
  earlyoom, obs and stale still see `bb`. Home's profile, the system's and
  cljsh (both its tests and its wrapper) use it.
- fastbb is compiled for `neoverse_n1` (its guix.scm), which the M1 and the
  Neoverse offload builder both run, so packages whose builds run bb, such
  as cljsh's tests, may offload.

Babashka stays in two places, by design:

- fastbb's own checks: Babashka is their oracle (bb's answers are the golden
  ones). check.sh takes `FASTBB_ORACLE`, a real Babashka, such as a
  `guix build -L modules -e '(@ (engstrand packages babashka) babashka)'`.
- The builder machine (modules/engstrand/system/builder.scm and
  system/second-brain.scm), another machine with its own system
  configuration and deploy.

The rollout through a per-program switch (bb-switch, ~/.config/fastbb/route)
and its measurements are in this file's history before T294.
