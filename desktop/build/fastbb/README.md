# fastbb rollout (T256)

fastbb (/home/engstrand/projects/fastbb, T249) replaced Babashka one program
at a time, through a switch, and then altogether. Babashka is now off the
laptop's profiles: `bb` is fastbb.

## Now: bb is fastbb (stage 5)

- `%bb` in modules/engstrand/packages/fastbb.scm is `fastbb-bb`: `bin/bb`
  and `bin/fbb` are links to fastbb's `fbb`. The link is named bb, so ps,
  earlyoom, obs and stale still see `bb`. Home's profile, the system's and
  cljsh's package tests use it; its wrapper runs Babashka (below).
- `~/.config/fastbb/route` and `FBB_ROUTE` do nothing with `fastbb-bb`.
  They work again if `%bb` goes back to `bb-switch` (rollback, step 1).
- fastbb is compiled for `neoverse_n1` (its guix.scm), which the M1 and the
  Neoverse offload builder both run, so packages whose builds run bb, such
  as cljsh's tests, may offload.

Still on Babashka, by design:

- The builder machine (modules/engstrand/system/builder.scm and
  system/second-brain.scm): another machine, with its own system
  configuration, whose prebuild and second-brain services name Babashka's
  store path. fastbb runs there (an offloaded derivation ran fbb on its
  Neoverse N1), but its services were not moved: that is a change to the
  builder, deployed on the builder.
- cljsh's command (modules/engstrand/packages/cljsh.scm, `%cljsh-bb`):
  interactive cljsh needs JLine's line editor, and fastbb's JLine is a dumb
  line reader, so `cljsh` died at start with `Unable to resolve symbol:
  Parser$ParseContext/ACCEPT_LINE` (T252). Its tests still run on fastbb.
- fastbb's own checks: Babashka is their oracle (bb's answers are the golden
  ones). check.sh sets `FASTBB_ORACLE` to `bb-real` when installed, else to a
  `guix build` of `(engstrand packages babashka)`, which no profile holds.

## Rollback

1. Per program: set `(define-public %bb bb-switch)` in
   modules/engstrand/packages/fastbb.scm and run `make switch`. bb is then
   the switch again: `bin/bb` (desktop/build/fastbb/bb.sh, a dash script)
   reads the route file and execs `bin/bb-real` (Babashka) or fastbb. The
   key is the script's absolute path (`bb FILE`, `-f FILE`, a shebang), or
   for a bb.edn `PATH:WHAT`, WHAT being the task, the `-m` namespace, `tasks`
   or `-e`. A `bb PATTERN` line above a program's `fastbb` line sends it
   back at its next start; `FBB_ROUTE=bb` or `default bb` first sends all.
   `FBB_ROUTE_DEBUG=1` prints the choice.
2. Babashka alone: `(define-public %bb babashka)` and `make switch`.
3. At once, without a build: `guix home roll-back` (and `sudo guix system
   roll-back` for the system profile's bb) returns to the generation before
   stage 5, which has the switch.

## Stages

| stage | what | how it is routed | state |
|---|---|---|---|
| 1 | short scripts and make tasks: checks (lint, parinfer, affected), wf, stale, rex-restart, updates, rexctl, component tests, keybindings checks, doom doctor, rexmux/quint/pbt/river tasks, ghostty-rex test and verify:quint | route lines under `Stage 1` | on; live after `make switch` |
| 2 | long-running desktop services: view, ext-reload, the obs collector, clipboard-history, taildrop, keyleader, hyprkan, Dusk's runtime, ghostty-rex's attach client, sidecar and relay (its bb.edn tasks) | `fastbb` lines under `Stage 2`; after a change, restart the service | on: view, ext-reload, clipboard-history, taildrop, the obs collector and Dusk's runtime run on fastbb; keyleader and hyprkan on the next key; ghostty-rex's tasks at their next start |
| 3 | cljsh | packages/cljsh.scm runs `exec -a cljsh` on the runtime the route names (`FBB_ROUTE_PRINT`), so Rex still sees cljsh | on: its 51 tests pass on fastbb; a running cljsh keeps its runtime until it restarts |
| 4 | bbh super-agent (Router, Workers, bbh-emacs) | `fastbb` lines under `Stage 4` | on: proven on a scratch stack first (Stage 4: the proof) |
| 5 | everything: Babashka off the profiles | `%bb` is `fastbb-bb` | on after `make switch` (W361) |

Run each stage's checks under fastbb before you route it (these need the switch, since they compare through it):
`bb desktop/build/fastbb/survey.bb --runtime both` runs every bb check of
checks.edn on both runtimes and compares the exits.
`bb desktop/build/fastbb/measure.bb STAGE` records startup and peak memory
through the switch. `measure.bb idle` gives the private memory of the
running bb processes.

## Stage 1 measurements

Median of 10 runs through the switch, with peak RSS:

| command | Babashka | fastbb |
|---|---|---|
| bb -e nil | 9.3 ms, 58 MB | 1.0 ms, 3 MB |
| wf status | 69 ms, 113 MB | 2.0 ms, 53 MB |
| stale --help | 481 ms, 95 MB | 466 ms, 37 MB |
| rexctl --help | 21 ms, 72 MB | 9.8 ms, 20 MB |
| checks affected (list) | 52 ms, 85 MB | 119 ms, 139 MB (slower) |
| parinfer check, every file | 3.8 s, 155 MB | 2.1 s, 71 MB |
| make lint (lint.bb) | 28.5 s, 1610 MB | 29.5 s, 1146 MB |

make lint's time goes to Guix and Chrome builds, not to bb.

Stage 2, one service idle (ext-reload's hub, 3 s after start): Babashka
77 MB RSS, 26 MB private dirty; fastbb 36 MB RSS, 8 MB private dirty. The
rest of fastbb's RSS is its namespace image, clean file pages that every
fastbb process shares.

hyprkan layer, run on each key: Babashka 13.0 ms, 67 MB; fastbb 2.2 ms,
9 MB.

## Gaps

fastbb runs bbh's whole suite: 385 tests, 0 failures, twice in a row on the
packaged binary (fastbb xnmnnvrz, check.sh FAST: effects 209/209). The fixes
since stage 1, each with a corpus case that fails on the build before it:
closed streams and descriptors throw as Java's, a reused descriptor number
no longer serves a stopped controller's successor, user.home is the passwd
home, SCI vars print as `#'user/x`, GZIP and Deflater through zlib, large
files read through their descriptor, nREPL evals queue per session so an
interrupt is answered, and the main script's `*file*` is absolute (view,
ext-reload, clipboard-history, taildrop, keyleader and 11 more scripts did
nothing and exited 0 when run by a relative path).

Not in fastbb's tasks: `:parallel`, `:enter` and `:leave`, `:extra-deps`
and the `clojure` task. No bb.edn here uses them. No program here loads a
pod or uses `:deps`.

## Stage 4: the proof

On a scratch stack (desktop/build/bbh/test/scratch-stack.bb with
FBB_ROUTE=fastbb; a Worker runs it with the bbh shims dir off PATH, since
the emacsclient shim refuses the stack's daemon by name), the controller,
Router, Workers, their REPLs and the bbh command all ran on fastbb:

- 22 Workers over 50 minutes, two drivers at once for the second half, all
  done: REPL helpers, jobs, explainer!, wf attest, super-done!, and 8
  ask, reply and super-answered! cycles. One start, sent while the
  controller was down, was refused, as it should be. The controller was stopped and
  started mid-run, and exited by itself when its source changed (T218's
  graceful restart), with Workers going on afterwards.
- The Router's SCI sandbox: `(def x 41)`, `(inc x)` gives 42, `#'x`
  prints `#'user/x`.
- Event log: a backup of the live super.db (41,078 events, 257 threads)
  replays to byte-identical state on both runtimes, from the snapshot
  (fastbb 33 ms, Babashka 68 ms) and as a full fold (1.5 s each).
- bbh's suite on fastbb: 0 failures in 9 of 10 runs; one run had a
  failure that did not come back and was not captured. Babashka had a
  failure of its own in one run (limits_property_test).
- A second controller on the same directory is refused by the lock.

| | Babashka | fastbb |
|---|---|---|
| bbh super --help | 113 ms | 8.7 ms |
| bbh super health | 125 ms | 9.5 ms |
| controller RSS | 50 MB + 21 MB swap (-Xmx128m) | 87 to 104 MB, steady |
| Router RSS | 29 MB + 13 MB swap | 24 to 35 MB |

fastbb ignores `-Xmx`, so bin/bbh's heap caps do not bound it. The
controller held at about 100 MB through the soak without growing.

Found on the way, on both runtimes: the controller's Emacs sweep never ran
(`Invalid function: "super-W160"`, 6628 times in the live log), because
bbh.super.emacs passed a list unquoted. It is quoted now.

Live switch: the route's Stage 4 lines are `fastbb`. A running process keeps
its runtime. The controller restarts onto fastbb the next time bbh's source
changes while it is idle. The Router restarts when idle after
~/.local/share/bbh/super/restart-router. Workers move at their next session.
To send it back: `bb` lines above them, then `herd restart bbh-super`.
