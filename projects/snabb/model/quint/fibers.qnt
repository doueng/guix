// -*- mode: quint; -*-
module fibers {
  const N: int
  const Daemon: int -> bool
  const Sleepy: int -> bool
  const Atomic: bool

  pure val All = 0.to(N)
  pure val Workers = 1.to(N)

  var status: int -> str
  var waitOn: int -> str
  var pc: int -> int
  var flag: bool
  var nondaemon: int
  var cur: int
  var exited: bool

  val readyOnes = All.filter(i => status.get(i) == "ready")
  val sleepers = All.filter(i => status.get(i) == "parked" and waitOn.get(i) == "sleep")
  val stuck = cur == -1 and not(exited) and readyOnes == Set() and sleepers == Set()

  action init = all {
    status' = All.mapBy(i => if (i == 0) "running" else "new"),
    waitOn' = All.mapBy(_ => "none"),
    pc' = All.mapBy(_ => 0),
    flag' = false, nondaemon' = 0, cur' = 0, exited' = false,
  }

  action park(i: int, w: str, p: int): bool = all {
    status' = status.set(i, "parked"), waitOn' = waitOn.set(i, w), pc' = pc.set(i, p),
    cur' = -1, flag' = flag, nondaemon' = nondaemon, exited' = exited,
  }

  def wake(st: int -> str, w: str): int -> str =
    All.mapBy(j => if (st.get(j) == "parked" and waitOn.get(j) == w) "ready" else st.get(j))

  action mainStep = all {
    cur == 0, pc.get(0) <= 3,
    if (pc.get(0) == 0) all {
      status' = All.mapBy(i => if (i == 0) "running" else "ready"),
      nondaemon' = Workers.filter(i => not(Daemon.get(i))).size(),
      pc' = pc.set(0, 1), waitOn' = waitOn, flag' = flag, cur' = cur, exited' = exited,
    } else if (pc.get(0) == 1) park(0, "sleep", 2)
    else if (pc.get(0) == 2) all {
      flag' = true, status' = wake(status, "flag"), pc' = pc.set(0, 3),
      waitOn' = waitOn, nondaemon' = nondaemon, cur' = cur, exited' = exited,
    } else {
      if (nondaemon == 0) all {
        exited' = true, pc' = pc.set(0, 4), status' = status.set(0, "done"), cur' = -1,
        waitOn' = waitOn, flag' = flag, nondaemon' = nondaemon,
      } else park(0, "nd", 3)
    }
  }

  action workerStep(i: int): bool = all {
    cur == i, not(exited), pc.get(i) <= 3,
    if (pc.get(i) == 0) {
      if (Sleepy.get(i)) park(i, "sleep", 1)
      else all { pc' = pc.set(i, 1), status' = status, waitOn' = waitOn, flag' = flag, nondaemon' = nondaemon, cur' = cur, exited' = exited }
    } else if (pc.get(i) == 1) {
      if (flag) all { pc' = pc.set(i, 3), status' = status, waitOn' = waitOn, flag' = flag, nondaemon' = nondaemon, cur' = cur, exited' = exited }
      else if (Atomic) park(i, "flag", 1)
      else all { pc' = pc.set(i, 2), status' = status, waitOn' = waitOn, flag' = flag, nondaemon' = nondaemon, cur' = cur, exited' = exited }
    } else if (pc.get(i) == 2) park(i, "flag", 1)
    else {
      val nd = if (Daemon.get(i)) nondaemon else nondaemon - 1
      val st = status.set(i, "done")
      all {
        status' = if (nd == 0) wake(st, "nd") else st,
        nondaemon' = nd, pc' = pc.set(i, 4), cur' = -1,
        waitOn' = waitOn, flag' = flag, exited' = exited,
      }
    }
  }

  action scheduleOf(i: int): bool = all {
    cur == -1, not(exited), status.get(i) == "ready",
    status' = status.set(i, "running"), cur' = i,
    waitOn' = waitOn, pc' = pc, flag' = flag, nondaemon' = nondaemon, exited' = exited,
  }
  action schedule = { nondet i = oneOf(All) scheduleOf(i) }

  action pollOf(i: int): bool = all {
    cur == -1, not(exited), status.get(i) == "parked", waitOn.get(i) == "sleep",
    status' = status.set(i, "ready"),
    waitOn' = waitOn, pc' = pc, flag' = flag, nondaemon' = nondaemon, cur' = cur, exited' = exited,
  }
  action poll = { nondet i = oneOf(All) pollOf(i) }
  action anyWorker = { nondet i = oneOf(Workers) workerStep(i) }

  def sliceable(i: int): bool =
    if (i == 0) pc.get(0) <= 2 else pc.get(i) == 0 or pc.get(i) == 3

  action preempt = all {
    cur >= 0, not(exited), not(Atomic) or sliceable(cur),
    status' = status.set(cur, "ready"), cur' = -1,
    waitOn' = waitOn, pc' = pc, flag' = flag, nondaemon' = nondaemon, exited' = exited,
  }

  action idle = all {
    exited or stuck,
    status' = status, waitOn' = waitOn, pc' = pc, flag' = flag, nondaemon' = nondaemon, cur' = cur, exited' = exited,
  }

  action step = any { mainStep, anyWorker, schedule, poll, preempt, idle }

  val neverStuck = not(stuck)
  val oneRunning = All.forall(i => (status.get(i) == "running") == (cur == i))
  val exitWaitsForThreads = exited implies Workers.forall(i => Daemon.get(i) or status.get(i) == "done")
  val countsNonDaemon = (pc.get(0) >= 1) implies
    nondaemon == Workers.filter(i => not(Daemon.get(i)) and status.get(i) != "done").size()
  val noLostWakeup = All.forall(i => (status.get(i) == "parked" and waitOn.get(i) == "flag") implies not(flag))
}

module threads {
  import fibers(N = 3, Daemon = Map(1 -> true, 2 -> true, 3 -> false),
                Sleepy = Map(1 -> true, 2 -> false, 3 -> true), Atomic = true).*

  run daemonLeftTest =
    init.then(mainStep).then(mainStep)
      .then(scheduleOf(1)).then(workerStep(1))
      .then(scheduleOf(2)).then(workerStep(2)).then(workerStep(2))
      .then(scheduleOf(3)).then(workerStep(3))
      .then(pollOf(0)).then(scheduleOf(0)).then(mainStep).then(mainStep)
      .then(scheduleOf(2)).then(workerStep(2)).then(workerStep(2))
      .then(pollOf(3)).then(scheduleOf(3)).then(workerStep(3)).then(workerStep(3))
      .then(scheduleOf(0)).then(mainStep)
      .expect(exited and status.get(1) == "parked" and exitWaitsForThreads)
}

module preemptive {
  import fibers(N = 1, Daemon = Map(1 -> false), Sleepy = Map(1 -> false), Atomic = false).*

  run lostWakeupTest =
    init.then(mainStep).then(mainStep)
      .then(scheduleOf(1)).then(workerStep(1)).then(workerStep(1)).then(preempt)
      .then(pollOf(0)).then(scheduleOf(0)).then(mainStep).then(mainStep)
      .then(scheduleOf(1)).then(workerStep(1))
      .expect(stuck and not(noLostWakeup))
}
