// -*- mode: quint; -*-
// A wf run of the change workflow, from desktop/build/varv/src/varv/workflow.clj
// and src/varv/workflows/change.edn. The journal is the state: fold-event
// applies each appended line. attest! is two steps, because it reads the
// journal (current), runs the phase's gates (run-gates, which runs the :check
// command and can take minutes), and only then appends the :attest line and
// the events that decide computed from what it read, under the run's lock and
// only if the run is still where it read it.
//
// change.edn has :cascade: after a pass, attest! goes straight on to the next
// phase that has gates, as one more gates/endAttest pair by the same caller.
// A fail in a phase it cascaded into appends no events, which is NoEvent
// here, the same as Pending, so the actions below cover the cascade.
module workflow {
  const Attesters: Set[str]  // concurrent `wf attest` calls
  const Cap: int             // default-max-visits

  type Phase = Implement | Verify | Review
  type Status = Active | Done | Blocked | Abandoned
  type Outcome = Pass | Fail | Pending
  type Pc = Idle | Gates
  // The event an attest computed. Each carries the phase it names, as the
  // journal line does.
  type Event = NoEvent(Phase) | DoneEvent(Phase) | BlockEvent(Phase) | EnterEvent((Phase, int))
  // What an attest decided, and the phase and visit it read.
  type Decided = { e: Event, read: (Phase, int) }

  var status: Status
  var phase: Phase
  var visits: Phase -> int
  var pc: str -> Pc
  var decided: str -> Decided
  // super finish*: the Worker that owns this run landed its revision.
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
    landed' = false,
  }

  // enter
  def enter(p: Phase): Event =
    if (visits.get(p) + 1 > Cap) BlockEvent(p) else EnterEvent((p, visits.get(p) + 1))

  // decide: the event that follows an attest, or none.
  def decide(o: Outcome): Event = match o {
    | Pending => NoEvent(phase)
    | Pass => if (last(phase)) DoneEvent(phase) else enter(nextOf(phase))
    | Fail => enter(onFail(phase))
  }

  // attest!, first half: current, the :active check, run-gates with
  // outcome o, decide.
  action gates(a: str, o: Outcome): bool = all {
    pc.get(a) == Idle, status == Active,
    decided' = decided.set(a, { e: decide(o), read: (phase, visits.get(phase)) }),
    pc' = pc.set(a, Gates),
    status' = status, phase' = phase, visits' = visits, landed' = landed,
  }
  action beginAttest(a: str): bool = { nondet o = Set(Pass, Fail, Pending).oneOf() gates(a, o) }

  // attest!, second half, one step because it runs under `locked`: current
  // again, then append! of the events, each folded by fold-event, or nothing
  // when the run moved.
  action endAttest(a: str): bool = all {
    pc.get(a) == Gates,
    val d = decided.get(a)
    val moved = status != Active or d.read != (phase, visits.get(phase))
    all {
      pc' = pc.set(a, Idle),
      decided' = decided, landed' = landed,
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

  // abandon!, under `locked`
  action abandon = all {
    status.in(Set(Active, Blocked)),
    status' = Abandoned,
    phase' = phase, visits' = visits, pc' = pc, decided' = decided, landed' = landed,
  }

  // super finish* and decide* :finish-worker! :done, landing-gate!: a
  // Worker's super-done! lands only once its run is done or abandoned. The
  // person's :override lands past an unfinished run, and the finish's
  // :close-wf effect (wf-close!) then abandons it, one step here.
  action land(override: bool): bool = all {
    not(landed), override or status.in(Set(Done, Abandoned)),
    landed' = true,
    status' = if (status.in(Set(Active, Blocked))) Abandoned else status,
    phase' = phase, visits' = visits, pc' = pc, decided' = decided,
  }

  action step = any {
    abandon,
    nondet o = Set(true, false).oneOf() land(o),
    nondet a = Attesters.oneOf()
    any { beginAttest(a), endAttest(a) },
  }

  // Rules

  val visitsWithinCap = phases.forall(p => visits.get(p) <= Cap)

  // A landed Worker's run is settled: its gates passed, or it was abandoned
  // (by hand or by the person's override), never left active or blocked.
  val landsSettled = landed implies status.in(Set(Done, Abandoned))

  // A done or abandoned run stays so, and a blocked run can only be abandoned.
  temporal settled = always(orKeep(and {
    status.in(Set(Done, Abandoned)) implies next(status) == status,
    status == Blocked implies next(status).in(Set(Blocked, Abandoned)),
  }, (status, phase, visits, pc, decided, landed)))

  // The run moves only along the workflow from the phase it is in: to the
  // phase's :next after a pass, or its :on-fail after a fail.
  temporal followsWorkflow = always(orKeep(
    next(phase) != phase implies next(phase).in(Set(nextOf(phase), onFail(phase))),
    (status, phase, visits, pc, decided, landed)))

  // A phase's visit count never goes back, so verdict-for never matches a
  // verdict recorded for an earlier visit.
  temporal visitsGrow = always(orKeep(
    phases.forall(p => next(visits).get(p) >= visits.get(p)),
    (status, phase, visits, pc, decided, landed)))
}

// Workflow.serial: one `wf attest` at a time.
module serial {
  import workflow(Attesters = Set("a1"), Cap = 3).*

  // A fail in review goes back to implement for a second visit.
  run reviewFailTest =
    init
      .then(gates("a1", Pass)).then(endAttest("a1"))
      .then(gates("a1", Pass)).then(endAttest("a1"))
      .expect(phase == Review)
      .then(gates("a1", Fail)).then(endAttest("a1"))
      .expect(phase == Implement and visits.get(Implement) == 2)

  // f58: super-done! cannot land while the run is active; it lands once the
  // gates passed, and the person's override lands past them.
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
}

// Workflow.change: two `wf attest` calls that overlap.
module change {
  import workflow(Attesters = Set("a1", "a2"), Cap = 3).*

  // Two attests read the same phase; only the first to finish moves the run.
  run staleAttestTest =
    init
      .then(gates("a1", Pass)).then(gates("a2", Pass))
      .then(endAttest("a1"))
      .then(endAttest("a2"))
      .expect(phase == Verify and visits.get(Verify) == 1 and pc.get("a2") == Idle)
}
