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
