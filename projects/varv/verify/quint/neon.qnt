// -*- mode: quint; -*-
module neon {
  const ND: int

  type DState = Absent | DecidedNeon | HandedOff | DecidedClaude | Started | Designed | FellBack | Overridden | Stopped | Dropped | Failed
  type UState = UNone | ULive | UDone | UFailed | UStopped

  type Decision = {
    st: DState,
    knownTicket: bool,
    lost: bool,
    withdrawn: bool,
    resolvedSnap: int,
    claudeStarted: int,
  }

  type N = {
    ds: int -> Decision,
    utkik: int -> UState,
    claude: int,
    claudeEnded: bool,
    archiveGen: int,
    archived: bool,
    pendingClaude: int,
  }

  var n: N

  val ids = 1.to(ND)
  pure val noDec = { st: Absent, knownTicket: false, lost: false, withdrawn: false, resolvedSnap: 0, claudeStarted: 0 }

  action init = n' = {
    ds: ids.mapBy(_ => noDec),
    utkik: ids.mapBy(_ => UNone),
    claude: 0,
    claudeEnded: false,
    archiveGen: 0,
    archived: false,
    pendingClaude: 0,
  }

  def nextId(d: int): bool =
    n.ds.get(d).st == Absent and ids.forall(e => e < d implies n.ds.get(e).st != Absent)

  pure def designing(x: Decision): bool = x.st.in(Set(DecidedNeon, HandedOff))
  pure def toWithdraw(x: Decision): bool =
    (x.knownTicket or x.lost)
      and x.st.in(Set(FellBack, Overridden, Stopped, Dropped, Failed))
      and not(x.withdrawn)

  def supersedeAll(ds0: int -> Decision, by: int): int -> Decision =
    ids.mapBy(e => if (e != by and designing(ds0.get(e))) { ...ds0.get(e), st: Overridden } else ds0.get(e))

  def startAllowed(c: N): bool = c.claude == 0 or c.claudeEnded

  action startNeonHandedOff(d: int): bool = all {
    nextId(d), startAllowed(n), n.pendingClaude == 0,
    val snap = if (n.archived) n.archiveGen else 0
    val ds1 = n.ds.set(d, { st: HandedOff, knownTicket: true, lost: false, withdrawn: false, resolvedSnap: snap, claudeStarted: 0 })
    n' = { ...n,
           ds: supersedeAll(ds1, d),
           utkik: n.utkik.set(d, ULive),
           claude: 0, claudeEnded: false,
           archived: false },
  }

  action startNeonAnswerLost(d: int, utkikCreated: bool): bool = all {
    nextId(d), startAllowed(n), n.pendingClaude == 0,
    val snap = if (n.archived) n.archiveGen else 0
    val ds1 = n.ds.set(d, { st: FellBack, knownTicket: false, lost: true, withdrawn: false, resolvedSnap: snap, claudeStarted: 1 })
    n' = { ...n,
           ds: supersedeAll(ds1, d),
           utkik: if (utkikCreated) n.utkik.set(d, ULive) else n.utkik,
           claude: d, claudeEnded: false,
           archived: false },
  }

  action startNeonCrashBeforeHandoff(d: int): bool = all {
    nextId(d), startAllowed(n), n.pendingClaude == 0,
    val snap = if (n.archived) n.archiveGen else 0
    val ds1 = n.ds.set(d, { st: DecidedNeon, knownTicket: false, lost: false, withdrawn: false, resolvedSnap: snap, claudeStarted: 0 })
    n' = { ...n, ds: supersedeAll(ds1, d) },
  }

  action startClaudeDecide(d: int): bool = all {
    nextId(d), startAllowed(n), n.pendingClaude == 0,
    val snap = if (n.archived) n.archiveGen else 0
    val ds1 = n.ds.set(d, { st: DecidedClaude, knownTicket: false, lost: false, withdrawn: false, resolvedSnap: snap, claudeStarted: 0 })
    n' = { ...n,
           ds: supersedeAll(ds1, d),
           pendingClaude: d },
  }

  action finishClaudeStart(d: int): bool = all {
    n.pendingClaude == d, n.ds.get(d).st == DecidedClaude,
    if (startAllowed(n))
      val ds1 = n.ds.set(d, { ...n.ds.get(d), st: Started, claudeStarted: n.ds.get(d).claudeStarted + 1 })
      n' = { ...n, ds: ds1, claude: d, claudeEnded: false, archived: false, pendingClaude: 0 }
    else
      n' = { ...n, ds: n.ds.set(d, { ...n.ds.get(d), st: Failed }), pendingClaude: 0 },
  }

  action utkikFinish(d: int): bool = all {
    n.utkik.get(d) == ULive,
    n' = { ...n, utkik: n.utkik.set(d, UDone) },
  }

  action utkikFail(d: int): bool = all {
    n.utkik.get(d) == ULive,
    n' = { ...n, utkik: n.utkik.set(d, UFailed) },
  }

  action utkikStop(d: int): bool = all {
    n.utkik.get(d) == ULive,
    n' = { ...n, utkik: n.utkik.set(d, UStopped) },
  }

  action checkDesign(d: int): bool = {
    val x = n.ds.get(d)
    val u = n.utkik.get(d)
    val archivedDrop = n.archived and x.resolvedSnap != n.archiveGen
    all {
      designing(x),
      any {
        all { archivedDrop, n' = { ...n, ds: n.ds.set(d, { ...x, st: Dropped }) } },
        all {
          not(archivedDrop), x.st == DecidedNeon,
          any {
            n' = { ...n,
                   ds: n.ds.set(d, { ...x, st: HandedOff, knownTicket: true }),
                   utkik: n.utkik.set(d, ULive),
                   claude: 0, claudeEnded: false, archived: false },
            all {
              startAllowed(n),
              n' = { ...n,
                     ds: n.ds.set(d, { ...x, st: FellBack, lost: true, claudeStarted: x.claudeStarted + 1 }),
                     utkik: n.utkik.set(d, ULive),
                     claude: d, claudeEnded: false, archived: false },
            },
            all {
              not(startAllowed(n)),
              n' = { ...n, ds: n.ds.set(d, { ...x, st: Failed, lost: true }) },
            },
          },
        },
        all {
          not(archivedDrop), x.st == HandedOff, u == UFailed,
          if (startAllowed(n))
            n' = { ...n,
                   ds: n.ds.set(d, { ...x, st: FellBack, claudeStarted: x.claudeStarted + 1 }),
                   claude: d, claudeEnded: false, archived: false }
          else
            n' = { ...n, ds: n.ds.set(d, { ...x, st: Failed }) },
        },
        all {
          not(archivedDrop), x.st == HandedOff, u == UStopped,
          n' = { ...n, ds: n.ds.set(d, { ...x, st: Stopped, withdrawn: true }) },
        },
        all {
          not(archivedDrop), x.st == HandedOff, u == UDone,
          n' = { ...n, ds: n.ds.set(d, { ...x, st: Designed }) },
        },
      },
    }
  }

  action withdraw(d: int): bool = all {
    toWithdraw(n.ds.get(d)),
    val u = n.utkik.get(d)
    n' = { ...n,
           ds: n.ds.set(d, { ...n.ds.get(d), withdrawn: true, knownTicket: u != UNone }),
           utkik: if (u == ULive) n.utkik.set(d, UStopped) else n.utkik },
  }

  action cancelThread =
    if (ids.exists(d => designing(n.ds.get(d))))
      n' = { ...n, ds: ids.mapBy(d => if (designing(n.ds.get(d))) { ...n.ds.get(d), st: Stopped } else n.ds.get(d)) }
    else all {
      n.claude != 0,
      n' = { ...n, claude: 0, claudeEnded: false },
    }

  action archiveThread = all {
    not(n.archived), n.archiveGen < 2,
    n' = { ...n, archived: true, archiveGen: n.archiveGen + 1 },
  }

  action claudeEnds = all {
    n.claude != 0, not(n.claudeEnded),
    n' = { ...n, claudeEnded: true },
  }

  action claudeFinishes = all {
    n.claude != 0,
    n' = { ...n, claude: 0, claudeEnded: false },
  }

  action step = any {
    { nondet d = ids.oneOf() any {
        startNeonHandedOff(d),
        { nondet created = Bool.oneOf() startNeonAnswerLost(d, created) },
        startNeonCrashBeforeHandoff(d),
        startClaudeDecide(d),
        finishClaudeStart(d),
        utkikFinish(d), utkikFail(d), utkikStop(d),
        checkDesign(d), withdraw(d),
      } },
    cancelThread, archiveThread, claudeEnds, claudeFinishes,
  }

  val liveDesigns = ids.filter(d => designing(n.ds.get(d)))
  val liveOwners = liveDesigns.size() + (if (n.claude != 0 and not(n.claudeEnded)) 1 else 0)

  val oneOwnerPerThread = liveOwners <= 1
  val fallbackAtMostOnce = ids.forall(d => n.ds.get(d).claudeStarted <= 1)
  val noLiveDecidedSuperseded = ids.forall(d =>
    designing(n.ds.get(d)) implies not(ids.exists(e => e > d and n.ds.get(e).st.in(Set(HandedOff, Started)))))

  temporal noFallbackAfterArchive = always(orKeep(ids.forall(d =>
    (n.archived and n.ds.get(d).resolvedSnap != n.archiveGen and designing(n.ds.get(d)))
      implies next(n.ds.get(d).st) != FellBack), n))

  temporal fairness = ids.forall(d => weakFair(withdraw(d), n))
  temporal ticketsEventuallyWithdrawn = fairness implies ids.forall(d =>
    always((n.utkik.get(d) == ULive and not(designing(n.ds.get(d)))) implies eventually(n.utkik.get(d) != ULive)))
}

module dispatch {
  import neon(ND = 2).*

  run answerLostWithdrawnTest =
    init
      .then(startNeonAnswerLost(1, true))
      .expect(n.claude == 1 and n.utkik.get(1) == ULive and toWithdraw(n.ds.get(1)))
      .then(withdraw(1))
      .expect(n.utkik.get(1) == UStopped and n.ds.get(1).withdrawn)

  run archiveDropsDesignTest =
    init
      .then(startNeonHandedOff(1))
      .then(archiveThread)
      .then(checkDesign(1))
      .expect(n.ds.get(1).st == Dropped and toWithdraw(n.ds.get(1)))
      .then(withdraw(1))
      .expect(n.utkik.get(1) == UStopped)

  run supersedeBeforeClaudeTest =
    init
      .then(startNeonHandedOff(1))
      .then(startClaudeDecide(2))
      .expect(n.ds.get(1).st == Overridden and n.ds.get(2).st == DecidedClaude)
      .then(finishClaudeStart(2))
      .expect(n.claude == 2 and n.ds.get(2).st == Started)
}
