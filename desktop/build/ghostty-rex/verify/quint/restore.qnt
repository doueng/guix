// -*- mode: quint; -*-
// Panes through a day and a reboot (T234): does every pane come back?
//
// Rex closes a terminal block when its program exits, unless the block was
// made with exit.on_completion false (rexg.model/keep-open). A reboot or a
// power-off ends with one SIGTERM to every process: the panes' programs,
// fish, the ghostty-rex client and the Rex server, in no set order. Rex then
// saves the blocks it still holds and stops; the next start restores them.
// Before T234 a program that died before Rex saved closed its pane, so the
// boot after came back with fewer tabs (o3857, o3860).
//
// With keep-open the client closes a pane itself, close-exited-ms after
// its program exits with a status (rexg.model/child-exited); a program a
// signal ended leaves its pane. The timing assumption: the reboot's SIGTERM
// ends the client before close-exited-ms passes, so no close the client
// schedules during the reboot runs. A close it scheduled before the reboot
// may still run: that program exited during the day.
//
// KeepOpen is a constant so the old behaviour can be checked too.
module restore {
  const KeepOpen: bool

  type Prog = Running | Exited | Killed
  type Phase = Day | Reboot | Down

  type Pane = {
    open: bool,      // Rex holds the block
    prog: Prog,      // its program: running, exited with a status, ended by a signal
    closing: bool,   // the client will close it (child-exited)
    rebootExit: bool,// its program ended during the reboot
  }

  pure val Panes = Set(0, 1)

  var panes: int -> Pane
  var phase: Phase
  var client: bool        // the client runs
  var atReboot: Set[int]  // the panes Rex held when the reboot began

  action init = all {
    panes' = Panes.mapBy(_ => { open: true, prog: Running, closing: false, rebootExit: false }),
    phase' = Day,
    client' = true,
    atReboot' = Set(),
  }

  // Pane I's program ends: with a status (NORMAL), else by a signal. Rex
  // closes the block unless it is kept; the client, when up, closes a kept
  // block whose program exited with a status.
  pure def ended(q: Pane, normal: bool, clientUp: bool, reboot: bool): Pane =
    { ...q, prog: if (normal) Exited else Killed, open: q.open and KeepOpen,
            closing: KeepOpen and q.open and normal and clientUp, rebootExit: reboot }

  action exit(i: int, normal: bool): bool = all {
    phase != Down, panes.get(i).open, panes.get(i).prog == Running,
    panes' = panes.set(i, ended(panes.get(i), normal, client, phase == Reboot)),
    phase' = phase, client' = client, atReboot' = atReboot,
  }

  // The client's close runs; during the reboot only one it scheduled before.
  action close(i: int): bool = all {
    client, panes.get(i).closing, not(phase == Reboot and panes.get(i).rebootExit),
    panes' = panes.set(i, { ...panes.get(i), open: false, closing: false }),
    phase' = phase, client' = client, atReboot' = atReboot,
  }

  // The last SIGTERM goes out. A pane whose program already exited with a
  // status is on its way out; every other pane must come back.
  action reboot = all {
    phase == Day,
    phase' = Reboot,
    atReboot' = Panes.filter(i => panes.get(i).open and panes.get(i).prog != Exited),
    panes' = panes, client' = client,
  }

  action clientDies = all {
    phase == Reboot, client,
    client' = false,
    panes' = panes, phase' = phase, atReboot' = atReboot,
  }

  // Rex saves what it holds and stops; every program is gone by then.
  action save = all {
    phase == Reboot, not(client),
    phase' = Down,
    panes' = Panes.mapBy(i => { ...panes.get(i), closing: false,
                                prog: if (panes.get(i).prog == Running) Killed else panes.get(i).prog }),
    client' = client, atReboot' = atReboot,
  }

  // The next boot: Rex restores what it saved, each program resumed, and the
  // client starts.
  action boot = all {
    phase == Down,
    phase' = Day,
    panes' = Panes.mapBy(i => if (panes.get(i).open) { ...panes.get(i), prog: Running, rebootExit: false }
                              else { ...panes.get(i), rebootExit: false }),
    client' = true,
    atReboot' = Set(),
  }

  action step = any {
    nondet i = Panes.oneOf()
    nondet normal = Bool.oneOf()
    any { exit(i, normal), close(i) },
    reboot, clientDies, save, boot,
  }

  // Every pane Rex held when the reboot began comes back.
  val noLostPane = phase == Down implies atReboot.forall(i => panes.get(i).open)
  // A pane whose program exited with a status during the day does not stay:
  // Rex or the client closes it.
  val noLingering = Panes.forall(i => (phase == Day and panes.get(i).prog == Exited and panes.get(i).open)
                                      implies panes.get(i).closing)
  // A program a signal ended keeps its pane for the next boot.
  val signalKeeps = KeepOpen implies Panes.forall(i => panes.get(i).prog == Killed and phase == Day
                                                       implies panes.get(i).open)
  val typeOK = (client implies phase != Down) and (phase == Down implies Panes.forall(i => panes.get(i).prog != Running))
}

// ghostty-rex as T234 leaves it: every pane is kept open.
module fixed {
  import restore(KeepOpen = true).*

  // fish and pi die of the SIGTERM before Rex saves: both come back.
  run rebootRaceTest =
    init.then(reboot).then(exit(0, true)).then(exit(1, false)).then(clientDies).then(save)
      .expect(noLostPane and panes.get(0).open and panes.get(1).open)
      .then(boot).expect(Panes.forall(i => panes.get(i).prog == Running))

  // jjui quits during the day: the client closes its pane, and the reboot
  // keeps the other.
  run quitThenRebootTest =
    init.then(exit(0, true)).then(close(0)).then(reboot).then(clientDies).then(save)
      .expect(not(panes.get(0).open) and panes.get(1).open and noLostPane)
}

// Before T234: a program that dies before Rex saves takes its pane along.
module before {
  import restore(KeepOpen = false).*

  run lostInRaceTest =
    init.then(reboot).then(exit(0, true)).then(clientDies).then(save)
      .expect(not(noLostPane))
}
