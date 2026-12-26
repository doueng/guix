// -*- mode: quint; -*-
module super {
  const NW: int
  const Threads: Set[str]
  const Cap: int
  const MaxAsks: int
  const MaxReplies: int
  const Chat: bool
  const Landing: bool
  const AutoResume: bool
  const MaxAutoResumes: int

  type WState = Absent | Queued | Starting | Working | Cancelling | Done | Failed | Cancelled
  type AskSt = NoAskSt | Open | Superseded | Sent | Dismissed | Answered
  type ReplySt = NoReplySt | RSent | RClosed | RAnswered
  type CSig = NoSig | Owed | Taken

  type Ask = { st: AskSt, worker: int, thread: str, stopped: bool, typed: bool }
  type Reply = { st: ReplySt, thread: str, picks: Set[int], to: int, taken: bool }

  type Super = {
    wstate: int -> WState,
    wthread: int -> str,
    launched: int -> bool,
    held: int -> bool,
    tworker: str -> int,
    resolved: str -> bool,
    asks: int -> Ask,
    replies: int -> Reply,
    ended: int -> bool,
    tentative: int -> bool,
    autoResumes: int -> int,
    paused: int -> bool,
    landing: int -> bool,
    busy: int -> bool,
    hbusy: int -> bool,
    fresh: int -> bool,
    csig: int -> CSig,
  }

  var s: Super

  val workers = 1.to(NW)
  val askIds = 1.to(MaxAsks)
  val replyIds = 1.to(MaxReplies)
  pure val none = 0
  pure val noThread = "none"
  pure val active = Set(Starting, Working, Cancelling)
  pure val running = Set(Starting, Working)
  pure val finished = Set(Done, Failed, Cancelled)
  pure val noAsk = { st: NoAskSt, worker: none, thread: noThread, stopped: false, typed: false }
  pure val noReply = { st: NoReplySt, thread: noThread, picks: Set(), to: none, taken: false }

  action init = s' = {
    wstate: workers.mapBy(_ => Absent),
    wthread: workers.mapBy(_ => noThread),
    launched: workers.mapBy(_ => false),
    held: workers.mapBy(_ => false),
    tworker: Threads.mapBy(_ => none),
    resolved: Threads.mapBy(_ => false),
    asks: askIds.mapBy(_ => noAsk),
    replies: replyIds.mapBy(_ => noReply),
    ended: workers.mapBy(_ => false),
    tentative: workers.mapBy(_ => false),
    autoResumes: workers.mapBy(_ => 0),
    paused: workers.mapBy(_ => false),
    landing: workers.mapBy(_ => false),
    busy: workers.mapBy(_ => false),
    hbusy: workers.mapBy(_ => false),
    fresh: workers.mapBy(_ => false),
    csig: workers.mapBy(_ => NoSig),
  }

  def nextWorker(w: int): bool =
    s.wstate.get(w) == Absent and workers.forall(v => v < w implies s.wstate.get(v) != Absent)
  def nextAsk(a: int): bool =
    s.asks.get(a).st == NoAskSt and askIds.forall(b => b < a implies s.asks.get(b).st != NoAskSt)
  def nextReply(r: int): bool =
    s.replies.get(r).st == NoReplySt and replyIds.forall(q => q < r implies s.replies.get(q).st != NoReplySt)

  def threadWorkers(c: Super, t: str): Set[int] =
    workers.filter(w => c.wthread.get(w) == t and c.wstate.get(w).in(active.union(Set(Queued))))
  pure def ended(c: Super, w: int): bool = c.ended.get(w) and c.wstate.get(w).in(Set(Working, Cancelling))
  def slotWorkers(c: Super): Set[int] =
    workers.filter(w => c.wstate.get(w).in(active) and not(ended(c, w)) and not(c.resolved.get(c.wthread.get(w))))
  def blocked(c: Super, w: int): bool = slotWorkers(c).exclude(Set(w)).size() >= Cap
  def openAsks(c: Super, t: str): Set[int] =
    askIds.filter(a => c.asks.get(a).st == Open and c.asks.get(a).thread == t)
  def setAsks(asks: int -> Ask, ids: Set[int], st: AskSt): int -> Ask =
    askIds.mapBy(a => if (ids.contains(a)) { ...asks.get(a), st: st } else asks.get(a))
  def supersede(c: Super, ws: Set[int]): int -> Ask =
    askIds.mapBy(a => if (ws.contains(c.asks.get(a).worker) and c.asks.get(a).st == Open)
                        { ...c.asks.get(a), st: Superseded } else c.asks.get(a))
  def closeReplies(c: Super, ws: Set[int]): int -> Reply =
    replyIds.mapBy(r => if (c.replies.get(r).st == RSent and ws.contains(c.replies.get(r).to))
                          { ...c.replies.get(r), st: RClosed } else c.replies.get(r))

  def waiting(c: Super, w: int): bool =
    c.wstate.get(w) == Working
      and askIds.exists(a => c.asks.get(a).st == Open and c.asks.get(a).worker == w and c.asks.get(a).stopped)

  action startWorker(w: int, t: str): bool = {
    val olds = threadWorkers(s, t)
    val ws = workers.mapBy(v => if (olds.contains(v)) Failed else s.wstate.get(v))
    val res = s.resolved.set(t, false)
    val slots = workers.filter(v => ws.get(v).in(active)
                                    and not(s.ended.get(v) and ws.get(v).in(Set(Working, Cancelling)))
                                    and not(res.get(s.wthread.get(v))))
    val queue = slots.exclude(Set(w)).size() >= Cap
    all {
      nextWorker(w),
      olds.forall(v => ended(s, v)),
      s' = { ...s,
             wthread: s.wthread.set(w, t),
             resolved: res,
             asks: supersede(s, olds),
             tworker: if (olds.union(Set(none)).contains(s.tworker.get(t))) s.tworker.set(t, none) else s.tworker,
             wstate: ws.set(w, if (queue) Queued else Starting),
             launched: if (queue) s.launched else s.launched.set(w, true),
             paused: workers.mapBy(v => if (olds.contains(v)) false else s.paused.get(v)),
             landing: workers.mapBy(v => if (olds.contains(v)) false else s.landing.get(v)),
             tentative: workers.mapBy(v => if (olds.contains(v)) false else s.tentative.get(v)),
             replies: closeReplies(s, olds) },
    }
  }

  action promoteWorker = {
    val ready = workers.filter(w => s.wstate.get(w) == Queued and not(blocked(s, w)))
    val w = ready.fold(NW + 1, (m, v) => if (v < m) v else m)
    all {
      ready != Set(),
      s' = { ...s, wstate: s.wstate.set(w, Starting), launched: s.launched.set(w, true) },
    }
  }

  action workerPrepared(w: int): bool = all {
    s.launched.get(w), not(s.held.get(w)), s.wstate.get(w).in(active.union(finished)),
    s' = { ...s, held: s.held.set(w, true) },
  }

  action workerRunning(w: int): bool = all {
    s.wstate.get(w) == Starting, s.held.get(w),
    s' = { ...s, wstate: s.wstate.set(w, Working), tworker: s.tworker.set(s.wthread.get(w), w) },
  }

  def workerFinished(c: Super, w: int, outcome: WState): Super = {
    val t = c.wthread.get(w)
    { ...c,
      wstate: c.wstate.set(w, outcome),
      paused: c.paused.set(w, false),
      landing: c.landing.set(w, false),
      tentative: c.tentative.set(w, false),
      asks: supersede(c, Set(w)),
      tworker: if (Set(w, none).contains(c.tworker.get(t))) c.tworker.set(t, none) else c.tworker,
      replies: closeReplies(c, Set(w)) }
  }

  action finishWorker(w: int, outcome: WState): bool = all {
    not(s.wstate.get(w).in(Set(Absent, Cancelling).union(finished))),
    s' = workerFinished(s, w, outcome),
  }

  action queueLanding(w: int): bool = all {
    Landing,
    s.wstate.get(w) == Working,
    not(s.landing.get(w)),
    s' = { ...s, landing: s.landing.set(w, true) },
  }

  action landingSucceeded(w: int): bool = all {
    Landing,
    s.landing.get(w),
    s' = workerFinished(s, w, Done),
  }

  action landingFailed(w: int): bool = all {
    Landing,
    s.landing.get(w),
    s' = { ...s, landing: s.landing.set(w, false) },
  }

  action cancel(w: int): bool = all {
    s.wstate.get(w).in(running.union(Set(Queued))),
    s' = { ...s, wstate: s.wstate.set(w, Cancelling),
                 landing: s.landing.set(w, false),
                 csig: s.csig.set(w, if (s.held.get(w)) Owed else NoSig) },
  }

  action cancelDelivered(w: int): bool = all {
    s.wstate.get(w) == Cancelling, s.csig.get(w) != Owed or s.ended.get(w),
    s' = workerFinished(s, w, Cancelled),
  }

  action takeCancel(w: int): bool = all {
    s.wstate.get(w) == Cancelling, s.csig.get(w) == Owed, not(s.ended.get(w)),
    s' = { ...s, csig: s.csig.set(w, Taken) },
  }

  action ask(w: int, a: int, stopped: bool, sup: Set[int]): bool = {
    val t = s.wthread.get(w)
    all {
      nextAsk(a),
      s.wstate.get(w).in(running), s.tworker.get(t) == w,
      sup.subseteq(openAsks(s, t)),
      s' = { ...s, asks: setAsks(s.asks, sup, Superseded)
                           .set(a, { st: Open, worker: w, thread: t, stopped: stopped, typed: false }) },
    }
  }

  def replySent(c: Super, t: str, r: int, picks: Set[int], dismiss: Set[int], cancelled: Set[int]): Super =
    { ...c,
      replies: c.replies.set(r, { st: RSent, thread: t, picks: picks, to: c.tworker.get(t), taken: false }),
      asks: setAsks(setAsks(c.asks, picks, Sent), dismiss, Dismissed),
      wstate: workers.mapBy(w => if (cancelled.contains(w)) Cancelled else c.wstate.get(w)) }

  action reply(t: str, r: int, picks: Set[int], dismiss: Set[int]): bool = {
    val w = s.tworker.get(t)
    val res = w != none and s.wstate.get(w) == Working and ended(s, w)
    all {
      nextReply(r), w != none,
      picks.subseteq(openAsks(s, t)), dismiss.subseteq(openAsks(s, t)),
      picks.intersect(dismiss) == Set(),
      res implies not(blocked(s, w)),
      s' = replySent(if (res) { ...s, ended: s.ended.set(w, false) } else s, t, r, picks, dismiss, Set()),
    }
  }

  action archive(t: str): bool = {
    val queued = workers.filter(w => s.wthread.get(w) == t and s.wstate.get(w) == Queued)
    val c = { ...s, resolved: s.resolved.set(t, true) }
    all {
      not(s.resolved.get(t)),
      if (openAsks(s, t) != Set() and s.tworker.get(t) != none)
        { nondet r = replyIds.oneOf() all { nextReply(r), s' = replySent(c, t, r, Set(), openAsks(s, t), queued) } }
      else
        s' = { ...c, wstate: workers.mapBy(w => if (queued.contains(w)) Cancelled else s.wstate.get(w)) },
    }
  }

  action take(w: int, r: int): bool = all {
    s.replies.get(r).st == RSent, not(s.replies.get(r).taken),
    s.replies.get(r).to == w, s.wstate.get(w).in(running), not(ended(s, w)),
    s' = { ...s, replies: s.replies.setBy(r, p => { ...p, taken: true }) },
  }

  action answered(w: int, r: int): bool = {
    val p = s.replies.get(r)
    all {
      p.st == RSent, p.taken, s.wstate.get(w).in(active), s.wthread.get(w) == p.thread,
      s' = { ...s, replies: s.replies.set(r, { ...p, st: RAnswered }),
                   asks: setAsks(s.asks, p.picks, Answered) },
    }
  }

  action sessionEnds(w: int): bool = all {
    s.wstate.get(w).in(Set(Working, Cancelling)), not(s.ended.get(w)),
    s' = { ...s,
           ended: s.ended.set(w, true),
           tentative: if (AutoResume) s.tentative.set(w, true) else s.tentative,
           busy: s.busy.set(w, false), hbusy: s.hbusy.set(w, false) },
  }

  action healthConfirmEnded(w: int): bool = all {
    AutoResume,
    ended(s, w), s.tentative.get(w),
    s' = { ...s, tentative: s.tentative.set(w, false) },
  }

  action pauseWorker(w: int): bool = all {
    AutoResume,
    s.wstate.get(w) == Working, not(s.paused.get(w)),
    s' = { ...s, paused: s.paused.set(w, true) },
  }

  action resumePaused(w: int): bool = all {
    AutoResume,
    s.wstate.get(w) == Working, not(ended(s, w)), s.paused.get(w),
    s' = { ...s, paused: s.paused.set(w, false) },
  }

  action autoResume(w: int): bool = all {
    AutoResume,
    ended(s, w), s.wstate.get(w) == Working,
    not(s.tentative.get(w)),
    s.autoResumes.get(w) < MaxAutoResumes,
    not(blocked(s, w)),
    s' = { ...s,
           ended: s.ended.set(w, false),
           tentative: s.tentative.set(w, false),
           paused: s.paused.set(w, false),
           autoResumes: s.autoResumes.set(w, s.autoResumes.get(w) + 1) },
  }

  action turnStarts(w: int, typed: bool): bool = all {
    s.wstate.get(w) == Working, not(ended(s, w)), not(s.busy.get(w)),
    s' = { ...s,
           busy: s.busy.set(w, true),
           asks: if (typed) askIds.mapBy(a => if (s.asks.get(a).st == Open and s.asks.get(a).worker == w)
                                                { ...s.asks.get(a), typed: true } else s.asks.get(a))
                 else s.asks,
           fresh: if (typed) s.fresh.set(w, false) else s.fresh },
  }

  action turnEnds(w: int): bool = all {
    s.busy.get(w),
    s' = { ...s, busy: s.busy.set(w, false) },
  }

  action health(w: int): bool = all {
    s.wstate.get(w) == Working, not(ended(s, w)),
    s' = { ...s,
           hbusy: s.hbusy.set(w, s.busy.get(w)),
           fresh: s.fresh.set(w, true),
           asks: askIds.mapBy(a => if (s.asks.get(a).st == Open and s.asks.get(a).worker == w and s.asks.get(a).typed)
                                     { ...s.asks.get(a), st: Superseded } else s.asks.get(a)) },
  }

  action resumeWorker(w: int): bool = all {
    ended(s, w), s.wstate.get(w) == Working, not(blocked(s, w)),
    s' = { ...s,
           ended: s.ended.set(w, false),
           tentative: s.tentative.set(w, false),
           paused: s.paused.set(w, false),
           autoResumes: s.autoResumes.set(w, 0) },
  }

  action step = any {
    { nondet w = workers.oneOf() nondet t = Threads.oneOf() startWorker(w, t) },
    promoteWorker,
    { nondet w = workers.oneOf()
      any { workerPrepared(w), workerRunning(w), cancel(w), cancelDelivered(w), finishWorker(w, Done), finishWorker(w, Failed) } },
    all { Landing, nondet w = workers.oneOf() any { queueLanding(w), landingSucceeded(w), landingFailed(w) } },
    all { AutoResume, nondet w = workers.oneOf() any { healthConfirmEnded(w), pauseWorker(w), resumePaused(w), autoResume(w) } },
    { nondet w = workers.oneOf() nondet a = askIds.oneOf() nondet stopped = Bool.oneOf()
      nondet sup = askIds.powerset().oneOf() ask(w, a, stopped, sup) },
    { nondet t = Threads.oneOf() nondet r = replyIds.oneOf()
      nondet picks = askIds.powerset().oneOf() nondet dismiss = askIds.powerset().oneOf()
      reply(t, r, picks, dismiss) },
    { nondet t = Threads.oneOf() archive(t) },
    { nondet r = replyIds.oneOf() nondet w = workers.oneOf() answered(w, r) },
    { nondet w = workers.oneOf() any { sessionEnds(w), resumeWorker(w) } },
    all { Chat, nondet w = workers.oneOf() any { health(w), turnEnds(w), nondet typed = Bool.oneOf() turnStarts(w, typed) } },
    { nondet w = workers.oneOf() nondet r = replyIds.oneOf() take(w, r) },
    { nondet w = workers.oneOf() takeCancel(w) },
  }

  val capRespected = slotWorkers(s).filter(w => s.launched.get(w)).size() <= Cap
  val oneWorkerPerThread = Threads.forall(t => threadWorkers(s, t).size() <= 1)
  val openAskHasWorker = askIds.forall(a => s.asks.get(a).st == Open implies s.wstate.get(s.asks.get(a).worker).in(active))
  val stoppedAskWaits = askIds.forall(a => (s.asks.get(a).st == Open and s.asks.get(a).stopped) implies
    (waiting(s, s.asks.get(a).worker) or s.wstate.get(s.asks.get(a).worker) == Cancelling))
  val typedAnswerCloses = askIds.forall(a =>
    (s.asks.get(a).st == Open and s.asks.get(a).typed) implies not(s.fresh.get(s.asks.get(a).worker)))
  val answeredAfterTaken = replyIds.forall(r => s.replies.get(r).st == RAnswered implies s.replies.get(r).taken)
  val noReplyWaitsOnFinished = replyIds.forall(r =>
    s.replies.get(r).st == RSent implies not(s.wstate.get(s.replies.get(r).to).in(finished)))
  val cancelledAfterTold = workers.forall(w =>
    (s.wstate.get(w) == Cancelled and s.csig.get(w) == Owed) implies s.ended.get(w))
  val landingOnlyWhileWorking = workers.forall(w => s.landing.get(w) implies s.wstate.get(w) == Working)
  val autoResumesWithinCap = workers.forall(w => s.autoResumes.get(w) <= MaxAutoResumes)

  temporal noLaunchOnArchived = always(orKeep(workers.forall(w =>
    (s.wstate.get(w) != Starting and next(s.wstate).get(w) == Starting)
      implies not(next(s.resolved).get(next(s.wthread).get(w)))), s))

  temporal autoResumeOnlyConfirmed = always(orKeep(workers.forall(w =>
    (next(s.autoResumes).get(w) > s.autoResumes.get(w))
      implies (ended(s, w) and not(s.tentative.get(w)) and not(next(s.ended).get(w)) and not(next(s.paused).get(w)))), s))

  temporal endedResumeClearsPause = always(orKeep(workers.forall(w =>
    (ended(s, w) and not(next(s.ended).get(w)) and next(s.wstate).get(w) == Working)
      implies not(next(s.paused).get(w))), s))

  temporal fairness = workers.forall(w => and {
    weakFair(cancelDelivered(w), s), weakFair(takeCancel(w), s),
  })
  temporal cancelEnds = fairness implies workers.forall(w =>
    always(s.wstate.get(w) == Cancelling implies eventually(s.wstate.get(w).in(finished))))
}

module asks {
  import super(NW = 2, Threads = Set("T1"), Cap = 1, MaxAsks = 2, MaxReplies = 2,
               Chat = false, Landing = false, AutoResume = false, MaxAutoResumes = 0).*

  run replyTakenThenAnsweredTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(ask(1, 1, true, Set()))
      .expect(waiting(s, 1))
      .then(reply("T1", 1, Set(1), Set()))
      .expect(s.replies.get(1).st == RSent and not(s.replies.get(1).taken))
      .then(take(1, 1)).then(answered(1, 1))
      .expect(s.asks.get(1).st == Answered and not(waiting(s, 1)))

  run replyResumesEndedTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(ask(1, 1, true, Set()))
      .then(sessionEnds(1))
      .expect(s.ended.get(1))
      .then(reply("T1", 1, Set(1), Set()))
      .expect(not(s.ended.get(1)) and s.replies.get(1).st == RSent)
      .then(take(1, 1)).then(answered(1, 1))
      .expect(s.asks.get(1).st == Answered)
}

module cancel {
  import super(NW = 2, Threads = Set("T1"), Cap = 1, MaxAsks = 0, MaxReplies = 0,
               Chat = false, Landing = false, AutoResume = false, MaxAutoResumes = 0).*

  run cancelBeforePreparedTest =
    init
      .then(startWorker(1, "T1")).then(cancel(1))
      .expect(s.csig.get(1) == NoSig)
      .then(cancelDelivered(1)).then(workerPrepared(1))
      .expect(s.wstate.get(1) == Cancelled and s.held.get(1))
}

module chat {
  import super(NW = 1, Threads = Set("T1"), Cap = 1, MaxAsks = 2, MaxReplies = 1,
               Chat = true, Landing = false, AutoResume = false, MaxAutoResumes = 0).*

  run typedOverAskClosesTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(ask(1, 1, true, Set()))
      .then(turnStarts(1, true)).then(health(1))
      .expect(s.asks.get(1).st == Superseded and not(waiting(s, 1)))
}

module workers {
  import super(NW = 3, Threads = Set("T1", "T2", "T3"), Cap = 2, MaxAsks = 0, MaxReplies = 0,
               Chat = false, Landing = false, AutoResume = false, MaxAutoResumes = 0).*

  run capQueuesTest =
    init
      .then(startWorker(1, "T1")).then(startWorker(2, "T2")).then(startWorker(3, "T3"))
      .expect(s.wstate.get(3) == Queued)
      .then(archive("T1")).then(promoteWorker)
      .expect(s.wstate.get(3) == Starting and capRespected)
}

module landing {
  import super(NW = 2, Threads = Set("T1"), Cap = 1, MaxAsks = 0, MaxReplies = 0,
               Chat = false, Landing = true, AutoResume = false, MaxAutoResumes = 0).*

  run queuedLandingCompletesTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(queueLanding(1))
      .expect(s.landing.get(1) and s.wstate.get(1) == Working)
      .then(landingSucceeded(1))
      .expect(not(s.landing.get(1)) and s.wstate.get(1) == Done)

  run cancelAbortsQueuedLandingTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(queueLanding(1))
      .then(cancel(1))
      .expect(not(s.landing.get(1)) and s.wstate.get(1) == Cancelling)
      .then(landingSucceeded(1)).fail()

  run failedLandingRetriesTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(queueLanding(1)).then(landingFailed(1))
      .expect(not(s.landing.get(1)) and s.wstate.get(1) == Working)
}

module autoresume {
  import super(NW = 2, Threads = Set("T1"), Cap = 1, MaxAsks = 0, MaxReplies = 0,
               Chat = false, Landing = false, AutoResume = true, MaxAutoResumes = 2).*

  run tentativeBlocksAutoResumeTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(pauseWorker(1))
      .then(sessionEnds(1))
      .expect(s.tentative.get(1) and s.paused.get(1))
      .then(autoResume(1)).fail()

  run autoResumeAndManualResetTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(pauseWorker(1)).then(sessionEnds(1)).then(healthConfirmEnded(1))
      .then(autoResume(1))
      .expect(not(s.ended.get(1)) and not(s.paused.get(1)) and s.autoResumes.get(1) == 1)
      .then(sessionEnds(1)).then(healthConfirmEnded(1)).then(autoResume(1))
      .expect(s.autoResumes.get(1) == 2)
      .then(sessionEnds(1)).then(healthConfirmEnded(1))
      .then(autoResume(1)).fail()

  run manualResumeUnpausesLiveTest =
    init
      .then(startWorker(1, "T1")).then(workerPrepared(1)).then(workerRunning(1))
      .then(pauseWorker(1)).then(resumePaused(1))
      .expect(not(s.paused.get(1)) and s.autoResumes.get(1) == 0)
}

module limits {
  const NW: int
  const MaxRows: int
  const MaxHits: int

  type WSt = Working | Cancelling | Done | Cancelled
  type RowSt = NoRow | Pending | InMailbox | Taken | Dropped
  type Kind = Brief | Msg | Continue | Cancel
  type Row = { st: RowSt, to: int, kind: Kind }

  type L = {
    wstate: int -> WSt,
    paused: int -> bool,
    interrupted: int -> bool,
    rows: int -> Row,
    nrows: int,
    last: int -> int,
    disorder: bool,
    staggered: bool,
    hits: int,
  }

  var l: L

  val subjects = 0.to(NW)
  val workers = 1.to(NW)
  val rowIds = 1.to(MaxRows)
  pure val noRow = { st: NoRow, to: 0, kind: Msg }

  action init = l' = {
    wstate: subjects.mapBy(_ => Working),

    paused: subjects.mapBy(_ => false),
    interrupted: subjects.mapBy(_ => false),
    rows: rowIds.mapBy(r => if (r <= NW) { st: Pending, to: r, kind: Brief } else noRow),
    nrows: NW,
    last: subjects.mapBy(_ => 0),
    disorder: false,
    staggered: false,
    hits: 0,
  }

  def live(c: L, s: int): bool = c.wstate.get(s).in(Set(Working, Cancelling))
  def resumable(c: L, s: int): bool = c.wstate.get(s) == Working
  def addRow(c: L, dest: int, kind: Kind): L =
    { ...c, nrows: c.nrows + 1, rows: c.rows.set(c.nrows + 1, { st: Pending, to: dest, kind: kind }) }
  def dead(c: L, r: int): bool = c.wstate.get(c.rows.get(r).to).in(Set(Done, Cancelled))
  def held(c: L, r: int): bool = c.paused.get(c.rows.get(r).to) and c.rows.get(r).kind != Cancel

  action msg(s: int): bool = all {
    l.nrows < MaxRows, live(l, s),
    l' = addRow(l, s, Msg),
  }

  action limitHit(s: int): bool = all {
    l.hits < MaxHits,
    l' = { ...(if (resumable(l, s)) { ...l, paused: l.paused.set(s, true), interrupted: l.interrupted.set(s, true) } else l),
           hits: l.hits + 1 },
  }

  def resumed(c: L, s: int, continue: bool): L = {
    val c2 = { ...c, paused: c.paused.set(s, false), staggered: true }
    if (continue and resumable(c, s) and c.nrows < MaxRows) addRow(c2, s, Continue) else c2
  }

  action timerFires(s: int): bool = all {
    l.paused.get(s), resumable(l, s), not(l.staggered),
    l' = resumed(l, s, true),
  }

  action tick: bool = all { l.staggered, l' = { ...l, staggered: false } }

  action resumeNow(s: int): bool = all {
    l.paused.get(s),
    l' = resumed(l, s, true),
  }
  action cancelPause(s: int): bool = all {
    l.paused.get(s),
    l' = { ...resumed(l, s, false), interrupted: l.interrupted.set(s, false) },
  }

  action dispatch: bool = {
    val rows2 = rowIds.mapBy(r => {
      val o = l.rows.get(r)
      if (o.st.in(Set(Pending, InMailbox)) and dead(l, r)) { ...o, st: Dropped }
      else if (o.st == Pending and not(held(l, r))) { ...o, st: InMailbox }
      else o
    })
    all { rows2 != l.rows, l' = { ...l, rows: rows2 } }
  }

  def cancelled(c: L, s: int): bool =
    rowIds.exists(r => c.rows.get(r).to == s and c.rows.get(r).kind == Cancel and c.rows.get(r).st == Taken)

  action take(s: int): bool = {
    val box = rowIds.filter(r => l.rows.get(r).st == InMailbox and l.rows.get(r).to == s)
    val cancels = box.filter(r => l.rows.get(r).kind == Cancel)
    val mine = if (cancels != Set()) cancels else if (cancelled(l, s)) Set() else box
    val mail = mine.filter(r => l.rows.get(r).kind != Cancel)
    all {
      mine != Set(), live(l, s),
      l' = { ...l,
             rows: rowIds.mapBy(r => if (mine.contains(r)) { ...l.rows.get(r), st: Taken } else l.rows.get(r)),
             last: if (mail == Set()) l.last else l.last.set(s, mail.fold(l.last.get(s), (m, r) => if (r > m) r else m)),
             disorder: l.disorder or mail.exists(r => r < l.last.get(s)),
             interrupted: if (mine.exists(r => l.rows.get(r).kind == Continue)) l.interrupted.set(s, false) else l.interrupted },
    }
  }

  action cancel(w: int): bool = all {
    l.wstate.get(w) == Working, l.nrows < MaxRows,
    l' = { ...addRow(l, w, Cancel), wstate: l.wstate.set(w, Cancelling) },
  }

  action cancelDelivered(w: int): bool = all {
    l.wstate.get(w) == Cancelling,
    rowIds.forall(r => (l.rows.get(r).to == w and l.rows.get(r).kind == Cancel) implies l.rows.get(r).st == Taken),
    l' = { ...l, wstate: l.wstate.set(w, Cancelled), paused: l.paused.set(w, false) },
  }

  action finish(w: int): bool = all {
    l.wstate.get(w) == Working,
    l' = { ...l, wstate: l.wstate.set(w, Done), paused: l.paused.set(w, false) },
  }

  action compact(r: int): bool = all {
    l.rows.get(r).st.in(Set(Taken, Dropped)),
    l.rows.get(r).to == 0 or not(live(l, l.rows.get(r).to)),
    l' = { ...l, rows: l.rows.set(r, noRow) },
  }

  action step = any {
    nondet s = subjects.oneOf() any { msg(s), limitHit(s), timerFires(s), resumeNow(s), cancelPause(s), take(s) },
    nondet w = workers.oneOf() any { cancel(w), cancelDelivered(w), finish(w) },
    nondet r = rowIds.oneOf() compact(r),
    dispatch, tick,
  }

  val inOrder = not(l.disorder)
  temporal continueToLive = always(orKeep(rowIds.forall(r =>
    (l.rows.get(r).st == NoRow and next(l.rows.get(r).st) == Pending and next(l.rows.get(r).kind) == Continue)
      implies subjects.exists(s => next(l.rows.get(r).to) == s and l.wstate.get(s) == Working)), l))
  temporal heldWhilePaused = always(orKeep(rowIds.forall(r =>
    (l.rows.get(r).st == Pending and l.rows.get(r).kind != Cancel and l.paused.get(l.rows.get(r).to) and next(l.paused.get(l.rows.get(r).to)))
      implies next(l.rows.get(r).st) != InMailbox), l))
  temporal pauseFailsNothing = always(orKeep(next(l.paused) != l.paused implies
    workers.forall(w => next(l.wstate).get(w) == l.wstate.get(w) or (next(l.wstate).get(w).in(Set(Done, Cancelled)) and not(next(l.paused).get(w)))), l))

  temporal plumbing = and {
    weakFair(dispatch, l),
    subjects.forall(s => weakFair(take(s), l)),
    workers.forall(w => weakFair(cancelDelivered(w), l)),
  }
  temporal clock = and { weakFair(tick, l), subjects.forall(s => weakFair(timerFires(s), l)) }
  temporal cancelEnds = plumbing implies workers.forall(w =>
    always(l.wstate.get(w) == Cancelling implies eventually(l.wstate.get(w) == Cancelled)))
  temporal pauseEnds = (plumbing and clock) implies subjects.forall(s =>
    always(l.paused.get(s) implies eventually(not(l.paused.get(s)))))
  temporal mailArrives = (plumbing and clock) implies rowIds.forall(r =>
    always(l.rows.get(r).st == Pending implies eventually(l.rows.get(r).st.in(Set(Taken, Dropped)))))
  temporal turnContinues = (plumbing and clock) implies subjects.forall(s =>
    always(l.interrupted.get(s) implies eventually(not(l.interrupted.get(s)) or not(live(l, s)) or l.nrows == MaxRows)))
}

module pause {
  import limits(NW = 1, MaxRows = 4, MaxHits = 2).*

  run toolCallLimitTest =
    init.then(dispatch).then(take(1))
      .then(limitHit(1)).then(msg(1)).then(msg(0)).then(dispatch)
      .expect(l.rows.get(2).st == Pending and l.rows.get(3).st == InMailbox)
      .then(timerFires(1)).then(dispatch).then(take(1))
      .expect(l.last.get(1) == 4 and not(l.disorder) and l.rows.get(2).st == Taken and not(l.interrupted.get(1)))

  run cancelLimitTest =
    init.then(limitHit(1)).then(cancel(1)).then(limitHit(1)).then(dispatch)
      .expect(l.rows.get(2).st == InMailbox and l.rows.get(1).st == Pending)
      .then(take(1)).then(cancelDelivered(1)).then(dispatch)
      .expect(l.wstate.get(1) == Cancelled and l.rows.get(1).st == Dropped and not(l.paused.get(1)))

  run secondLimitTest =
    init.then(limitHit(0)).then(msg(0)).then(timerFires(0)).then(limitHit(0)).then(dispatch)
      .expect(l.rows.get(2).st == Pending and l.rows.get(3).st == Pending)
      .then(tick).then(timerFires(0)).then(dispatch).then(take(0))
      .expect(l.last.get(0) == 4 and l.rows.get(2).st == Taken and l.rows.get(3).st == Taken and not(l.paused.get(0)))

  run compactTest =
    init.then(msg(0)).then(dispatch).then(take(0)).then(take(1)).then(compact(2))
      .expect(l.rows.get(2).st == NoRow and l.rows.get(1).st == Taken)
      .then(msg(0)).then(dispatch).then(take(0))
      .expect(l.last.get(0) == 3 and not(l.disorder))
      .then(compact(1)).fail()
}
