// -*- mode: quint; -*-
module effects {
  type Kind = StopJobs | CloseWf | Advance | Retire
  type Pc = Idle | Ran

  var done: Set[Kind]
  var changes: Kind -> int
  var pc: Pc
  var cur: Kind

  pure val order = [StopJobs, CloseWf, Advance, Retire]
  pure val kinds = order.indices().map(i => order[i])
  pure def before(k: Kind): Set[Kind] =
    order.indices().filter(i => order.indices().exists(n => order[n] == k and i < n)).map(i => order[i])

  def owed(k: Kind): bool = not(done.contains(k))
  def first(k: Kind): bool = owed(k) and before(k).forall(j => not(owed(j)))

  action init = all {
    done' = Set(), changes' = kinds.mapBy(_ => 0),
    pc' = Idle, cur' = order[0],
  }

  action performs(k: Kind, moves: bool, p: Pc): bool = all {
    pc == Idle, first(k),
    cur' = k,
    changes' = if (moves) changes.set(k, if (changes.get(k) == 0) 1 else changes.get(k)) else changes,
    pc' = p,
    done' = done,
  }
  action perform(k: Kind): bool = any {
    performs(k, true, Ran), performs(k, true, Idle), performs(k, false, Idle),
  }

  action record = all {
    pc == Ran, pc' = Idle,
    done' = done.union(Set(cur)),
    changes' = changes, cur' = cur,
  }

  action crash = all { pc' = Idle, done' = done, changes' = changes, cur' = cur }

  action step = any { record, crash, nondet k = kinds.oneOf() perform(k) }

  val changedOnce = kinds.forall(k => changes.get(k) <= 1)
  val recordedWasPerformed = done.forall(k => changes.get(k) == 1)
  val inOrder = done.forall(k => before(k).forall(j => done.contains(j)))
  temporal recordsGrow = always(orKeep(
    done.subseteq(next(done)),
    (done, changes, pc, cur)))
}

module finish {
  import effects.*

  run crashThenRetryTest =
    init
      .then(performs(StopJobs, true, Ran))
      .then(crash)
      .then(performs(StopJobs, true, Idle))
      .expect(changes.get(StopJobs) == 1)

  run throwThenSucceedTest =
    init
      .then(performs(StopJobs, false, Idle))
      .expect(first(StopJobs) and not(done.contains(StopJobs)))
      .then(performs(StopJobs, true, Ran)).then(record)
      .expect(done.contains(StopJobs) and first(CloseWf))
}

module workerEffects {
  type Kind = StopJobs | CloseWf | Advance | Retire
  type Pc = Idle | Ran
  type Outcome = Done | Failed | Cancelled

  var outcome: Outcome
  var prepared: bool
  var archived: bool
  var owedSet: Set[Kind]
  var done: Set[Kind]
  var changes: Kind -> int
  var pc: Pc
  var cur: Kind

  pure val order = [StopJobs, CloseWf, Advance, Retire]
  pure val kinds = order.indices().map(i => order[i])
  pure def before(k: Kind): Set[Kind] =
    order.indices().filter(i => order.indices().exists(n => order[n] == k and i < n)).map(i => order[i])
  pure def owedFor(o: Outcome): Set[Kind] =
    if (o == Done) Set(StopJobs, CloseWf, Advance, Retire) else Set(StopJobs, CloseWf, Retire)

  def eligible(k: Kind): bool =
    owedSet.contains(k) and not(done.contains(k)) and (k != Retire or outcome == Done or archived)
  def first(k: Kind): bool = eligible(k) and before(k).forall(j => not(eligible(j)))

  action init = {
    nondet o = Set(Done, Failed, Cancelled).oneOf()
    nondet prep = Bool.oneOf()
    all {
      outcome' = o,
      prepared' = prep,
      archived' = false,
      owedSet' = if (prep) owedFor(o) else Set(),
      done' = Set(),
      changes' = kinds.mapBy(_ => 0),
      pc' = Idle,
      cur' = order[0],
    }
  }

  action latePrepare = all {
    not(prepared), pc == Idle,
    prepared' = true,
    owedSet' = owedFor(outcome),
    outcome' = outcome, archived' = archived, done' = done, changes' = changes, pc' = pc, cur' = cur,
  }

  action archive = all {
    not(archived),
    archived' = true,
    outcome' = outcome, prepared' = prepared, owedSet' = owedSet, done' = done, changes' = changes, pc' = pc, cur' = cur,
  }

  action performs(k: Kind, moves: bool, p: Pc): bool = all {
    pc == Idle, first(k),
    cur' = k,
    changes' = if (moves) changes.set(k, if (changes.get(k) == 0) 1 else changes.get(k)) else changes,
    pc' = p,
    outcome' = outcome, prepared' = prepared, archived' = archived, owedSet' = owedSet, done' = done,
  }

  action perform(k: Kind): bool = any {
    performs(k, true, Ran), performs(k, true, Idle), performs(k, false, Idle),
  }

  action record = all {
    pc == Ran, pc' = Idle,
    done' = done.union(Set(cur)),
    outcome' = outcome, prepared' = prepared, archived' = archived, owedSet' = owedSet, changes' = changes, cur' = cur,
  }

  action crash = all {
    pc' = Idle,
    outcome' = outcome, prepared' = prepared, archived' = archived, owedSet' = owedSet, done' = done, changes' = changes, cur' = cur,
  }

  action step = any {
    latePrepare, archive, record, crash,
    nondet k = kinds.oneOf() perform(k),
  }

  val changedOnce = kinds.forall(k => changes.get(k) <= 1)
  val recordedWasPerformed = done.forall(k => changes.get(k) == 1)
  val inOrder = done.forall(k => before(k).filter(j => owedSet.contains(j)).forall(j => done.contains(j)))
  val retireWaitsForArchive =
    (outcome != Done and not(archived)) implies (not(done.contains(Retire)) and changes.get(Retire) == 0)
  val unpreparedOwesNothing =
    not(prepared) implies (done == Set() and kinds.forall(k => changes.get(k) == 0))

  temporal recordsGrow = always(orKeep(
    done.subseteq(next(done)),
    (outcome, prepared, archived, owedSet, done, changes, pc, cur)))

  action settlePerform(k: Kind): bool = performs(k, true, Ran)
  temporal settleFair = and {
    strongFair(record, (outcome, prepared, archived, owedSet, done, changes, pc, cur)),
    kinds.forall(k => strongFair(settlePerform(k), (outcome, prepared, archived, owedSet, done, changes, pc, cur))),
  }
  temporal latePrepareStillSettles = settleFair implies
    always((prepared and (outcome == Done or archived)) implies eventually(owedSet.subseteq(done)))
}

module deferred {
  import workerEffects.*

  run failedRetireWaitsForArchiveTest = {
    all {
      outcome' = Failed, prepared' = true, archived' = false,
      owedSet' = Set(StopJobs, CloseWf, Retire), done' = Set(),
      changes' = kinds.mapBy(_ => 0), pc' = Idle, cur' = StopJobs,
    }
      .then(performs(StopJobs, true, Ran)).then(record)
      .then(performs(CloseWf, true, Ran)).then(record)
      .expect(not(eligible(Retire)))
      .then(archive)
      .expect(first(Retire))
      .then(performs(Retire, true, Ran)).then(record)
      .expect(owedSet.subseteq(done))
  }

  run latePrepareRetroactiveOwesTest = {
    all {
      outcome' = Cancelled, prepared' = false, archived' = true,
      owedSet' = Set(), done' = Set(),
      changes' = kinds.mapBy(_ => 0), pc' = Idle, cur' = StopJobs,
    }
      .expect(not(eligible(StopJobs)))
      .then(latePrepare)
      .expect(first(StopJobs) and owedSet == Set(StopJobs, CloseWf, Retire))
      .then(performs(StopJobs, true, Ran)).then(record)
      .then(performs(CloseWf, true, Ran)).then(record)
      .then(performs(Retire, true, Ran)).then(record)
      .expect(owedSet.subseteq(done))
  }
}
