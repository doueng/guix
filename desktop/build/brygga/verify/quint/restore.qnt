module restore {
  const KeepOpen: bool

  type Prog = Running | Exited | Killed
  type Phase = Day | Reboot | Down

  type Pane = {
    open: bool,
    prog: Prog,
    closing: bool,
    rebootExit: bool,
  }

  pure val Panes = Set(0, 1)

  var panes: int -> Pane
  var phase: Phase
  var client: bool
  var atReboot: Set[int]

  action init = all {
    panes' = Panes.mapBy(_ => { open: true, prog: Running, closing: false, rebootExit: false }),
    phase' = Day,
    client' = true,
    atReboot' = Set(),
  }

  pure def ended(q: Pane, normal: bool, clientUp: bool, reboot: bool): Pane =
    { ...q, prog: if (normal) Exited else Killed, open: q.open and KeepOpen,
            closing: KeepOpen and q.open and normal and clientUp, rebootExit: reboot }

  action exit(i: int, normal: bool): bool = all {
    phase != Down, panes.get(i).open, panes.get(i).prog == Running,
    panes' = panes.set(i, ended(panes.get(i), normal, client, phase == Reboot)),
    phase' = phase, client' = client, atReboot' = atReboot,
  }

  action close(i: int): bool = all {
    client, panes.get(i).closing, not(phase == Reboot and panes.get(i).rebootExit),
    panes' = panes.set(i, { ...panes.get(i), open: false, closing: false }),
    phase' = phase, client' = client, atReboot' = atReboot,
  }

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

  action save = all {
    phase == Reboot, not(client),
    phase' = Down,
    panes' = Panes.mapBy(i => { ...panes.get(i), closing: false,
                                prog: if (panes.get(i).prog == Running) Killed else panes.get(i).prog }),
    client' = client, atReboot' = atReboot,
  }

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

  val noLostPane = phase == Down implies atReboot.forall(i => panes.get(i).open)
  val noLingering = Panes.forall(i => (phase == Day and panes.get(i).prog == Exited and panes.get(i).open)
                                      implies panes.get(i).closing)
  val signalKeeps = KeepOpen implies Panes.forall(i => panes.get(i).prog == Killed and phase == Day
                                                       implies panes.get(i).open)
  val typeOK = (client implies phase != Down) and (phase == Down implies Panes.forall(i => panes.get(i).prog != Running))
}

module fixed {
  import restore(KeepOpen = true).*

  run rebootRaceTest =
    init.then(reboot).then(exit(0, true)).then(exit(1, false)).then(clientDies).then(save)
      .expect(noLostPane and panes.get(0).open and panes.get(1).open)
      .then(boot).expect(Panes.forall(i => panes.get(i).prog == Running))

  run quitThenRebootTest =
    init.then(exit(0, true)).then(close(0)).then(reboot).then(clientDies).then(save)
      .expect(not(panes.get(0).open) and panes.get(1).open and noLostPane)
}

module before {
  import restore(KeepOpen = false).*

  run lostInRaceTest =
    init.then(reboot).then(exit(0, true)).then(clientDies).then(save)
      .expect(not(noLostPane))
}
