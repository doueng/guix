// -*- mode: quint; -*-
// What one finished Worker still owes, from src/varv/super.clj (settle!,
// effect!) and src/varv/super/model.clj (obligations, effect-done!). The
// controller performs the first effect the Worker owes and then records it,
// two steps with a crash possible between them. An effect looks at the world
// first, so performing it again changes nothing, and its record has a fixed
// command id, so recording it again adds nothing. A failing effect is logged
// and retried on the next pass.
module effects {
  type Kind = StopJobs | CloseWf | Advance | Retire
  // The controller: idle, or cur ran and is not recorded yet.
  type Pc = Idle | Ran

  var done: Set[Kind]       // kinds with an effect-done event
  var changes: Kind -> int  // how often each effect changed the world
  var pc: Pc
  var cur: Kind

  pure val order = [StopJobs, CloseWf, Advance, Retire]  // model/effect-order
  pure val kinds = order.indices().map(i => order[i])
  pure def before(k: Kind): Set[Kind] =
    order.indices().filter(i => order.indices().exists(n => order[n] == k and i < n)).map(i => order[i])

  // model/obligations: owed and not done.
  def owed(k: Kind): bool = not(done.contains(k))
  def first(k: Kind): bool = owed(k) and before(k).forall(j => not(owed(j)))

  action init = all {
    done' = Set(), changes' = kinds.mapBy(_ => 0),
    pc' = Idle, cur' = order[0],
  }

  // effect!: the world moves unless it already has, and either returns (Ran)
  // or throws (controller logs and stays Idle to retry on the next pass).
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

  // effect-done! under effect-<worker>-<kind>.
  action record = all {
    pc == Ran, pc' = Idle,
    done' = done.union(Set(cur)),
    changes' = changes, cur' = cur,
  }

  // The controller dies; what it had not recorded is forgotten.
  action crash = all { pc' = Idle, done' = done, changes' = changes, cur' = cur }

  action step = any { record, crash, nondet k = kinds.oneOf() perform(k) }

  // Rules

  // However often the controller dies or retries, no effect changes the world twice.
  val changedOnce = kinds.forall(k => changes.get(k) <= 1)
  // An effect recorded done was performed.
  val recordedWasPerformed = done.forall(k => changes.get(k) == 1)
  // An effect is done only after each one before it is done.
  val inOrder = done.forall(k => before(k).forall(j => done.contains(j)))
  // Records only grow: a done effect stays done.
  temporal recordsGrow = always(orKeep(
    done.subseteq(next(done)),
    (done, changes, pc, cur)))
}

// Effects.finish: one finished Worker's four effects.
module finish {
  import effects.*

  // A crash between performing and recording: the next try changes nothing.
  run crashThenRetryTest =
    init
      .then(performs(StopJobs, true, Ran))
      .then(crash)
      .then(performs(StopJobs, true, Idle))
      .expect(changes.get(StopJobs) == 1)

  // A throw leaves the effect owed so the next pass retries it in order.
  run throwThenSucceedTest =
    init
      .then(performs(StopJobs, false, Idle))
      .expect(first(StopJobs) and not(done.contains(StopJobs)))
      .then(performs(StopJobs, true, Ran)).then(record)
      .expect(done.contains(StopJobs) and first(CloseWf))
}
