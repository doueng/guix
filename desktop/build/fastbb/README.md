# fastbb rollout (T256)

fastbb (/home/engstrand/projects/fastbb, T249) replaces Babashka one program
at a time. Both stay installed. Each program gets its runtime from one route
file, so any piece can go back to Babashka at once.

## The switch

- `bb-switch` (modules/engstrand/packages/fastbb.scm) is the profile's `bb`.
  `bin/bb` is `bb.sh`, a dash script that reads the route file and execs
  `bin/bb-real` (Babashka) or `bin/fbb` (fastbb, run through a link named
  `bb`, so ps, earlyoom, obs and stale still see `bb`). The switch takes about
  1 ms.
- `~/.config/fastbb/route` (stowed from desktop/configs/fastbb/route) has
  lines `RUNTIME PATTERN`. The first line whose shell glob matches the
  program's key wins. `default RUNTIME` ends the file. If no line matches,
  the file is missing, or fbb is not there, the program runs on Babashka.
- The key is the script's absolute path (`bb FILE`, `-f FILE` or a shebang).
  For a bb.edn it is `PATH:WHAT`, where WHAT is the task, the `-m`
  namespace, `tasks` or `-e`. For example, `*/desktop/build/bbh/bb.edn:bbh.workflow`
  is wf and `*/desktop/build/bbh/bb.edn:bbh.main` is the super-agent.
- `FBB_ROUTE=bb` or `FBB_ROUTE=fastbb` overrides the file for one process
  and everything it starts. `FBB_ROUTE_DEBUG=1` prints the choice and the
  reason on stderr.
- `%bb` in modules/engstrand/packages/fastbb.scm chooses the package, for
  Home's profile and for cljsh. `bb-switch` routes as above, and
  `babashka` takes fastbb off everywhere.

Programs that name Babashka's store path bypass the switch, and stay on
Babashka: the second-brain wrapper and its system service, and the
builder's system service. cljsh follows `%bb`.

## Rollback

1. One program: add `bb PATTERN` above its `fastbb` line. This takes effect at
   its next start. For a service, restart it (`herd restart NAME`).
2. Everything: put `default bb` as the route file's first line, or set
   `FBB_ROUTE=bb`. This takes effect at once for new processes.
3. Remove fastbb altogether: set `(define-public %bb babashka)` in
   modules/engstrand/packages/fastbb.scm
   and run `make switch`, or run `guix home roll-back`.

Keep Babashka installed (`bb-real`) until every stage has run on fastbb for
a while.

## Stages

| stage | what | how it is routed | state |
|---|---|---|---|
| 1 | short scripts and make tasks: checks (lint, parinfer, affected), wf, stale, rex-restart, updates, rexctl, component tests, keybindings checks, doom doctor, rexmux/quint/pbt/river tasks, ghostty-rex test and verify:quint | route lines under `Stage 1` | on; live after `make switch` |
| 2 | long-running desktop services: view, ext-reload, the obs collector, clipboard-history, taildrop, keyleader, hyprkan, Dusk's runtime, ghostty-rex's attach client, sidecar and relay (its bb.edn tasks) | `fastbb` lines under `Stage 2`; after a change, restart the service | on: view, ext-reload, clipboard-history, taildrop, the obs collector and Dusk's runtime run on fastbb; keyleader and hyprkan on the next key; ghostty-rex's tasks at their next start |
| 3 | cljsh | packages/cljsh.scm runs `exec -a cljsh` on the runtime the route names (`FBB_ROUTE_PRINT`), so Rex still sees cljsh | on: its 51 tests pass on fastbb; a running cljsh keeps its runtime until it restarts |
| 4 | bbh super-agent (Router, Workers, bbh-emacs) | `fastbb` lines under `Stage 4` | on: proven on a scratch stack first (Stage 4: the proof) |

Run each stage's checks under fastbb before you route it:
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
