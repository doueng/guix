// -*- mode: quint; -*-
module pumps {
  const Cap: int
  const Prog: List[str]
  const Pumped: bool

  pure val inTotal = Prog.foldl(0, (n, op) => if (op == "R") n + 1 else n)
  pure val outTotal = Prog.foldl(0, (n, op) => if (op == "O") n + 1 else n)
  pure val errTotal = Prog.foldl(0, (n, op) => if (op == "E") n + 1 else n)

  var pc: int
  var inLeft: int
  var inPipe: int
  var inClosed: bool
  var outPipe: int
  var errPipe: int
  var outGot: int
  var errGot: int
  var phase: int
  var reaped: bool

  val childExited = pc == Prog.length()
  val childCanStep = not(childExited) and (
    if (Prog[pc] == "R") inPipe > 0 or inClosed
    else if (Prog[pc] == "O") outPipe < Cap
    else errPipe < Cap)

  action init = all {
    pc' = 0, inLeft' = inTotal, inPipe' = 0, inClosed' = false, outPipe' = 0, errPipe' = 0,
    outGot' = 0, errGot' = 0, phase' = 0, reaped' = false,
  }

  action childStep = all {
    childCanStep,
    pc' = pc + 1,
    inPipe' = if (Prog[pc] == "R" and inPipe > 0) inPipe - 1 else inPipe,
    outPipe' = if (Prog[pc] == "O") outPipe + 1 else outPipe,
    errPipe' = if (Prog[pc] == "E") errPipe + 1 else errPipe,
    inLeft' = inLeft, inClosed' = inClosed, outGot' = outGot, errGot' = errGot, phase' = phase, reaped' = reaped,
  }

  action feed = all {
    inLeft > 0, inPipe < Cap, not(childExited),
    inLeft' = inLeft - 1, inPipe' = inPipe + 1,
    pc' = pc, inClosed' = inClosed, outPipe' = outPipe, errPipe' = errPipe, outGot' = outGot, errGot' = errGot, phase' = phase, reaped' = reaped,
  }
  action closeIn = all {
    not(inClosed), inLeft == 0 or childExited,
    inClosed' = true, inLeft' = 0,
    pc' = pc, inPipe' = inPipe, outPipe' = outPipe, errPipe' = errPipe, outGot' = outGot, errGot' = errGot, phase' = phase, reaped' = reaped,
  }
  action readOut = all {
    outPipe > 0,
    outPipe' = outPipe - 1, outGot' = outGot + 1,
    pc' = pc, inLeft' = inLeft, inPipe' = inPipe, inClosed' = inClosed, errPipe' = errPipe, errGot' = errGot, phase' = phase, reaped' = reaped,
  }
  action readErr = all {
    errPipe > 0,
    errPipe' = errPipe - 1, errGot' = errGot + 1,
    pc' = pc, inLeft' = inLeft, inPipe' = inPipe, inClosed' = inClosed, outPipe' = outPipe, outGot' = outGot, phase' = phase, reaped' = reaped,
  }
  action advance = all {
    phase' = phase + 1,
    pc' = pc, inLeft' = inLeft, inPipe' = inPipe, inClosed' = inClosed, outPipe' = outPipe, errPipe' = errPipe, outGot' = outGot, errGot' = errGot, reaped' = reaped,
  }
  action reap = all {
    childExited, not(reaped),
    reaped' = true,
    pc' = pc, inLeft' = inLeft, inPipe' = inPipe, inClosed' = inClosed, outPipe' = outPipe, errPipe' = errPipe, outGot' = outGot, errGot' = errGot, phase' = phase,
  }

  val pumpCanMove = (inLeft > 0 and inPipe < Cap and not(childExited)) or (not(inClosed) and (inLeft == 0 or childExited))
    or outPipe > 0 or errPipe > 0 or (childExited and not(reaped))
  action pump = any { feed, closeIn, readOut, readErr, reap }

  val inOrderCanMove =
    if (phase == 0) (inLeft > 0 and inPipe < Cap and not(childExited)) or (not(inClosed) and (inLeft == 0 or childExited)) or inClosed
    else if (phase == 1) outPipe > 0 or (childExited and outPipe == 0)
    else if (phase == 2) errPipe > 0 or (childExited and errPipe == 0)
    else childExited and not(reaped)
  action inOrder = any {
    all { phase == 0, any { feed, closeIn, all { inClosed, advance } } },
    all { phase == 1, any { readOut, all { childExited, outPipe == 0, advance } } },
    all { phase == 2, any { readErr, all { childExited, errPipe == 0, advance } } },
    all { phase == 3, reap },
  }

  val done = reaped and (if (Pumped) inClosed and outPipe == 0 and errPipe == 0 else phase == 3)
  val parentCanMove = if (Pumped) pumpCanMove else inOrderCanMove
  action idle = all { done, pc' = pc, inLeft' = inLeft, inPipe' = inPipe, inClosed' = inClosed, outPipe' = outPipe,
    errPipe' = errPipe, outGot' = outGot, errGot' = errGot, phase' = phase, reaped' = reaped }

  action step = any { childStep, if (Pumped) pump else inOrder, idle }

  val neverStuck = done or childCanStep or parentCanMove
  val collectsAll = done implies (outGot == outTotal and errGot == errTotal and outPipe == 0 and errPipe == 0)
  val pipesBounded = inPipe <= Cap and outPipe <= Cap and errPipe <= Cap
}

module errFirst {
  import pumps(Cap = 1, Prog = ["R", "R", "E", "E", "E", "O", "O"], Pumped = true).*

  run finishesTest = init.then(40.reps(_ => step)).expect(done and collectsAll)
}

module catLike {
  import pumps(Cap = 1, Prog = ["R", "O", "R", "O", "R", "O", "R", "O", "E"], Pumped = true).*

  run finishesTest = init.then(40.reps(_ => step)).expect(done and collectsAll)
}

module inOrderErrFirst {
  import pumps(Cap = 1, Prog = ["R", "R", "E", "E", "E", "O", "O"], Pumped = false).*

  run deadlocksTest =
    init.then(feed).then(childStep).then(feed).then(childStep).then(closeIn).then(advance)
      .then(childStep).expect(not(childCanStep) and not(inOrderCanMove) and not(done))
}

module inOrderCat {
  import pumps(Cap = 1, Prog = ["R", "O", "R", "O", "R", "O", "R", "O", "E"], Pumped = false).*

  run deadlocksTest =
    init.then(feed).then(childStep).then(childStep).then(feed).then(childStep).then(feed)
      .expect(not(childCanStep) and not(inOrderCanMove) and not(done))
}
