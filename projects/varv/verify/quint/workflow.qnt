// -*- mode: quint; -*-
module workflow {
  const Attesters: Set[str]
  const Cap: int

  type Phase = Implement | Verify | Review
  type Status = Active | Done | Blocked | Abandoned
  type Outcome = Pass | Fail | Pending
  type Pc = Idle | Gates
  type Event = NoEvent(Phase) | DoneEvent(Phase) | BlockEvent(Phase) | EnterEvent((Phase, int))
  type Decided = { e: Event, read: (Phase, int) }

  var status: Status
  var phase: Phase
  var visits: Phase -> int
  var pc: str -> Pc
  var decided: str -> Decided
  var landing: bool
  var landed: bool

  pure val phases = Set(Implement, Verify, Review)
  pure val start = Implement
  pure def last(p: Phase): bool = p == Review
  pure def nextOf(p: Phase): Phase = match p {
    | Implement => Verify
    | Verify => Review
    | Review => Review
  }
  pure def onFail(p: Phase): Phase = if (p == Review) Implement else p

  action init = all {
    status' = Active,
    phase' = start,
    visits' = phases.mapBy(p => if (p == start) 1 else 0),
    pc' = Attesters.mapBy(_ => Idle),
    decided' = Attesters.mapBy(_ => { e: NoEvent(start), read: (start, 1) }),
    landing' = false,
    landed' = false,
  }

  def enter(p: Phase): Event =
    if (visits.get(p) + 1 > Cap) BlockEvent(p) else EnterEvent((p, visits.get(p) + 1))

  def decide(o: Outcome): Event = match o {
    | Pending => NoEvent(phase)
    | Pass => if (last(phase)) DoneEvent(phase) else enter(nextOf(phase))
    | Fail => enter(onFail(phase))
  }

  action gates(a: str, o: Outcome): bool = all {
    pc.get(a) == Idle, status == Active,
    decided' = decided.set(a, { e: decide(o), read: (phase, visits.get(phase)) }),
    pc' = pc.set(a, Gates),
    status' = status, phase' = phase, visits' = visits, landing' = landing, landed' = landed,
  }
  action beginAttest(a: str): bool = { nondet o = Set(Pass, Fail, Pending).oneOf() gates(a, o) }

  action endAttest(a: str): bool = all {
    pc.get(a) == Gates,
    val d = decided.get(a)
    val moved = status != Active or d.read != (phase, visits.get(phase))
    all {
      pc' = pc.set(a, Idle),
      decided' = decided, landing' = landing, landed' = landed,
      status' = if (moved) status else match d.e {
        | DoneEvent(_) => Done
        | BlockEvent(_) => Blocked
        | _ => status
      },
      phase' = if (moved) phase else match d.e {
        | EnterEvent(pv) => pv._1
        | _ => phase
      },
      visits' = if (moved) visits else match d.e {
        | EnterEvent(pv) => visits.set(pv._1, pv._2)
        | _ => visits
      },
    },
  }

  action abandon = all {
    status.in(Set(Active, Blocked)),
    status' = Abandoned,
    phase' = phase, visits' = visits, pc' = pc, decided' = decided, landing' = landing, landed' = landed,
  }

  action land(override: bool): bool = all {
    not(landed), override or status.in(Set(Done, Abandoned)),
    landing' = false,
    landed' = true,
    status' = if (status.in(Set(Active, Blocked))) Abandoned else status,
    phase' = phase, visits' = visits, pc' = pc, decided' = decided,
  }

  action queueLand(override: bool): bool = all {
    not(landed), not(landing), override or status.in(Set(Done, Abandoned)),
    landing' = true,
    landed' = landed, status' = status, phase' = phase, visits' = visits, pc' = pc, decided' = decided,
  }

  action landQueued = all {
    landing, not(landed),
    landing' = false,
    landed' = true,
    status' = if (status.in(Set(Active, Blocked))) Abandoned else status,
    phase' = phase, visits' = visits, pc' = pc, decided' = decided,
  }

  action landFailed = all {
    landing, not(landed),
    landing' = false,
    landed' = landed, status' = status, phase' = phase, visits' = visits, pc' = pc, decided' = decided,
  }

  action step = any {
    abandon,
    nondet o = Set(true, false).oneOf() land(o),
    nondet o = Set(true, false).oneOf() queueLand(o),
    landQueued,
    landFailed,
    nondet a = Attesters.oneOf()
    any { beginAttest(a), endAttest(a) },
  }

  val visitsWithinCap = phases.forall(p => visits.get(p) <= Cap)

  val landsSettled = landed implies status.in(Set(Done, Abandoned))

  temporal settled = always(orKeep(and {
    status.in(Set(Done, Abandoned)) implies next(status) == status,
    status == Blocked implies next(status).in(Set(Blocked, Abandoned)),
  }, (status, phase, visits, pc, decided, landing, landed)))

  temporal followsWorkflow = always(orKeep(
    next(phase) != phase implies next(phase).in(Set(nextOf(phase), onFail(phase))),
    (status, phase, visits, pc, decided, landing, landed)))

  temporal visitsGrow = always(orKeep(
    phases.forall(p => next(visits).get(p) >= visits.get(p)),
    (status, phase, visits, pc, decided, landing, landed)))
}

module serial {
  import workflow(Attesters = Set("a1"), Cap = 3).*

  run reviewFailTest =
    init
      .then(gates("a1", Pass)).then(endAttest("a1"))
      .then(gates("a1", Pass)).then(endAttest("a1"))
      .expect(phase == Review)
      .then(gates("a1", Fail)).then(endAttest("a1"))
      .expect(phase == Implement and visits.get(Implement) == 2)

  run landAfterGatesTest =
    init
      .then(gates("a1", Pass)).then(endAttest("a1"))
      .then(gates("a1", Pass)).then(endAttest("a1"))
      .then(gates("a1", Pass)).then(endAttest("a1"))
      .expect(status == Done)
      .then(land(false))
      .expect(landed and status == Done)
  run overrideAbandonsTest =
    init.then(land(true)).expect(landed and status == Abandoned)

  run queuedOverrideAbandonsTest =
    init.then(queueLand(true))
      .expect(landing and not(landed) and status == Active)
      .then(landQueued)
      .expect(not(landing) and landed and status == Abandoned)

  run queuedLandFailedRetriesTest =
    init.then(queueLand(true)).then(landFailed)
      .expect(not(landing) and not(landed) and status == Active)
}

module change {
  import workflow(Attesters = Set("a1", "a2"), Cap = 3).*

  run staleAttestTest =
    init
      .then(gates("a1", Pass)).then(gates("a2", Pass))
      .then(endAttest("a1"))
      .then(endAttest("a2"))
      .expect(phase == Verify and visits.get(Verify) == 1 and pc.get("a2") == Idle)
}
