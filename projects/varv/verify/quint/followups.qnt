// -*- mode: quint; -*-
// The follow-up lifecycle of varv super (T495), from src/varv/super/model.clj:
// a running Worker files follow-ups (decide* :file-followup!) or names them
// when it finishes (decide* :finish-worker!, finish-followups!); the person
// or the Router acting for one of their messages dismisses or defers them
// (decide* :triage-followups!) or accepts them by starting the Worker that
// takes them (decide* :start-worker! :accepts); a deferred one is due again
// when its date comes (followup-due?) or when the thread it waits for has a
// Worker finish (fold* :worker-finished). Archiving and compaction leave them
// alone. Needs you is every follow-up that is proposed or due
// (untriaged?), and its thread shows in the Follow-ups section, ahead of
// Archived (section-in).
module followups {
  const Items: Set[int]     // follow-ups that may be filed
  const Threads: Set[int]   // threads; 1 is where the first Worker runs
  const MaxDay: int         // how far the clock moves

  type FState = Unfiled | Proposed | Deferred | Accepted | Dismissed
  type WState = Idle | Running | Finished
  // Who took the last step, so a rule can say only the person triages.
  type Actor = Nobody | Worker | Person | Controller | Clock | Refused
  type Section = NeedsYou | Archived | Other

  var fs: int -> FState
  var fthread: int -> int    // the thread a follow-up came from (0 before it is filed)
  var after: int -> int      // deferred until this thread's Worker finishes (0: not so)
  var untilDay: int -> int   // deferred until this day (0: not so)
  var due: int -> bool       // the thread it waited for had a Worker finish
  var into: int -> int       // the thread whose Worker took it (0: none)
  var wst: int -> WState     // each thread's latest Worker
  var archived: int -> bool
  var today: int
  var actor: Actor

  pure val open = Set(Proposed, Deferred)
  pure val settled = Set(Accepted, Dismissed)

  // model/untriaged?: proposed, or deferred and due.
  def untriaged(i: int): bool =
    fs.get(i) == Proposed or
    (fs.get(i) == Deferred and (due.get(i) or (untilDay.get(i) > 0 and untilDay.get(i) <= today)))
  val needsYou = Items.filter(i => untriaged(i))
  // model/section-in, for what follow-ups decide: Follow-ups before Archived.
  def section(t: int): Section =
    if (Items.exists(i => fthread.get(i) == t and untriaged(i))) NeedsYou
    else if (archived.get(t)) Archived
    else Other

  action init = all {
    fs' = Items.mapBy(_ => Unfiled), fthread' = Items.mapBy(_ => 0), after' = Items.mapBy(_ => 0),
    untilDay' = Items.mapBy(_ => 0), due' = Items.mapBy(_ => false), into' = Items.mapBy(_ => 0),
    wst' = Threads.mapBy(_ => Idle), archived' = Threads.mapBy(_ => false), today' = 0, actor' = Nobody,
  }

  action keepItems = all { fs' = fs, fthread' = fthread, after' = after, untilDay' = untilDay, due' = due, into' = into }

  // start-worker! then worker-running!: the Router or the person starts a
  // Worker; it reopens an archived thread (clearing).
  action startWorker(t: int): bool = all {
    wst.get(t) != Running,
    wst' = wst.set(t, Running), archived' = archived.set(t, false),
    keepItems, today' = today, actor' = Person,
  }

  // super-followup!: only the thread's running Worker files on it.
  action fileItem(t: int, i: int): bool = all {
    wst.get(t) == Running, fs.get(i) == Unfiled,
    fs' = fs.set(i, Proposed), fthread' = fthread.set(i, t),
    after' = after, untilDay' = untilDay, due' = due, into' = into,
    wst' = wst, archived' = archived, today' = today, actor' = Worker,
  }

  // fold* :worker-finished: what waited for T's Worker is due.
  def dueAfter(t: int, d: int -> bool): int -> bool =
    Items.mapBy(i => d.get(i) or (fs.get(i) == Deferred and after.get(i) == t))

  // super-done! / super-failed! with :followups S, filed in the same commit.
  action finish(t: int, S: Set[int]): bool = all {
    wst.get(t) == Running, S.forall(i => fs.get(i) == Unfiled),
    fs' = Items.mapBy(i => if (S.contains(i)) Proposed else fs.get(i)),
    fthread' = Items.mapBy(i => if (S.contains(i)) t else fthread.get(i)),
    due' = dueAfter(t, due),
    after' = after, untilDay' = untilDay, into' = into,
    wst' = wst.set(t, Finished), archived' = archived, today' = today, actor' = Worker,
  }

  // A Worker's finish without :followups is refused: nothing changes.
  action finishUnlisted(t: int): bool = all {
    wst.get(t) == Running,
    keepItems, wst' = wst, archived' = archived, today' = today, actor' = Refused,
  }

  // cancel! then cancel-delivered!: a cancelled Worker files nothing.
  action cancel(t: int): bool = all {
    wst.get(t) == Running,
    due' = dueAfter(t, due),
    fs' = fs, fthread' = fthread, after' = after, untilDay' = untilDay, into' = into,
    wst' = wst.set(t, Finished), archived' = archived, today' = today, actor' = Controller,
  }

  // archive!: dismisses asks and resolves the thread; follow-ups stay.
  action archive(t: int): bool = all {
    not(archived.get(t)),
    archived' = archived.set(t, true),
    keepItems, wst' = wst, today' = today, actor' = Person,
  }

  // compact!: trims outbox rows and finished Workers, never follow-ups.
  action compact = all { keepItems, wst' = wst, archived' = archived, today' = today, actor' = Controller }

  // triage-followups! :to :dismissed, with a reason.
  action dismiss(S: Set[int]): bool = all {
    S != Set(), S.forall(i => fs.get(i).in(open)),
    fs' = Items.mapBy(i => if (S.contains(i)) Dismissed else fs.get(i)),
    after' = Items.mapBy(i => if (S.contains(i)) 0 else after.get(i)),
    untilDay' = Items.mapBy(i => if (S.contains(i)) 0 else untilDay.get(i)),
    due' = Items.mapBy(i => if (S.contains(i)) false else due.get(i)),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, actor' = Person,
  }

  // triage-followups! :to :deferred :after T.
  action deferAfter(i: int, t: int): bool = all {
    fs.get(i).in(open),
    fs' = fs.set(i, Deferred), after' = after.set(i, t), untilDay' = untilDay.set(i, 0), due' = due.set(i, false),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, actor' = Person,
  }

  // triage-followups! :to :deferred :until tomorrow.
  action deferDate(i: int): bool = all {
    fs.get(i).in(open), today < MaxDay,
    fs' = fs.set(i, Deferred), after' = after.set(i, 0), untilDay' = untilDay.set(i, today + 1), due' = due.set(i, false),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, actor' = Person,
  }

  // accept-followups!: one start-worker! with :accepts S on thread T, which
  // has no running Worker, records them accepted into it.
  action accept(S: Set[int], t: int): bool = all {
    S != Set(), S.forall(i => fs.get(i).in(open)), wst.get(t) != Running,
    fs' = Items.mapBy(i => if (S.contains(i)) Accepted else fs.get(i)),
    into' = Items.mapBy(i => if (S.contains(i)) t else into.get(i)),
    after' = Items.mapBy(i => if (S.contains(i)) 0 else after.get(i)),
    untilDay' = Items.mapBy(i => if (S.contains(i)) 0 else untilDay.get(i)),
    due' = Items.mapBy(i => if (S.contains(i)) false else due.get(i)),
    fthread' = fthread,
    wst' = wst.set(t, Running), archived' = archived.set(t, false), today' = today, actor' = Person,
  }

  // The clock moves past midnight: followup-due? reads the date at read time.
  action dayPasses = all {
    today < MaxDay, today' = today + 1,
    keepItems, wst' = wst, archived' = archived, actor' = Clock,
  }

  action step = {
    nondet t = Threads.oneOf()
    nondet i = Items.oneOf()
    nondet S = Items.powerset().oneOf()
    any {
      startWorker(t), fileItem(t, i), finish(t, S), finishUnlisted(t), cancel(t), archive(t), compact,
      dismiss(S), deferAfter(i, t), deferDate(i), accept(S, t), dayPasses,
    }
  }

  // Rules

  // A filed follow-up keeps its thread and is in one of the four states.
  val noneLost = Items.forall(i => fs.get(i) != Unfiled implies (fthread.get(i) != 0 and fs.get(i).in(Set(Proposed, Deferred, Accepted, Dismissed))))
  // A follow-up that waits on the person shows: its thread is in Needs you,
  // archived or not.
  val shownUntilTriaged = Items.forall(i => untriaged(i) implies section(fthread.get(i)) == NeedsYou)
  // A deferred follow-up has a way back: a date or a thread to wait for.
  val deferHasWayBack = Items.forall(i => fs.get(i) == Deferred implies (after.get(i) != 0 or untilDay.get(i) > 0))
  // An accepted follow-up names the thread whose Worker took it.
  val acceptTraced = Items.forall(i => fs.get(i) == Accepted implies (into.get(i) != 0 and wst.get(into.get(i)) != Idle))
  // A refused finish changes nothing.
  val refusedChangesNothing = actor == Refused implies Threads.exists(t => wst.get(t) == Running)

  // Only the person (or the Router for them) moves a follow-up out of
  // proposed, and nothing but filing brings one in.
  temporal onlyPersonTriages = always(orKeep(Items.forall(i =>
    (fs.get(i) == Proposed and next(fs.get(i)) != Proposed) implies next(actor) == Person),
    (fs, after, untilDay, due, into, fthread, wst, archived, today, actor)))
  // Nothing un-files a follow-up, and accepted or dismissed is final.
  temporal filedStays = always(orKeep(Items.forall(i =>
    (fs.get(i) != Unfiled implies next(fs.get(i)) != Unfiled) and
    (fs.get(i).in(settled) implies next(fs.get(i)) == fs.get(i)) and
    (fs.get(i) != Unfiled implies next(fthread.get(i)) == fthread.get(i))),
    (fs, after, untilDay, due, into, fthread, wst, archived, today, actor)))

  // The person keeps triaging what Needs you shows.
  action triageOne(i: int): bool = any { dismiss(Set(i)), nondet t = Threads.oneOf() deferAfter(i, t), deferDate(i), nondet t = Threads.oneOf() accept(Set(i), t) }
  temporal person = Items.forall(i => weakFair(triageOne(i), (fs, after, untilDay, due, into, fthread, wst, archived, today, actor)))
  // No follow-up is lost: each one that waits on the person ends accepted,
  // deferred (not yet due) or dismissed.
  temporal everyItemTriaged = person implies Items.forall(i => always(untriaged(i) implies eventually(not(untriaged(i)))))

  // Witnesses: each should fail, so quint run shows the model reaches these.
  val notAcceptedFromArchived = not(Items.exists(i => fs.get(i) == Proposed and archived.get(fthread.get(i))))
  val notDueAgain = not(Items.exists(i => fs.get(i) == Deferred and untriaged(i)))
  val notTwoFinishItems = not(Items.filter(i => fs.get(i) != Unfiled).size() >= 2 and actor == Worker and Threads.exists(t => wst.get(t) == Finished))
}

// Followups.lifecycle: two follow-ups, two threads, one day passing.
module lifecycle {
  import followups(Items = Set(1, 2), Threads = Set(1, 2), MaxDay = 1).*

  // A follow-up named at the finish waits on the person on an archived thread.
  run archivedStillShowsTest =
    init.then(startWorker(1)).then(finish(1, Set(1))).then(archive(1))
      .expect(untriaged(1) and section(1) == NeedsYou)

  // Deferred until T2's Worker finishes, it comes back then.
  run deferAfterComesBackTest =
    init.then(startWorker(1)).then(fileItem(1, 1)).then(deferAfter(1, 2))
      .expect(not(untriaged(1)))
      .then(startWorker(2)).then(cancel(2))
      .expect(untriaged(1) and fs.get(1) == Deferred)

  // Deferred until tomorrow, it comes back when the day passes.
  run deferDateComesBackTest =
    init.then(startWorker(1)).then(finish(1, Set(1))).then(deferDate(1))
      .expect(not(untriaged(1)))
      .then(dayPasses)
      .expect(untriaged(1))

  // Accepting starts the Worker that takes it; it no longer needs you.
  run acceptStartsWorkerTest =
    init.then(startWorker(1)).then(finish(1, Set(1, 2))).then(accept(Set(1, 2), 2))
      .expect(fs.get(1) == Accepted and into.get(2) == 2 and wst.get(2) == Running and needsYou == Set())

  // A finish without its list is refused.
  run unlistedRefusedTest =
    init.then(startWorker(1)).then(finishUnlisted(1))
      .expect(wst.get(1) == Running and actor == Refused)
}
