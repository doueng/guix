// -*- mode: quint; -*-
module followups {
  const Items: Set[int]
  const LowItems: Set[int]
  const Threads: Set[int]
  const MaxDay: int

  type FState = Unfiled | Proposed | Deferred | Accepted | Dismissed
  type WState = Idle | Running | Finished
  type Actor = Nobody | Worker | Person | Controller | Clock | Refused
  type Section = NeedsYou | Archived | Other

  var fs: int -> FState
  var fthread: int -> int
  var after: int -> int
  var untilDay: int -> int
  var due: int -> bool
  var into: int -> int
  var wst: int -> WState
  var archived: int -> bool
  var today: int
  var actor: Actor

  pure val open = Set(Proposed, Deferred)
  pure val settled = Set(Accepted, Dismissed)

  def untriaged(i: int): bool =
    fs.get(i) == Proposed or
    (fs.get(i) == Deferred and (due.get(i) or (untilDay.get(i) > 0 and untilDay.get(i) <= today)))
  def needsTriage(i: int): bool = untriaged(i) and not(LowItems.contains(i))
  def inBacklog(i: int): bool = untriaged(i) and LowItems.contains(i)
  val needsYou = Items.filter(i => needsTriage(i))
  val backlog = Items.filter(i => inBacklog(i))
  def section(t: int): Section =
    if (Items.exists(i => fthread.get(i) == t and needsTriage(i))) NeedsYou
    else if (archived.get(t)) Archived
    else Other

  action init = all {
    fs' = Items.mapBy(_ => Unfiled), fthread' = Items.mapBy(_ => 0), after' = Items.mapBy(_ => 0),
    untilDay' = Items.mapBy(_ => 0), due' = Items.mapBy(_ => false), into' = Items.mapBy(_ => 0),
    wst' = Threads.mapBy(_ => Idle), archived' = Threads.mapBy(_ => false), today' = 0, actor' = Nobody,
  }

  action keepItems = all { fs' = fs, fthread' = fthread, after' = after, untilDay' = untilDay, due' = due, into' = into }

  action startWorker(t: int): bool = all {
    wst.get(t) != Running,
    wst' = wst.set(t, Running), archived' = archived.set(t, false),
    keepItems, today' = today, actor' = Person,
  }

  action fileItem(t: int, i: int): bool = all {
    wst.get(t) == Running, fs.get(i) == Unfiled,
    fs' = fs.set(i, Proposed), fthread' = fthread.set(i, t),
    after' = after, untilDay' = untilDay, due' = due, into' = into,
    wst' = wst, archived' = archived, today' = today, actor' = Worker,
  }

  def dueAfter(t: int, d: int -> bool): int -> bool =
    Items.mapBy(i => d.get(i) or (fs.get(i) == Deferred and after.get(i) == t))

  action finish(t: int, S: Set[int]): bool = all {
    wst.get(t) == Running, S.forall(i => fs.get(i) == Unfiled),
    fs' = Items.mapBy(i => if (S.contains(i)) Proposed else fs.get(i)),
    fthread' = Items.mapBy(i => if (S.contains(i)) t else fthread.get(i)),
    due' = dueAfter(t, due),
    after' = after, untilDay' = untilDay, into' = into,
    wst' = wst.set(t, Finished), archived' = archived, today' = today, actor' = Worker,
  }

  action finishUnlisted(t: int): bool = all {
    wst.get(t) == Running,
    keepItems, wst' = wst, archived' = archived, today' = today, actor' = Refused,
  }

  action cancel(t: int): bool = all {
    wst.get(t) == Running,
    due' = dueAfter(t, due),
    fs' = fs, fthread' = fthread, after' = after, untilDay' = untilDay, into' = into,
    wst' = wst.set(t, Finished), archived' = archived, today' = today, actor' = Controller,
  }

  action archive(t: int): bool = all {
    not(archived.get(t)),
    archived' = archived.set(t, true),
    keepItems, wst' = wst, today' = today, actor' = Person,
  }

  action compact = all { keepItems, wst' = wst, archived' = archived, today' = today, actor' = Controller }

  action dismiss(S: Set[int]): bool = all {
    S != Set(), S.forall(i => fs.get(i).in(open)),
    fs' = Items.mapBy(i => if (S.contains(i)) Dismissed else fs.get(i)),
    after' = Items.mapBy(i => if (S.contains(i)) 0 else after.get(i)),
    untilDay' = Items.mapBy(i => if (S.contains(i)) 0 else untilDay.get(i)),
    due' = Items.mapBy(i => if (S.contains(i)) false else due.get(i)),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, actor' = Person,
  }

  action deferAfter(i: int, t: int): bool = all {
    fs.get(i).in(open),
    fs' = fs.set(i, Deferred), after' = after.set(i, t), untilDay' = untilDay.set(i, 0), due' = due.set(i, false),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, actor' = Person,
  }

  action deferDate(i: int): bool = all {
    fs.get(i).in(open), today < MaxDay,
    fs' = fs.set(i, Deferred), after' = after.set(i, 0), untilDay' = untilDay.set(i, today + 1), due' = due.set(i, false),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, actor' = Person,
  }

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

  val noneLost = Items.forall(i => fs.get(i) != Unfiled implies (fthread.get(i) != 0 and fs.get(i).in(Set(Proposed, Deferred, Accepted, Dismissed))))
  val shownUntilTriaged = Items.forall(i => needsTriage(i) implies section(fthread.get(i)) == NeedsYou)
  val lowStaysInBacklog = Items.forall(i =>
    (inBacklog(i) and archived.get(fthread.get(i))
      and not(Items.exists(j => fthread.get(j) == fthread.get(i) and needsTriage(j))))
    implies section(fthread.get(i)) == Archived)
  val deferHasWayBack = Items.forall(i => fs.get(i) == Deferred implies (after.get(i) != 0 or untilDay.get(i) > 0))
  val acceptTraced = Items.forall(i => fs.get(i) == Accepted implies (into.get(i) != 0 and wst.get(into.get(i)) != Idle))
  val refusedChangesNothing = actor == Refused implies Threads.exists(t => wst.get(t) == Running)

  temporal onlyPersonTriages = always(orKeep(Items.forall(i =>
    (fs.get(i) == Proposed and next(fs.get(i)) != Proposed) implies next(actor) == Person),
    (fs, after, untilDay, due, into, fthread, wst, archived, today, actor)))
  temporal filedStays = always(orKeep(Items.forall(i =>
    (fs.get(i) != Unfiled implies next(fs.get(i)) != Unfiled) and
    (fs.get(i).in(settled) implies next(fs.get(i)) == fs.get(i)) and
    (fs.get(i) != Unfiled implies next(fthread.get(i)) == fthread.get(i))),
    (fs, after, untilDay, due, into, fthread, wst, archived, today, actor)))

  action triageOne(i: int): bool = any { dismiss(Set(i)), nondet t = Threads.oneOf() deferAfter(i, t), deferDate(i), nondet t = Threads.oneOf() accept(Set(i), t) }
  temporal person = Items.forall(i => weakFair(triageOne(i), (fs, after, untilDay, due, into, fthread, wst, archived, today, actor)))
  temporal everyItemTriaged = person implies Items.forall(i => always(untriaged(i) implies eventually(not(untriaged(i)))))

  val notAcceptedFromArchived = not(Items.exists(i => fs.get(i) == Proposed and archived.get(fthread.get(i))))
  val notDueAgain = not(Items.exists(i => fs.get(i) == Deferred and untriaged(i)))
  val notTwoFinishItems = not(Items.filter(i => fs.get(i) != Unfiled).size() >= 2 and actor == Worker and Threads.exists(t => wst.get(t) == Finished))
}

module lifecycle {
  import followups(Items = Set(1, 2), LowItems = Set(), Threads = Set(1, 2), MaxDay = 1).*

  run archivedStillShowsTest =
    init.then(startWorker(1)).then(finish(1, Set(1))).then(archive(1))
      .expect(untriaged(1) and section(1) == NeedsYou)

  run deferAfterComesBackTest =
    init.then(startWorker(1)).then(fileItem(1, 1)).then(deferAfter(1, 2))
      .expect(not(untriaged(1)))
      .then(startWorker(2)).then(cancel(2))
      .expect(untriaged(1) and fs.get(1) == Deferred)

  run deferDateComesBackTest =
    init.then(startWorker(1)).then(finish(1, Set(1))).then(deferDate(1))
      .expect(not(untriaged(1)))
      .then(dayPasses)
      .expect(untriaged(1))

  run acceptStartsWorkerTest =
    init.then(startWorker(1)).then(finish(1, Set(1, 2))).then(accept(Set(1, 2), 2))
      .expect(fs.get(1) == Accepted and into.get(2) == 2 and wst.get(2) == Running and needsYou == Set())

  run unlistedRefusedTest =
    init.then(startWorker(1)).then(finishUnlisted(1))
      .expect(wst.get(1) == Running and actor == Refused)
}

module backlog {
  import followups(Items = Set(1, 3), LowItems = Set(3), Threads = Set(1, 2), MaxDay = 1).*

  run lowArchivedStaysArchivedTest =
    init.then(startWorker(1)).then(finish(1, Set(3))).then(archive(1))
      .expect(untriaged(3) and inBacklog(3) and not(needsTriage(3)) and section(1) == Archived)
      .then(startWorker(1)).then(finish(1, Set(1)))
      .expect(section(1) == NeedsYou)
}
