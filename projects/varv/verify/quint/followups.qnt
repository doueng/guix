// -*- mode: quint; -*-
module followups {
  const Items: Set[int]
  const LowItems: Set[int]
  const Threads: Set[int]
  const MaxDay: int
  const QueueLanding: bool
  const MaxPerWorker: int
  const CheckDedup: bool
  const DupItems: Set[int]
  const OwnerFile: bool

  type FState = Unfiled | Stashed | Proposed | Deferred | Accepted | Dismissed
  type WState = Idle | Running | Landing | Finished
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
  var filedByWorker: int -> int

  pure val open = Set(Proposed, Deferred)
  pure val settled = Set(Accepted, Dismissed)
  pure val filedStates = Set(Proposed, Deferred, Accepted, Dismissed)

  def trackCap: bool = MaxPerWorker < 99 or QueueLanding
  def hasDup(S: Set[int]): bool =
    CheckDedup and (
      S.intersect(DupItems).size() > 1 or
      (S.intersect(DupItems) != Set() and Items.exists(j => fs.get(j).in(open) and DupItems.contains(j)))
    )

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
    filedByWorker' = Threads.mapBy(_ => 0),
  }

  action keepItems = all { fs' = fs, fthread' = fthread, after' = after, untilDay' = untilDay, due' = due, into' = into }

  action startWorker(t: int): bool = all {
    not(wst.get(t).in(Set(Running, Landing))),
    wst' = wst.set(t, Running), archived' = archived.set(t, false),
    filedByWorker' = if (trackCap) filedByWorker.set(t, 0) else filedByWorker,
    keepItems, today' = today, actor' = Person,
  }

  action fileItem(t: int, i: int): bool = all {
    wst.get(t) == Running,
    fs.get(i) == Unfiled,
    not(trackCap) or filedByWorker.get(t) + 1 <= MaxPerWorker,
    not(hasDup(Set(i))),
    fs' = fs.set(i, Proposed), fthread' = fthread.set(i, t),
    filedByWorker' = if (trackCap) filedByWorker.set(t, filedByWorker.get(t) + 1) else filedByWorker,
    after' = after, untilDay' = untilDay, due' = due, into' = into,
    wst' = wst, archived' = archived, today' = today, actor' = Worker,
  }

  action ownerFileItem(t: int, i: int): bool = all {
    OwnerFile, fs.get(i) == Unfiled,
    fs' = fs.set(i, Proposed), fthread' = fthread.set(i, t),
    filedByWorker' = filedByWorker,
    after' = after, untilDay' = untilDay, due' = due, into' = into,
    wst' = wst, archived' = archived, today' = today, actor' = Person,
  }

  def dueAfter(t: int, d: int -> bool): int -> bool =
    Items.mapBy(i => d.get(i) or (fs.get(i) == Deferred and after.get(i) == t))

  action finish(t: int, S: Set[int]): bool = all {
    wst.get(t) == Running, S.forall(i => fs.get(i) == Unfiled),
    not(trackCap) or filedByWorker.get(t) + S.size() <= MaxPerWorker,
    not(hasDup(S)),
    fs' = Items.mapBy(i => if (S.contains(i)) Proposed else fs.get(i)),
    fthread' = Items.mapBy(i => if (S.contains(i)) t else fthread.get(i)),
    filedByWorker' = if (trackCap) filedByWorker.set(t, filedByWorker.get(t) + S.size()) else filedByWorker,
    due' = dueAfter(t, due),
    after' = after, untilDay' = untilDay, into' = into,
    wst' = wst.set(t, Finished), archived' = archived, today' = today, actor' = Worker,
  }

  action queueFinish(t: int, S: Set[int]): bool = all {
    QueueLanding, wst.get(t) == Running, S.forall(i => fs.get(i) == Unfiled),
    not(trackCap) or filedByWorker.get(t) + S.size() <= MaxPerWorker,
    not(hasDup(S)),
    fs' = Items.mapBy(i => if (S.contains(i)) Stashed else fs.get(i)),
    fthread' = Items.mapBy(i => if (S.contains(i)) t else fthread.get(i)),
    filedByWorker' = filedByWorker,
    due' = due, after' = after, untilDay' = untilDay, into' = into,
    wst' = wst.set(t, Landing), archived' = archived, today' = today, actor' = Worker,
  }

  action landingSucceeded(t: int): bool = {
    val stashed = Items.filter(i => fs.get(i) == Stashed and fthread.get(i) == t)
    val openDup = CheckDedup and Items.exists(j => fs.get(j).in(open) and DupItems.contains(j))
    val toFile = stashed.filter(i => not(openDup and DupItems.contains(i)))
    all {
      QueueLanding, wst.get(t) == Landing,
      fs' = Items.mapBy(i => if (toFile.contains(i)) Proposed else if (stashed.contains(i)) Unfiled else fs.get(i)),
      fthread' = Items.mapBy(i => if (stashed.contains(i) and not(toFile.contains(i))) 0 else fthread.get(i)),
      filedByWorker' = if (trackCap) filedByWorker.set(t, filedByWorker.get(t) + toFile.size()) else filedByWorker,
      due' = dueAfter(t, due),
      after' = after, untilDay' = untilDay, into' = into,
      wst' = wst.set(t, Finished), archived' = archived, today' = today, actor' = Controller,
    }
  }

  action landingFailed(t: int): bool = {
    val stashed = Items.filter(i => fs.get(i) == Stashed and fthread.get(i) == t)
    all {
      QueueLanding, wst.get(t) == Landing,
      fs' = Items.mapBy(i => if (stashed.contains(i)) Unfiled else fs.get(i)),
      fthread' = Items.mapBy(i => if (stashed.contains(i)) 0 else fthread.get(i)),
      filedByWorker' = filedByWorker,
      due' = due, after' = after, untilDay' = untilDay, into' = into,
      wst' = wst.set(t, Running), archived' = archived, today' = today, actor' = Controller,
    }
  }

  action finishUnlisted(t: int): bool = all {
    wst.get(t) == Running,
    keepItems, wst' = wst, archived' = archived, today' = today, filedByWorker' = filedByWorker, actor' = Refused,
  }

  action cancel(t: int): bool = {
    val stashed = Items.filter(i => fs.get(i) == Stashed and fthread.get(i) == t)
    all {
      wst.get(t).in(Set(Running, Landing)),
      due' = dueAfter(t, due),
      fs' = Items.mapBy(i => if (stashed.contains(i)) Unfiled else fs.get(i)),
      fthread' = Items.mapBy(i => if (stashed.contains(i)) 0 else fthread.get(i)),
      filedByWorker' = filedByWorker,
      after' = after, untilDay' = untilDay, into' = into,
      wst' = wst.set(t, Finished), archived' = archived, today' = today, actor' = Controller,
    }
  }

  action archive(t: int): bool = all {
    not(archived.get(t)),
    archived' = archived.set(t, true),
    keepItems, wst' = wst, today' = today, filedByWorker' = filedByWorker, actor' = Person,
  }

  action compact = all { keepItems, wst' = wst, archived' = archived, today' = today, filedByWorker' = filedByWorker, actor' = Controller }

  action dismiss(S: Set[int]): bool = all {
    S != Set(), S.forall(i => fs.get(i).in(open)),
    fs' = Items.mapBy(i => if (S.contains(i)) Dismissed else fs.get(i)),
    after' = Items.mapBy(i => if (S.contains(i)) 0 else after.get(i)),
    untilDay' = Items.mapBy(i => if (S.contains(i)) 0 else untilDay.get(i)),
    due' = Items.mapBy(i => if (S.contains(i)) false else due.get(i)),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, filedByWorker' = filedByWorker, actor' = Person,
  }

  action deferAfter(i: int, t: int): bool = all {
    fs.get(i).in(open),
    fs' = fs.set(i, Deferred), after' = after.set(i, t), untilDay' = untilDay.set(i, 0), due' = due.set(i, false),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, filedByWorker' = filedByWorker, actor' = Person,
  }

  action deferDate(i: int): bool = all {
    fs.get(i).in(open), today < MaxDay,
    fs' = fs.set(i, Deferred), after' = after.set(i, 0), untilDay' = untilDay.set(i, today + 1), due' = due.set(i, false),
    fthread' = fthread, into' = into, wst' = wst, archived' = archived, today' = today, filedByWorker' = filedByWorker, actor' = Person,
  }

  action accept(S: Set[int], t: int): bool = all {
    S != Set(), S.forall(i => fs.get(i).in(open)), not(wst.get(t).in(Set(Running, Landing))),
    fs' = Items.mapBy(i => if (S.contains(i)) Accepted else fs.get(i)),
    into' = Items.mapBy(i => if (S.contains(i)) t else into.get(i)),
    after' = Items.mapBy(i => if (S.contains(i)) 0 else after.get(i)),
    untilDay' = Items.mapBy(i => if (S.contains(i)) 0 else untilDay.get(i)),
    due' = Items.mapBy(i => if (S.contains(i)) false else due.get(i)),
    fthread' = fthread,
    wst' = wst.set(t, Running), archived' = archived.set(t, false), today' = today,
    filedByWorker' = if (trackCap) filedByWorker.set(t, 0) else filedByWorker,
    actor' = Person,
  }

  action acceptRefused(S: Set[int], t: int): bool = all {
    OwnerFile, S != Set(), S.forall(i => fs.get(i).in(open)), wst.get(t).in(Set(Running, Landing)),
    keepItems, wst' = wst, archived' = archived, today' = today, filedByWorker' = filedByWorker, actor' = Refused,
  }

  action dayPasses = all {
    today < MaxDay, today' = today + 1,
    keepItems, wst' = wst, archived' = archived, filedByWorker' = filedByWorker, actor' = Clock,
  }

  action step = {
    nondet t = Threads.oneOf()
    nondet i = Items.oneOf()
    nondet S = Items.powerset().oneOf()
    any {
      startWorker(t), fileItem(t, i), ownerFileItem(t, i), finish(t, S), queueFinish(t, S),
      landingSucceeded(t), landingFailed(t), finishUnlisted(t), cancel(t), archive(t), compact,
      dismiss(S), deferAfter(i, t), deferDate(i), accept(S, t), acceptRefused(S, t), dayPasses,
    }
  }

  val noneLost = Items.forall(i => fs.get(i).in(filedStates) implies fthread.get(i) != 0)
  val shownUntilTriaged = Items.forall(i => needsTriage(i) implies section(fthread.get(i)) == NeedsYou)
  val lowStaysInBacklog = Items.forall(i =>
    (inBacklog(i) and archived.get(fthread.get(i))
      and not(Items.exists(j => fthread.get(j) == fthread.get(i) and needsTriage(j))))
    implies section(fthread.get(i)) == Archived)
  val deferHasWayBack = Items.forall(i => fs.get(i) == Deferred implies (after.get(i) != 0 or untilDay.get(i) > 0))
  val acceptTraced = Items.forall(i => fs.get(i) == Accepted implies (into.get(i) != 0 and wst.get(into.get(i)) != Idle))
  val refusedChangesNothing = actor == Refused implies Threads.exists(t => wst.get(t).in(Set(Running, Landing)))
  val stashedOnlyWhileLanding = Items.forall(i => fs.get(i) == Stashed implies (fthread.get(i) != 0 and wst.get(fthread.get(i)) == Landing))
  val stashedNotShown = Items.forall(i => fs.get(i) == Stashed implies not(untriaged(i)))
  val workerFiledWithinCap = Threads.forall(t => filedByWorker.get(t) <= MaxPerWorker)

  temporal onlyPersonTriages = always(orKeep(Items.forall(i =>
    (fs.get(i) == Proposed and next(fs.get(i)) != Proposed) implies next(actor) == Person),
    (fs, after, untilDay, due, into, fthread, wst, archived, today, actor, filedByWorker)))
  temporal filedStays = always(orKeep(Items.forall(i =>
    (fs.get(i).in(filedStates) implies next(fs.get(i)).in(filedStates)) and
    (fs.get(i).in(settled) implies next(fs.get(i)) == fs.get(i)) and
    (fs.get(i).in(filedStates) implies next(fthread.get(i)) == fthread.get(i))),
    (fs, after, untilDay, due, into, fthread, wst, archived, today, actor, filedByWorker)))
  temporal workerNeverFilesDup = always(orKeep(
    (next(actor).in(Set(Worker, Controller)) and Items.exists(i => not(fs.get(i).in(filedStates)) and next(fs.get(i)) == Proposed and DupItems.contains(i)))
      implies (
        not(Items.exists(j => fs.get(j).in(open) and DupItems.contains(j))) and
        Items.filter(i => not(fs.get(i).in(filedStates)) and next(fs.get(i)) == Proposed and DupItems.contains(i)).size() <= 1
      ),
    (fs, after, untilDay, due, into, fthread, wst, archived, today, actor, filedByWorker)))

  action triageOne(i: int): bool = any { dismiss(Set(i)), nondet t = Threads.oneOf() deferAfter(i, t), deferDate(i), nondet t = Threads.oneOf() accept(Set(i), t) }
  temporal person = Items.forall(i => weakFair(triageOne(i), (fs, after, untilDay, due, into, fthread, wst, archived, today, actor, filedByWorker)))
  temporal everyItemTriaged = person implies Items.forall(i => always(untriaged(i) implies eventually(not(untriaged(i)))))

  val notAcceptedFromArchived = not(Items.exists(i => fs.get(i) == Proposed and archived.get(fthread.get(i))))
  val notDueAgain = not(Items.exists(i => fs.get(i) == Deferred and untriaged(i)))
  val notTwoFinishItems = not(Items.filter(i => fs.get(i).in(filedStates)).size() >= 2 and actor == Worker and Threads.exists(t => wst.get(t) == Finished))
}

module lifecycle {
  import followups(Items = Set(1, 2), LowItems = Set(), Threads = Set(1, 2), MaxDay = 1,
                   QueueLanding = false, MaxPerWorker = 99, CheckDedup = false, DupItems = Set(),
                   OwnerFile = false).*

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
  import followups(Items = Set(1, 3), LowItems = Set(3), Threads = Set(1, 2), MaxDay = 1,
                   QueueLanding = false, MaxPerWorker = 99, CheckDedup = false, DupItems = Set(),
                   OwnerFile = false).*

  run lowArchivedStaysArchivedTest =
    init.then(startWorker(1)).then(finish(1, Set(3))).then(archive(1))
      .expect(untriaged(3) and inBacklog(3) and not(needsTriage(3)) and section(1) == Archived)
      .then(startWorker(1)).then(finish(1, Set(1)))
      .expect(section(1) == NeedsYou)
}

module filing {
  import followups(Items = Set(1, 2), LowItems = Set(), Threads = Set(1, 2), MaxDay = 0,
                   QueueLanding = false, MaxPerWorker = 1, CheckDedup = true, DupItems = Set(1, 2),
                   OwnerFile = true).*

  run capBlocksSecondWorkerItemTest =
    init.then(startWorker(1)).then(fileItem(1, 1))
      .then(fileItem(1, 2)).fail()

  run dupBlockedForWorkerAllowedForOwnerTest =
    init.then(startWorker(1)).then(fileItem(1, 1))
      .then(startWorker(2)).then(fileItem(2, 2)).fail()

  run ownerBypassesCapAndDedupTest =
    init.then(ownerFileItem(1, 1)).then(ownerFileItem(1, 2))
      .expect(fs.get(1) == Proposed and fs.get(2) == Proposed)

  run acceptRefusedLeavesNothingChangedTest =
    init.then(startWorker(1)).then(finish(1, Set(1)))
      .then(startWorker(2)).then(acceptRefused(Set(1), 2))
      .expect(fs.get(1) == Proposed and wst.get(2) == Running and actor == Refused)
}

module landing {
  import followups(Items = Set(1, 2), LowItems = Set(), Threads = Set(1, 2), MaxDay = 0,
                   QueueLanding = true, MaxPerWorker = 1, CheckDedup = true, DupItems = Set(1, 2),
                   OwnerFile = false).*

  run queuedFollowupFiledOnLandTest =
    init.then(startWorker(1)).then(queueFinish(1, Set(1)))
      .expect(fs.get(1) == Stashed and not(untriaged(1)))
      .then(landingSucceeded(1))
      .expect(fs.get(1) == Proposed and untriaged(1) and wst.get(1) == Finished)

  run queuedFollowupDroppedOnCancelTest =
    init.then(startWorker(1)).then(queueFinish(1, Set(1)))
      .then(cancel(1))
      .expect(fs.get(1) == Unfiled and wst.get(1) == Finished)

  run queuedFollowupDroppedOnFailAndRetriedTest =
    init.then(startWorker(1)).then(queueFinish(1, Set(1)))
      .then(landingFailed(1))
      .expect(fs.get(1) == Unfiled and wst.get(1) == Running)
      .then(queueFinish(1, Set(1))).then(landingSucceeded(1))
      .expect(fs.get(1) == Proposed)
}
