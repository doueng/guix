module resume {
  const Recheck: bool
  const Reports: bool
  const ReadsRecords: bool

  type Prog = None | Starting | Running
  type Look = Idle | Pending | Done

  type Pane = {
    up: bool,
    prog: Prog,
    resumed: bool,
    record: bool,
    tried: bool,
    fresh: bool,
    state: bool,
    ranAtStop: bool,
    look: Look,
    killed: bool,
    lost: bool,
  }

  var p: Pane

  action init = p' = {
    up: true, prog: None, resumed: false, record: false, tried: false, fresh: false,
    state: true, ranAtStop: false, look: Done, killed: false, lost: false,
  }

  action start = all {
    p.up, p.prog == None,
    p' = { ...p, prog: Running, resumed: false, record: true, tried: false, fresh: true, state: true },
  }

  action quit = all {
    p.up, p.prog == Running,
    p' = { ...p, prog: None, resumed: false, record: false, fresh: false },
  }

  action forget = all { p.state, p' = { ...p, state: false } }

  action stop = all {
    p.up,
    p' = { ...p, up: false, prog: None, resumed: false, fresh: false, ranAtStop: p.prog == Running },
  }

  action restart = {
    val can = p.record and p.state
    val go = can and not(p.tried)
    all {
      not(p.up),
      p' = { ...p, up: true, prog: if (go) Starting else None, resumed: go, record: go, tried: can,
             fresh: false, lost: p.lost or (can and p.tried and p.ranAtStop), ranAtStop: false, look: Idle },
    }
  }

  action started = all {
    p.up, p.prog == Starting,
    p' = { ...p, prog: Running, fresh: Reports, tried: if (Reports) false else p.tried },
  }

  pure def replaced(q: Pane): Pane =
    { ...q, prog: None, record: false, fresh: false, resumed: false, look: Done,
      killed: q.killed or (q.prog != None and q.resumed) }

  def looksBare(bareAfterStart: bool): bool =
    p.prog == None or p.prog == Starting or (p.prog == Running and p.resumed and bareAfterStart)

  action firstLook(bareAfterStart: bool): bool = all {
    p.up, p.look == Idle,
    p' = if (not(looksBare(bareAfterStart))) { ...p, look: Done }
         else if (Recheck) { ...p, look: Pending }
         else replaced(p),
  }

  action secondLook(bareAfterStart: bool): bool = all {
    p.up, p.look == Pending, p.prog != Starting,
    p' = if ((ReadsRecords and p.fresh) or not(looksBare(bareAfterStart))) { ...p, look: Done } else replaced(p),
  }

  action step = any {
    start, quit, forget, stop, restart, started,
    nondet b = Bool.oneOf()
    any { firstLook(b), secondLook(b) },
  }

  val noKilledResume = not(p.killed)
  val noLostResume = not(p.lost)
  val typeOK = (p.resumed implies p.prog != None) and (not(p.up) implies p.prog == None)
}

module fixed {
  import resume(Recheck = true, Reports = true, ReadsRecords = true).*

  run resumedTwiceTest =
    init.then(start).then(stop).then(restart)
      .then(firstLook(true)).then(started).then(secondLook(true))
      .expect(p.prog == Running and p.look == Done and noKilledResume)
      .then(stop).then(restart).then(started)
      .expect(p.prog == Running and noLostResume)

  run stateGoneTest =
    init.then(start).then(forget).then(stop).then(restart)
      .expect(p.prog == None and not(p.resumed))
      .then(firstLook(false)).then(secondLook(false))
      .expect(p.look == Done and noKilledResume)
}

module before {
  import resume(Recheck = false, Reports = false, ReadsRecords = true).*

  run killedWhileStartingTest =
    init.then(start).then(stop).then(restart).then(firstLook(false))
      .expect(not(noKilledResume))

  run alreadyTriedTest =
    init.then(start).then(stop).then(restart).then(started).then(stop).then(restart)
      .expect(p.prog == None and not(noLostResume))
}

module silent {
  import resume(Recheck = true, Reports = false, ReadsRecords = true).*

  run silentKilledTest =
    init.then(start).then(stop).then(restart).then(firstLook(true)).then(started).then(secondLook(true))
      .expect(not(noKilledResume))
}

module rev18 {
  import resume(Recheck = true, Reports = true, ReadsRecords = false).*

  run unreadRecordTest =
    init.then(start).then(stop).then(restart).then(firstLook(true)).then(started).then(secondLook(true))
      .expect(not(noKilledResume))
}
