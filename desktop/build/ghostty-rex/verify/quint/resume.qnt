// -*- mode: quint; -*-
// Program resume (OSC 7577, T234): one pane's program across Rex server
// restarts, and what ghostty-rex's revive does to the pane afterwards.
//
// A program in the pane reports the command that brings it back
// (desktop/lib/resume.clj, Pi's rex-resume.ts, agent-shell.el). Rex keeps
// that record while the program runs, drops it when the program exits, and
// keeps it when the server ends, by a power cut or rex server stop. On the
// next start Rex resumes the record once, when a rule trusts it, its state
// file and directory still exist and it was not tried before; the program
// starts at the first prompt of the login shell (bash), in that shell's
// process group, so for a while, or for good, the pane can look like a bare
// shell. Otherwise the pane is a bare shell in its directory.
//
// ghostty-rex then looks at the restored pane (rexg.model/revive): a bare
// shell is replaced by a new block running fish, or the startup tab's
// program, and the old block closes, ending what ran in it.
//
// Two fixes, constants so the old behaviour can be checked too:
// - Recheck: a pane that looks bare is looked at again revive-recheck-ms
//   later, first at its OSC 7577 records; a program that reported again
//   keeps its pane. The second look comes after the login shell has started
//   the program (2.5 s against bash's startup), which `secondLook` assumes.
// - Reports: the resumed program reports again when it starts, so the next
//   restart resumes it again instead of skipping it as already tried.
// - ReadsRecords: the client's connection may read the records, which Rex
//   allows from API revision 24. The client spoke 18 until T234, so the
//   second look never saw a record and replaced the bbh pane Rex was
//   resuming; closing the old block showed stream closed: stream closed.
module resume {
  const Recheck: bool
  const Reports: bool
  const ReadsRecords: bool

  type Prog = None | Starting | Running
  type Look = Idle | Pending | Done

  type Pane = {
    up: bool,        // the Rex server runs
    prog: Prog,      // the pane's program
    resumed: bool,   // Rex started it from a record
    record: bool,    // Rex holds a record for the pane
    tried: bool,     // that record was resumed once already
    fresh: bool,     // the program reported since it last started
    state: bool,     // its state file and directory exist
    ranAtStop: bool, // it ran when the server last ended
    look: Look,      // ghostty-rex's revive of the pane
    killed: bool,    // the client closed a pane whose resumed program ran
    lost: bool,      // a restart skipped a program it could have resumed
  }

  var p: Pane

  action init = p' = {
    up: true, prog: None, resumed: false, record: false, tried: false, fresh: false,
    state: true, ranAtStop: false, look: Done, killed: false, lost: false,
  }

  // The user starts the program; it reports.
  action start = all {
    p.up, p.prog == None,
    p' = { ...p, prog: Running, resumed: false, record: true, tried: false, fresh: true, state: true },
  }

  // The user quits it: Rex drops the record about 2 s later.
  action quit = all {
    p.up, p.prog == Running,
    p' = { ...p, prog: None, resumed: false, record: false, fresh: false },
  }

  // Its session file or directory goes away.
  action forget = all { p.state, p' = { ...p, state: false } }

  // A power cut or rex server stop: the program dies, the record stays.
  action stop = all {
    p.up,
    p' = { ...p, up: false, prog: None, resumed: false, fresh: false, ranAtStop: p.prog == Running },
  }

  // The server starts again and resumes the record when it can.
  action restart = {
    val can = p.record and p.state
    val go = can and not(p.tried)
    all {
      not(p.up),
      p' = { ...p, up: true, prog: if (go) Starting else None, resumed: go, record: go, tried: can,
             fresh: false, lost: p.lost or (can and p.tried and p.ranAtStop), ranAtStop: false, look: Idle },
    }
  }

  // The login shell reaches its prompt and runs the resumed program, which
  // reports again (Reports): a new record, not yet tried.
  action started = all {
    p.up, p.prog == Starting,
    p' = { ...p, prog: Running, fresh: Reports, tried: if (Reports) false else p.tried },
  }

  // The client replaces the pane: what ran in it ends.
  pure def replaced(q: Pane): Pane =
    { ...q, prog: None, record: false, fresh: false, resumed: false, look: Done,
      killed: q.killed or (q.prog != None and q.resumed) }

  // A resumed program's pane looks bare while it starts, and may keep
  // looking so (Rex shows the shell, whose process group it shares).
  def looksBare(bareAfterStart: bool): bool =
    p.prog == None or p.prog == Starting or (p.prog == Running and p.resumed and bareAfterStart)

  action firstLook(bareAfterStart: bool): bool = all {
    p.up, p.look == Idle,
    p' = if (not(looksBare(bareAfterStart))) { ...p, look: Done }
         else if (Recheck) { ...p, look: Pending }
         else replaced(p),
  }

  // revive-recheck-ms later, which the login shell needs to start it.
  action secondLook(bareAfterStart: bool): bool = all {
    p.up, p.look == Pending, p.prog != Starting,
    p' = if ((ReadsRecords and p.fresh) or not(looksBare(bareAfterStart))) { ...p, look: Done } else replaced(p),
  }

  action step = any {
    start, quit, forget, stop, restart, started,
    nondet b = Bool.oneOf()
    any { firstLook(b), secondLook(b) },
  }

  // The client never ends a program Rex resumed.
  val noKilledResume = not(p.killed)
  // A program that reported keeps coming back, restart after restart.
  val noLostResume = not(p.lost)
  val typeOK = (p.resumed implies p.prog != None) and (not(p.up) implies p.prog == None)
}

// ghostty-rex and the reporters as T234 leaves them: every rule holds.
module fixed {
  import resume(Recheck = true, Reports = true, ReadsRecords = true).*

  // Pi reported; a power cut; Rex resumes it; the client looks twice and
  // keeps the pane; a second restart resumes it again.
  run resumedTwiceTest =
    init.then(start).then(stop).then(restart)
      .then(firstLook(true)).then(started).then(secondLook(true))
      .expect(p.prog == Running and p.look == Done and noKilledResume)
      .then(stop).then(restart).then(started)
      .expect(p.prog == Running and noLostResume)

  // Its session file is gone: the pane is a plain shell, which the client
  // may replace with fish.
  run stateGoneTest =
    init.then(start).then(forget).then(stop).then(restart)
      .expect(p.prog == None and not(p.resumed))
      .then(firstLook(false)).then(secondLook(false))
      .expect(p.look == Done and noKilledResume)
}

// Before T234: the client replaced a pane at the first look, and a program
// that did not report again was skipped at the next restart.
module before {
  import resume(Recheck = false, Reports = false, ReadsRecords = true).*

  run killedWhileStartingTest =
    init.then(start).then(stop).then(restart).then(firstLook(false))
      .expect(not(noKilledResume))

  run alreadyTriedTest =
    init.then(start).then(stop).then(restart).then(started).then(stop).then(restart)
      .expect(p.prog == None and not(noLostResume))
}

// The client's fix alone still ends a resumed program that does not report
// again, when Rex shows its pane as the shell.
module silent {
  import resume(Recheck = true, Reports = false, ReadsRecords = true).*

  run silentKilledTest =
    init.then(start).then(stop).then(restart).then(firstLook(true)).then(started).then(secondLook(true))
      .expect(not(noKilledResume))
}

// The client at API revision 18 (before T234's fix): the records are
// unreadable, so a resumed program that reported, but whose pane Rex shows as
// its shell, is replaced all the same.
module rev18 {
  import resume(Recheck = true, Reports = true, ReadsRecords = false).*

  run unreadRecordTest =
    init.then(start).then(stop).then(restart).then(firstLook(true)).then(started).then(secondLook(true))
      .expect(not(noKilledResume))
}
