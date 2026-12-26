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

module bugfix {
  type Phase = Reproduce | Diagnose | Implement | Verify
  type Status = Active | Done | Blocked | Abandoned
  type Outcome = Pass | Fail | Pending

  var status: Status
  var phase: Phase
  var visits: Phase -> int
  var observing: bool
  var landed: bool

  pure val cap = 3
  pure val phases = Set(Reproduce, Diagnose, Implement, Verify)
  pure def nextOf(p: Phase): Phase = match p {
    | Reproduce => Diagnose
    | Diagnose => Implement
    | Implement => Verify
    | Verify => Verify
  }
  pure def onFail(p: Phase): Phase = if (p == Verify) Implement else p

  action init = {
    nondet obs = Bool.oneOf()
    all {
      status' = Active,
      phase' = Reproduce,
      visits' = phases.mapBy(p => if (p == Reproduce) 1 else 0),
      observing' = obs,
      landed' = false,
    }
  }

  action attest(o: Outcome): bool = all {
    status == Active,
    val eff = if (phase == Diagnose and observing and o == Fail) Pass else o
    val nextP = if (eff == Pass) nextOf(phase) else onFail(phase)
    val nextV = visits.get(nextP) + 1
    all {
      observing' = observing, landed' = landed,
      status' = if (eff == Pending) status
                else if (eff == Pass and phase == Verify) Done
                else if (nextV > cap) Blocked
                else status,
      phase' = if (eff == Pending or (eff == Pass and phase == Verify) or nextV > cap) phase else nextP,
      visits' = if (eff == Pending or (eff == Pass and phase == Verify) or nextV > cap) visits else visits.set(nextP, nextV),
    },
  }

  action observeEnds = all {
    observing, observing' = false,
    status' = status, phase' = phase, visits' = visits, landed' = landed,
  }

  action abandon = all {
    status.in(Set(Active, Blocked)),
    status' = Abandoned,
    phase' = phase, visits' = visits, observing' = observing, landed' = landed,
  }

  action land(override: bool): bool = all {
    not(landed), override or status.in(Set(Done, Abandoned)),
    landed' = true,
    status' = if (status.in(Set(Active, Blocked))) Abandoned else status,
    phase' = phase, visits' = visits, observing' = observing,
  }

  action step = any {
    abandon, observeEnds,
    nondet o = Set(Pass, Fail, Pending).oneOf() attest(o),
    nondet ov = Bool.oneOf() land(ov),
  }

  val visitsWithinCap = phases.forall(p => visits.get(p) <= cap)
  val landsSettled = landed implies status.in(Set(Done, Abandoned))

  temporal settled = always(orKeep(and {
    status.in(Set(Done, Abandoned)) implies next(status) == status,
    status == Blocked implies next(status).in(Set(Blocked, Abandoned)),
  }, (status, phase, visits, observing, landed)))

  temporal followsWorkflow = always(orKeep(
    next(phase) != phase implies next(phase).in(Set(nextOf(phase), onFail(phase))),
    (status, phase, visits, observing, landed)))

  temporal visitsGrow = always(orKeep(
    phases.forall(p => next(visits).get(p) >= visits.get(p)),
    (status, phase, visits, observing, landed)))

  run observingFailPassesDiagnoseTest = {
    all {
      status' = Active, phase' = Reproduce,
      visits' = phases.mapBy(p => if (p == Reproduce) 1 else 0),
      observing' = true, landed' = false,
    }
      .then(attest(Pass))
      .expect(phase == Diagnose)
      .then(attest(Fail))
      .expect(phase == Implement and visits.get(Diagnose) == 1)
  }

  run expiredObserveBlocksDiagnoseTest = {
    all {
      status' = Active, phase' = Reproduce,
      visits' = phases.mapBy(p => if (p == Reproduce) 1 else 0),
      observing' = true, landed' = false,
    }
      .then(attest(Pass)).then(observeEnds).then(attest(Fail))
      .expect(phase == Diagnose and visits.get(Diagnose) == 2)
  }
}

module quick {
  type Status = Active | Done | Blocked | Abandoned
  type Outcome = Pass | Fail | Pending

  var status: Status
  var visits: int
  var landed: bool

  pure val cap = 3

  action init = all { status' = Active, visits' = 1, landed' = false }

  action attest(o: Outcome): bool = all {
    status == Active, landed' = landed,
    status' = if (o == Pending) status
              else if (o == Pass) Done
              else if (visits + 1 > cap) Blocked
              else status,
    visits' = if (o == Fail and visits + 1 <= cap) visits + 1 else visits,
  }

  action abandon = all {
    status.in(Set(Active, Blocked)), status' = Abandoned, visits' = visits, landed' = landed,
  }

  action land(override: bool): bool = all {
    not(landed), override or status.in(Set(Done, Abandoned)),
    landed' = true,
    status' = if (status.in(Set(Active, Blocked))) Abandoned else status,
    visits' = visits,
  }

  action step = any {
    abandon,
    nondet o = Set(Pass, Fail, Pending).oneOf() attest(o),
    nondet ov = Bool.oneOf() land(ov),
  }

  val visitsWithinCap = visits <= cap
  val landsSettled = landed implies status.in(Set(Done, Abandoned))

  temporal settled = always(orKeep(and {
    status.in(Set(Done, Abandoned)) implies next(status) == status,
    status == Blocked implies next(status).in(Set(Blocked, Abandoned)),
  }, (status, visits, landed)))

  temporal visitsGrow = always(orKeep(next(visits) >= visits, (status, visits, landed)))

  run singlePhasePassLandsTest =
    init.then(attest(Fail)).expect(visits == 2 and status == Active)
      .then(attest(Pass)).expect(status == Done)
      .then(land(false)).expect(landed and status == Done)
}

module reviewVents {
  type Phase = Implement | Verify | Review
  type Status = Active | Done | Blocked | Abandoned
  type Verdict = NoVerdict | VPass | VFail

  var status: Status
  var phase: Phase
  var visits: Phase -> int
  var diffGen: int
  var vKind: Verdict
  var vEarly: bool
  var vDiff: int
  var vVisit: int
  var fixWorkflow: bool
  var ventsOpen: bool
  var landed: bool
  var workerLanded: bool

  pure val cap = 2
  pure val maxDiff = 2
  pure val phases = Set(Implement, Verify, Review)
  pure def nextOf(p: Phase): Phase = match p {
    | Implement => Verify
    | Verify => Review
    | Review => Review
  }
  pure def onFail(p: Phase): Phase = if (p == Review) Implement else p

  def hasCurrentVerdict: bool = vKind != NoVerdict and vVisit == visits.get(Review)
  def staleFail: bool = phase == Review and hasCurrentVerdict and vKind == VFail and vDiff != diffGen
  def staleEarly: bool = phase == Review and hasCurrentVerdict and vEarly and vDiff != diffGen

  action init = {
    nondet fix = Bool.oneOf()
    nondet vo = Bool.oneOf()
    all {
      status' = Active,
      phase' = Implement,
      visits' = phases.mapBy(p => if (p == Implement) 1 else 0),
      diffGen' = 1,
      vKind' = NoVerdict, vEarly' = false, vDiff' = 0, vVisit' = 0,
      fixWorkflow' = fix, ventsOpen' = vo,
      landed' = false, workerLanded' = false,
    }
  }

  action editDiff = all {
    status == Active, diffGen < maxDiff,
    diffGen' = diffGen + 1,
    status' = status, phase' = phase, visits' = visits,
    vKind' = vKind, vEarly' = vEarly, vDiff' = vDiff, vVisit' = vVisit,
    fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen, landed' = landed, workerLanded' = workerLanded,
  }

  action earlyReview(pass: bool): bool = all {
    status == Active, phase.in(Set(Implement, Verify)),
    vKind' = if (pass) VPass else VFail,
    vEarly' = true,
    vDiff' = diffGen,
    vVisit' = visits.get(Review) + 1,
    status' = status, phase' = phase, visits' = visits, diffGen' = diffGen,
    fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen, landed' = landed, workerLanded' = workerLanded,
  }

  action review(pass: bool): bool = all {
    status == Active, phase == Review,
    vKind' = if (pass) VPass else VFail,
    vEarly' = false,
    vDiff' = diffGen,
    vVisit' = visits.get(Review),
    status' = status, phase' = phase, visits' = visits, diffGen' = diffGen,
    fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen, landed' = landed, workerLanded' = workerLanded,
  }

  action attestNonReview(pass: bool): bool = all {
    status == Active, phase.in(Set(Implement, Verify)),
    val nextP = if (pass) nextOf(phase) else phase
    val nextV = visits.get(nextP) + 1
    all {
      status' = if (nextV > cap) Blocked else status,
      phase' = if (nextV > cap) phase else nextP,
      visits' = if (nextV > cap) visits else visits.set(nextP, nextV),
      diffGen' = diffGen, vKind' = vKind, vEarly' = vEarly, vDiff' = vDiff, vVisit' = vVisit,
      fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen, landed' = landed, workerLanded' = workerLanded,
    },
  }

  action attestReview = all {
    status == Active, phase == Review,
    not(staleFail),
    val pending = not(hasCurrentVerdict) or staleEarly
    val pass = not(pending) and vKind == VPass
    val nextV = visits.get(Implement) + 1
    all {
      status' = if (pending) status
                else if (pass) Done
                else if (nextV > cap) Blocked
                else status,
      phase' = if (pending or pass or nextV > cap) phase else Implement,
      visits' = if (pending or pass or nextV > cap) visits else visits.set(Implement, nextV),
      diffGen' = diffGen, vKind' = vKind, vEarly' = vEarly, vDiff' = vDiff, vVisit' = vVisit,
      fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen, landed' = landed, workerLanded' = workerLanded,
    },
  }

  action closeVents = all {
    ventsOpen, ventsOpen' = false,
    status' = status, phase' = phase, visits' = visits, diffGen' = diffGen,
    vKind' = vKind, vEarly' = vEarly, vDiff' = vDiff, vVisit' = vVisit,
    fixWorkflow' = fixWorkflow, landed' = landed, workerLanded' = workerLanded,
  }

  action abandon = all {
    status.in(Set(Active, Blocked)), status' = Abandoned,
    phase' = phase, visits' = visits, diffGen' = diffGen,
    vKind' = vKind, vEarly' = vEarly, vDiff' = vDiff, vVisit' = vVisit,
    fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen, landed' = landed, workerLanded' = workerLanded,
  }

  action workerLand(overrideApproved: bool): bool = all {
    not(landed),
    overrideApproved or status.in(Set(Done, Abandoned)),
    fixWorkflow implies not(ventsOpen),
    landed' = true, workerLanded' = true,
    status' = if (status.in(Set(Active, Blocked))) Abandoned else status,
    phase' = phase, visits' = visits, diffGen' = diffGen,
    vKind' = vKind, vEarly' = vEarly, vDiff' = vDiff, vVisit' = vVisit,
    fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen,
  }

  action personLand(override: bool): bool = all {
    not(landed),
    override or status.in(Set(Done, Abandoned)),
    landed' = true, workerLanded' = workerLanded,
    status' = if (status.in(Set(Active, Blocked))) Abandoned else status,
    phase' = phase, visits' = visits, diffGen' = diffGen,
    vKind' = vKind, vEarly' = vEarly, vDiff' = vDiff, vVisit' = vVisit,
    fixWorkflow' = fixWorkflow, ventsOpen' = ventsOpen,
  }

  action step = any {
    editDiff, attestReview, closeVents, abandon,
    nondet b = Bool.oneOf() any { earlyReview(b), review(b), attestNonReview(b), workerLand(b), personLand(b) },
  }

  val visitsWithinCap = phases.forall(p => visits.get(p) <= cap)
  val landsSettled = landed implies status.in(Set(Done, Abandoned))
  val workerLandsVentsClosed = workerLanded implies (fixWorkflow implies not(ventsOpen))

  temporal settled = always(orKeep(and {
    status.in(Set(Done, Abandoned)) implies next(status) == status,
    status == Blocked implies next(status).in(Set(Blocked, Abandoned)),
  }, (status, phase, visits, diffGen, vKind, vEarly, vDiff, vVisit, fixWorkflow, ventsOpen, landed, workerLanded)))

  temporal visitsGrow = always(orKeep(
    phases.forall(p => next(visits).get(p) >= visits.get(p)),
    (status, phase, visits, diffGen, vKind, vEarly, vDiff, vVisit, fixWorkflow, ventsOpen, landed, workerLanded)))

  temporal noStaleEarlyPass = always(orKeep(
    staleEarly implies next(status) != Done,
    (status, phase, visits, diffGen, vKind, vEarly, vDiff, vVisit, fixWorkflow, ventsOpen, landed, workerLanded)))

  temporal noStaleFailVisit = always(orKeep(
    staleFail implies (next(visits) == visits and next(phase) == phase),
    (status, phase, visits, diffGen, vKind, vEarly, vDiff, vVisit, fixWorkflow, ventsOpen, landed, workerLanded)))

  run staleEarlyReviewBecomesPendingTest = {
    all {
      status' = Active, phase' = Implement,
      visits' = phases.mapBy(p => if (p == Implement) 1 else 0),
      diffGen' = 1, vKind' = NoVerdict, vEarly' = false, vDiff' = 0, vVisit' = 0,
      fixWorkflow' = true, ventsOpen' = false, landed' = false, workerLanded' = false,
    }
      .then(earlyReview(true))
      .then(editDiff)
      .then(attestNonReview(true)).then(attestNonReview(true))
      .expect(phase == Review and staleEarly)
      .then(attestReview)
      .expect(status == Active and phase == Review)
  }

  run staleFailRefusedTest = {
    all {
      status' = Active, phase' = Implement,
      visits' = phases.mapBy(p => if (p == Implement) 1 else 0),
      diffGen' = 1, vKind' = NoVerdict, vEarly' = false, vDiff' = 0, vVisit' = 0,
      fixWorkflow' = true, ventsOpen' = false, landed' = false, workerLanded' = false,
    }
      .then(attestNonReview(true)).then(attestNonReview(true))
      .then(review(false)).then(editDiff)
      .expect(staleFail)
      .then(attestReview).fail()
  }

  run openVentsBlocksWorkerLandTest = {
    all {
      status' = Done, phase' = Review,
      visits' = phases.mapBy(_ => 1),
      diffGen' = 1, vKind' = VPass, vEarly' = false, vDiff' = 1, vVisit' = 1,
      fixWorkflow' = true, ventsOpen' = true, landed' = false, workerLanded' = false,
    }
      .then(workerLand(false)).fail()
  }
}
