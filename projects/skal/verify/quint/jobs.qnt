// -*- mode: quint; -*-
module jobsModel {
  const NJobs: int
  const Hangups: bool
  const Threads: Set[int]

  type JState = Unused | Running | Stopped | Done | Gone
  type Phase = Prompt | Fg(int)

  var job: int -> JState
  var code: int -> int
  var inTable: int -> bool
  var late: int -> bool
  var reports: int -> int
  var phase: Phase
  var drawn: bool
  var tty: int
  var lastExit: int
  var shellAlive: bool
  var hungUp: bool

  pure val Jobs = 1.to(NJobs)
  pure val Interrupted = 130
  pure val Ended = 143
  pure val Suspended = 148
  pure val HungUp = 129

  action init = all {
    job' = Jobs.mapBy(_j => Unused), code' = Jobs.mapBy(_j => 0), inTable' = Jobs.mapBy(_j => false),
    late' = Jobs.mapBy(_j => false), reports' = Jobs.mapBy(_j => 0),
    phase' = Prompt, drawn' = true, tty' = 0, lastExit' = 0, shellAlive' = true, hungUp' = false,
  }

  pure def isFg(p: Phase, j: int): bool = match p { | Fg(k) => k == j | Prompt => false }
  pure def ownerOf(j: int): int = if (Threads.contains(j)) 0 else j
  pure def endCode(j: int): int = if (Threads.contains(j)) 0 else Ended
  val fgJob = match phase { | Fg(k) => k | Prompt => 0 }
  val atPrompt = phase == Prompt and drawn

  action ends(j: int, c: int): bool = all {
    job' = job.set(j, Done), code' = code.set(j, c), late' = late.set(j, inTable.get(j) and drawn),
  }

  action launchFg(j: int): bool = all {
    atPrompt, job.get(j) == Unused,
    job' = job.set(j, Running), phase' = Fg(j), tty' = ownerOf(j), drawn' = false,
    code' = code, inTable' = inTable, late' = late, reports' = reports, lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action launchBg(j: int): bool = all {
    atPrompt, job.get(j) == Unused,
    job' = job.set(j, Running), inTable' = inTable.set(j, true), drawn' = false,
    code' = code, late' = late, reports' = reports, phase' = phase, tty' = tty, lastExit' = 0, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action ctrlC = all {
    tty != 0, job.get(tty) == Running, ends(tty, Interrupted),
    inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn, tty' = tty,
    lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action ctrlZ = all {
    tty != 0, job.get(tty) == Running, job' = job.set(tty, Stopped),
    code' = code, late' = late, inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn, tty' = tty,
    lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action promptKey(sig: int): bool = all {
    tty == 0, Set(2, 20).contains(sig), Jobs.exists(j => job.get(j) != Gone),
    sig == 20 or not(Threads.contains(fgJob) and job.get(fgJob) == Running),
    job' = job, code' = code, late' = late, inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn,
    tty' = tty, lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action ctrlCThread = all {
    tty == 0, Threads.contains(fgJob), job.get(fgJob) == Running, ends(fgJob, Interrupted),
    inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn, tty' = tty,
    lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action fgCmd(j: int): bool = all {
    atPrompt, inTable.get(j), job.get(j) != Gone,
    job' = if (job.get(j) == Stopped) job.set(j, Running) else job,
    phase' = Fg(j), tty' = ownerOf(j), drawn' = false,
    code' = code, inTable' = inTable, late' = late.set(j, false), reports' = reports, lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action bgCmd(j: int): bool = all {
    atPrompt, inTable.get(j), job.get(j) == Stopped,
    job' = job.set(j, Running), drawn' = false,
    code' = code, inTable' = inTable, late' = late, reports' = reports, phase' = phase, tty' = tty, lastExit' = 0, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action jobEnds(j: int): bool = all {
    job.get(j) == Running, ends(j, endCode(j)),
    inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn, tty' = tty,
    lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action stopBg(j: int): bool = all {
    job.get(j) == Running, not(isFg(phase, j)), not(Threads.contains(j)),
    job' = job.set(j, Stopped),
    code' = code, late' = late, inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn, tty' = tty,
    lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action fgReturns = all {
    phase != Prompt, job.get(fgJob) != Running,
    val j = fgJob
    all {
      tty' = 0, phase' = Prompt,
      if (job.get(j) == Stopped) all {
        inTable' = inTable.set(j, true), job' = job, reports' = reports, lastExit' = Suspended,
      } else all {
        inTable' = inTable.set(j, false), job' = job.set(j, Gone), reports' = reports.set(j, reports.get(j) + 1),
        lastExit' = code.get(j),
      },
      code' = code, late' = late, drawn' = false, shellAlive' = shellAlive, hungUp' = hungUp,
    }
  }

  action reap = all {
    phase == Prompt, not(drawn),
    val done = Jobs.filter(j => inTable.get(j) and job.get(j) == Done)
    all {
      job' = job.keys().mapBy(j => if (done.contains(j)) Gone else job.get(j)),
      inTable' = inTable.keys().mapBy(j => inTable.get(j) and not(done.contains(j))),
      reports' = reports.keys().mapBy(j => if (done.contains(j)) reports.get(j) + 1 else reports.get(j)),
      late' = Jobs.mapBy(_j => false),
      drawn' = true,
      code' = code, phase' = phase, tty' = tty, lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
    }
  }

  action hangup = all {
    Hangups, shellAlive,
    job' = Jobs.mapBy(j => if (Set(Running, Stopped).contains(job.get(j)) and (inTable.get(j) or isFg(phase, j))) Done else job.get(j)),
    code' = Jobs.mapBy(j => if (Set(Running, Stopped).contains(job.get(j)) and (inTable.get(j) or isFg(phase, j))) HungUp else code.get(j)),
    shellAlive' = false, hungUp' = true,
    late' = late, inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn, tty' = tty, lastExit' = lastExit,
  }

  action ended = all {
    not(shellAlive),
    job' = job, code' = code, late' = late, inTable' = inTable, reports' = reports, phase' = phase, drawn' = drawn,
    tty' = tty, lastExit' = lastExit, shellAlive' = shellAlive, hungUp' = hungUp,
  }

  action step = any {
    ended,
    hangup,
    all { shellAlive, live },
  }

  action live = any {
    nondet j = oneOf(Jobs)
    any { launchFg(j), launchBg(j), fgCmd(j), bgCmd(j), jobEnds(j), stopBg(j) },
    nondet sig = oneOf(Set(2, 20))
    promptKey(sig),
    ctrlC, ctrlZ, ctrlCThread, fgReturns, reap,
  }

  val oneOwner = (phase == Prompt implies tty == 0) and Jobs.forall(j => isFg(phase, j) implies tty == ownerOf(j))
  val fgOwnsTerminal = Jobs.forall(j => (isFg(phase, j) and job.get(j) == Running and not(Threads.contains(j))) implies tty == j)
  val threadsNeverStop = Threads.forall(t => job.get(t) != Stopped and tty != t)
  val shellSurvives = shellAlive or hungUp
  val hangupEndsJobs = hungUp implies Jobs.forall(j => not(Set(Running, Stopped).contains(job.get(j))))
  val noZombieAtPrompt = (drawn and shellAlive) implies Jobs.forall(j => (inTable.get(j) and job.get(j) == Done) implies late.get(j))
  val reportedOnce = Jobs.forall(j => reports.get(j) <= 1)
  val reapedIffReported = Jobs.forall(j => (job.get(j) == Gone) iff (reports.get(j) == 1))
  val doneIsKnown = Jobs.forall(j => job.get(j) == Done implies (inTable.get(j) or isFg(phase, j)))
  val exitCodes = Set(0, Interrupted, Ended, Suspended).contains(lastExit)
  val typeOK = oneOwner and shellSurvives and exitCodes
}

module jobsAll {
  import jobsModel(NJobs = 3, Hangups = true, Threads = Set(3)).*

  run stopFgInterruptTest =
    init.then(launchFg(1)).then(ctrlZ).then(fgReturns)
      .expect(lastExit == Suspended and inTable.get(1) and tty == 0)
      .then(reap).then(fgCmd(1)).expect(tty == 1)
      .then(ctrlC).then(fgReturns)
      .expect(lastExit == Interrupted and job.get(1) == Gone and reports.get(1) == 1)

  run bgReportedOnceTest =
    init.then(launchBg(1)).then(reap).then(jobEnds(1))
      .expect(noZombieAtPrompt and job.get(1) == Done)
      .then(launchFg(2)).then(jobEnds(2)).then(fgReturns).then(reap)
      .expect(job.get(1) == Gone and reports.get(1) == 1 and reports.get(2) == 1)

  run hangupTest =
    init.then(launchBg(1)).then(reap).then(launchFg(2)).then(ctrlZ).then(fgReturns).then(reap)
      .then(launchFg(3)).then(hangup)
      .expect(not(shellAlive) and hangupEndsJobs and Jobs.forall(j => code.get(j) == HungUp))

  run cljJobTest =
    init.then(launchBg(3)).then(reap).then(fgCmd(3)).expect(tty == 0)
      .then(promptKey(20)).expect(job.get(3) == Running)
      .then(ctrlCThread).then(fgReturns)
      .expect(lastExit == Interrupted and job.get(3) == Gone and reports.get(3) == 1)

  run ctrlCAtPromptTest =
    init.then(launchBg(1)).then(reap).then(promptKey(2)).then(promptKey(20))
      .expect(shellAlive and job.get(1) == Running)
}

module jobs {
  import jobsModel(NJobs = 3, Hangups = false, Threads = Set(3)).*
}

module jobsHangup {
  import jobsModel(NJobs = 3, Hangups = true, Threads = Set(3)).*
}
