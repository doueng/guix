// -*- mode: quint; -*-
module atoms {
  const Threads: Set[str]
  const Swaps: int
  const Max: int

  type Pc = Idle | Start | Read(int) | Computed({ old: int, nu: int }) | Notify({ old: int, nu: int })

  var value: int
  var pc: str -> Pc
  var finished: str -> int
  var fCalls: int
  var changes: int
  var rejected: int
  var watchLog: List[{ old: int, nu: int }]

  action init = all {
    value' = 0, pc' = Threads.mapBy(_ => Idle), finished' = Threads.mapBy(_ => 0),
    fCalls' = 0, changes' = 0, rejected' = 0, watchLog' = [],
  }
  action keepCounts = all { fCalls' = fCalls, changes' = changes, rejected' = rejected, watchLog' = watchLog }

  action call(t: str): bool = all { pc.get(t) == Idle, finished.get(t) < Swaps,
    pc' = pc.set(t, Start), value' = value, finished' = finished, keepCounts }
  action read(t: str): bool = all { pc.get(t) == Start,
    pc' = pc.set(t, Read(value)), value' = value, finished' = finished, keepCounts }
  action compute(t: str): bool = all {
    match pc.get(t) { | Read(_) => true | _ => false },
    val old = match pc.get(t) { | Read(v) => v | _ => 0 }
    all {
      fCalls' = fCalls + 1, value' = value, changes' = changes, watchLog' = watchLog,
      if (old + 1 > Max) all { pc' = pc.set(t, Idle), finished' = finished.setBy(t, n => n + 1), rejected' = rejected + 1 }
      else all { pc' = pc.set(t, Computed({ old: old, nu: old + 1 })), finished' = finished, rejected' = rejected },
    },
  }
  action cas(t: str): bool = all {
    match pc.get(t) { | Computed(_) => true | _ => false },
    val c = match pc.get(t) { | Computed(x) => x | _ => { old: 0, nu: 0 } }
    all {
      finished' = finished, fCalls' = fCalls, rejected' = rejected, watchLog' = watchLog,
      if (value == c.old) all { value' = c.nu, changes' = changes + 1, pc' = pc.set(t, Notify(c)) }
      else all { value' = value, changes' = changes, pc' = pc.set(t, Start) },
    },
  }
  action notify(t: str): bool = all {
    match pc.get(t) { | Notify(_) => true | _ => false },
    val c = match pc.get(t) { | Notify(x) => x | _ => { old: 0, nu: 0 } }
    all { watchLog' = watchLog.append(c), pc' = pc.set(t, Idle), finished' = finished.setBy(t, n => n + 1),
          value' = value, fCalls' = fCalls, changes' = changes, rejected' = rejected },
  }
  action ended = all { Threads.forall(t => pc.get(t) == Idle and finished.get(t) == Swaps),
    value' = value, pc' = pc, finished' = finished, keepCounts }

  action step = any { ended, nondet t = Threads.oneOf() any { call(t), read(t), compute(t), cas(t), notify(t) } }
  val vars = (value, pc, finished, fCalls, changes, rejected, watchLog)

  pure def isNotify(p: Pc): bool = match p { | Notify(_) => true | _ => false }

  val noLostUpdate = value == changes
  val validatorHolds = value <= Max
  val watchedOnce = watchLog.length() + Threads.filter(t => isNotify(pc.get(t))).size() == changes
  val fRunsEnough = fCalls >= changes + rejected
  val allAccounted = Threads.forall(t => pc.get(t) == Idle and finished.get(t) == Swaps)
    implies changes + rejected == Threads.size() * Swaps
}

module futures {
  type F = Pending | Running | Done(int) | Failed | Cancelled

  var binding: int
  var conveyed: int
  var fut: F
  var created: bool
  var promised: int
  var delivers: int
  var derefGot: str

  action init = all { binding' = 0, conveyed' = 0, fut' = Pending, created' = false, promised' = -1, delivers' = 0, derefGot' = "" }

  action create = all { not(created), created' = true, conveyed' = binding, fut' = Pending,
    binding' = binding, promised' = promised, delivers' = delivers, derefGot' = derefGot }
  action rebind(v: int): bool = all { binding' = v,
    conveyed' = conveyed, fut' = fut, created' = created, promised' = promised, delivers' = delivers, derefGot' = derefGot }
  action start = all { created, fut == Pending, fut' = Running,
    binding' = binding, conveyed' = conveyed, created' = created, promised' = promised, delivers' = delivers, derefGot' = derefGot }
  action finish(ok: bool): bool = all { fut == Running, fut' = if (ok) Done(conveyed) else Failed,
    binding' = binding, conveyed' = conveyed, created' = created, promised' = promised, delivers' = delivers, derefGot' = derefGot }
  action cancel = all { created, (fut == Pending or fut == Running), fut' = Cancelled,
    binding' = binding, conveyed' = conveyed, created' = created, promised' = promised, delivers' = delivers, derefGot' = derefGot }
  pure def terminal(f: F): bool = match f { | Pending => false | Running => false | _ => true }
  action derefFuture = all { created, terminal(fut),
    derefGot' = match fut { | Done(v) => if (v == 0) "0" else if (v == 1) "1" else "2" | Failed => "ExecutionException" | _ => "CancellationException" },
    binding' = binding, conveyed' = conveyed, fut' = fut, created' = created, promised' = promised, delivers' = delivers }
  action deliver(v: int): bool = all { delivers < 2, delivers' = delivers + 1, promised' = if (promised < 0) v else promised,
    binding' = binding, conveyed' = conveyed, fut' = fut, created' = created, derefGot' = derefGot }

  action step = any { create, start, finish(true), finish(false), cancel, derefFuture,
                      nondet v = Set(1, 2).oneOf() any { rebind(v), deliver(v) } }
  val vars = (binding, conveyed, fut, created, promised, delivers, derefGot)

  val futureSeesConveyed = match fut { | Done(v) => v == conveyed | _ => true }
  temporal deliveredOnce = always(orKeep(promised >= 0 implies next(promised) == promised, vars))
  temporal endedStays = always(orKeep(terminal(fut) implies next(fut) == fut, vars))
  temporal derefReturns = (weakFair(start, vars) and weakFair(finish(true), vars)) implies
    always(created implies eventually(terminal(fut)))
}

module contention {
  import atoms(Threads = Set("t1", "t2"), Swaps = 2, Max = 3).*

  run retryTest =
    init.then(call("t1")).then(call("t2")).then(read("t1")).then(read("t2"))
        .then(compute("t1")).then(compute("t2")).then(cas("t1")).then(cas("t2"))
        .then(read("t2")).then(compute("t2")).then(cas("t2"))
        .expect(fCalls == 3 and changes == 2 and value == 2)
  run validatorTest =
    init.then(call("t1")).then(read("t1")).then(compute("t1")).then(cas("t1")).then(notify("t1"))
        .then(call("t1")).then(read("t1")).then(compute("t1")).then(cas("t1")).then(notify("t1"))
        .then(call("t2")).then(read("t2")).then(compute("t2")).then(cas("t2")).then(notify("t2"))
        .then(call("t2")).then(read("t2")).then(compute("t2"))
        .expect(rejected == 1 and value == 3)
  run watchOrderTest =
    init.then(call("t1")).then(read("t1")).then(compute("t1")).then(cas("t1"))
        .then(call("t2")).then(read("t2")).then(compute("t2")).then(cas("t2"))
        .then(notify("t2")).then(notify("t1"))
        .expect(watchLog == [{ old: 1, nu: 2 }, { old: 0, nu: 1 }])
}

module conveyance {
  import futures.*

  run conveyTest = init.then(create).then(rebind(2)).then(start).then(finish(true)).then(derefFuture)
                       .expect(derefGot == "0")
  run cancelTest = init.then(create).then(cancel).then(derefFuture).expect(derefGot == "CancellationException")
  run failTest = init.then(create).then(start).then(finish(false)).then(derefFuture).expect(derefGot == "ExecutionException")
  run deliverTwiceTest = init.then(deliver(1)).then(deliver(2)).expect(promised == 1)
}
