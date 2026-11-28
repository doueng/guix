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
| 2 | long-running desktop services: view, ext-reload, the obs collector, clipboard-history, taildrop, keyleader, hyprkan, Dusk's runtime, ghostty-rex's attach client, sidecar and relay (its bb.edn tasks) | commented `fastbb` lines under `Stage 2`; uncomment, then restart the service | ready: their tests pass on fastbb. The end-to-end checks that need headless Chrome or a nested Hyprland fail the same way on Babashka on this machine today |
| 3 | cljsh | packages/cljsh.scm runs `exec -a cljsh` on the runtime the route names (`FBB_ROUTE_PRINT`), so Rex still sees cljsh | ready: its 51 tests pass on fastbb |
| 4 | bbh super-agent (Router, Workers, bbh-emacs) | `bb` lines under `Stage 4` keep it on Babashka | not yet: see Gaps. Then prove it on a throwaway instance (its SCI sandbox, nREPL and event log), ask the person, and use T218's graceful restart |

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

## Gaps

Fixed in fastbb (commit lnsxvnzu in /home/engstrand/projects/fastbb, each
with a corpus case that fails on the build before it; `check.sh`: all gates
hold, effects 200/200):

- bb.edn tasks (`bb TASK`, run, tasks, shell, exec, :requires, :init,
  :depends, current-task), --version, `-X` flags, `-Dkey=value`,
  :babashka/exit
- `format` `%n$`, BigInteger(signum, byte[]) past 127 bits,
  String.startsWith with an offset, java.util.Random as Java's
- RandomAccessFile and DataInputStream readFully, CRC32, Charset.newDecoder
  with CodingErrorAction and MalformedInputException,
  LineNumberingPushbackReader line and column
- FileChannel lock and tryLock (fcntl record locks, so Babashka and fastbb
  processes exclude each other; wf, bbh super and ghostty-rex use them)
- http-kit server WebSockets (ext-reload's hub)
- processes: a pump waits for a free slot; exited children are reaped as
  the JVM's reaper does, so there are no zombies; two waiters on one
  Process. ServerSocket.accept: a closed socket throws, and a fiber woken
  for a connection another fiber took waits again instead of blocking all
  of them
- malformed UTF-8 decodes to U+FFFD

Not in fastbb's tasks: `:parallel`, `:enter` and `:leave`, `:extra-deps`
and the `clojure` task. No bb.edn here uses them. No program here loads a
pod or uses `:deps`.

Open, which blocks stage 4: bbh's own suite on fastbb has 10 failures and 5
errors out of 380 tests (survey: `PATH=<dir with fbb as bb>:$PATH bb test`
in desktop/build/bbh).

- SCI sandbox: a var defined in a Router session prints as
  `#'sci.c1.user/x`, not `#'user/x`
- an unresolved symbol's similar-names hint throws a NullPointerException
- job-wait does not move the evaluation's deadline
- an interrupt does not kill a running sh's detached command
- the nREPL server does not log `did not speak nREPL` for an HTTP request
- LLM streams: a cancelled or broken stream is not an IOException, and
  `InputStreamReader` lacks a constructor codex uses
- bbh web: a doc larger than the heap fails (`Array allocation too large`)

skill-diet's adapter test starts a bbh session, so it moves with stage 4.
