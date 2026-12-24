# Agent notes

varv, the babashka agent harness: sessions, the super-agent's controller,
Router and Worker plumbing, `wf` workflows, the Inbox website and the phone
app. Its history comes from ~/guix/desktop/build/varv (T359), exported by
`dev/split.bb`.

- Until the cutover, ~/guix is the source of truth: varv runs from there, and
  `snabb dev/split.bb sync` brings varv commits that landed in guix here, moving
  this repo's own commits (vendor/quint, check.sh, dev/, build/) on top. Those
  only add files, so a sync does not conflict. `snabb dev/cutover.bb check | run |
  rollback` switches the running varv to this checkout and back.
- After the cutover, varv runs from this checkout: guix's stow-home links
  `bin/varv`, `bin/wf` and `config/init.clj` into ~/.local/bin and
  ~/.config/varv, and Home's Shepherd services varv-super and varv-host run
  ~/.local/bin/varv. The controller restarts itself on new code once idle
  (`varv.version`).
- The code runs in either layout: the launchers find bb.edn beside bin/ or in
  ../build/varv, and tests find init.clj, the launchers and guix's pieces
  through `varv.hermetic` (varv-dir, guix-dir, init-file, bin-dir).
- What stays in ~/guix: the Shepherd services (modules/engstrand/features/varv.scm),
  policy.edn (desktop/configs/varv), the Cmd+I popup (desktop/bin/varv-popup),
  Tern's package, desktop/lib (resume.clj; VARV_DESKTOP_LIB), rexdrive, and
  the clients obs, stale and pbt. Tests that need those find guix through
  VARV_GUIX, else ~/guix. `build/varv/src` links to src for the installed
  Tern, which looks for varv's source at <bin>/../../build/varv/src.
- State lives in ~/.local/share/bbh and ~/.local/state/bbh (varv/ once
  migrate.bb runs; `varv.sysenv/app-dir`). Never point a test at it.
- Checks: `./check.sh` (parinfer, `snabb test`, the migration test, Quint);
  a step whose inputs match a green run's is skipped as `cached` (keys under
  ~/.cache/varv/check; Quint keys on verify/quint and the vendored checker
  only), and `--fresh` runs everything. `./check.sh --slow` adds the
  property runs and the display and browser e2e suites. `snabb dev/standalone-e2e.bb` runs a whole varv from this checkout on a
  throwaway instance, Router to a landed Worker (spends Claude quota).
- vendor/quint is a copy of ~/guix/desktop/build/quint/src with one change
  (where to find the Guix modules); refresh it from there.
- Landing: super-done! lands a Worker's repo and `advance!` (src/varv/super/workspace.clj)
  then moves the person's default@ onto it: always when empty, under policy
  `:move-working-copy :always` also with edits when the move is conflict-free
  (tried on a `jj duplicate`), otherwise it stays and the thread says so. A
  hand landing in another repo calls advance! the same way.
- Use jj. Write scripts in babashka. Keep Lisp files parinfer-stable. Nothing
  is pushed anywhere: this repo has no remote until the person adds one.
