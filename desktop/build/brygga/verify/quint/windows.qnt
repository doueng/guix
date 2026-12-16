module windows {
  const Gate: bool
  const Spawn: bool

  type Hub = Up | Down | Fresh | Settled
  type Conn = NoConn | HubConn | Zombie
  type Paint = NotYet | Fits | Misfit

  var hub: Hub
  var oldLive: bool
  var oldConn: Conn
  var newWin: bool
  var churned: bool
  var sized: bool
  var painted: Paint

  action init = all {
    hub' = Up, oldLive' = true, oldConn' = HubConn, newWin' = false, churned' = false,
    sized' = true, painted' = Fits,
  }

  action reload = all {
    hub == Up or hub == Settled,
    hub' = Down, oldConn' = if (oldLive) NoConn else oldConn, painted' = NotYet, sized' = false,
    oldLive' = oldLive, newWin' = newWin, churned' = churned,
  }

  action zombie = all {
    not(Spawn), hub == Down, oldLive, oldConn == NoConn,
    oldConn' = Zombie,
    hub' = hub, oldLive' = oldLive, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  action hubStart = all {
    hub == Down,
    hub' = Fresh,
    oldLive' = oldLive, oldConn' = oldConn, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  action reconnect = all {
    hub == Fresh or hub == Settled, oldLive, oldConn == NoConn,
    oldConn' = HubConn,
    hub' = hub, oldLive' = oldLive, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  action settle = all {
    hub == Fresh, not(oldLive and oldConn == NoConn),
    hub' = Settled,
    oldLive' = oldLive, oldConn' = oldConn, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  action plan = all {
    hub == Settled, oldConn != HubConn, not(newWin),
    newWin' = true, churned' = oldLive,
    hub' = hub, oldLive' = oldLive, oldConn' = oldConn, sized' = sized, painted' = painted,
  }

  val showing = (oldConn == HubConn) or newWin

  action resized = all {
    hub == Settled, showing, not(sized),
    sized' = true,
    hub' = hub, oldLive' = oldLive, oldConn' = oldConn, newWin' = newWin, churned' = churned, painted' = painted,
  }

  action paint = all {
    hub == Settled, showing, painted == NotYet, Gate implies sized,
    painted' = if (sized) Fits else Misfit,
    hub' = hub, oldLive' = oldLive, oldConn' = oldConn, newWin' = newWin, churned' = churned, sized' = sized,
  }

  action close = all {
    oldLive,
    oldLive' = false, oldConn' = NoConn,
    hub' = hub, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  action step = any { reload, zombie, hubStart, reconnect, settle, plan, resized, paint, close }

  val keepWindows = not(churned)
  val paintFits = painted != Misfit
  val typeOK = (oldConn == Zombie) implies not(Spawn)
}

module fixed {
  import windows(Gate = true, Spawn = true).*

  run reloadKeepsTheWindowTest =
    init.then(reload).then(hubStart).then(reconnect).then(settle).then(resized).then(paint)
      .expect(keepWindows and paintFits and not(newWin) and painted == Fits)

  run aClosedWindowGetsANewOneTest =
    init.then(close).then(reload).then(hubStart).then(settle).then(plan).then(resized).then(paint)
      .expect(keepWindows and newWin and painted == Fits)
}

module before {
  import windows(Gate = false, Spawn = false).*

  run execOpensASecondWindowTest =
    init.then(reload).then(zombie).then(hubStart).then(settle).then(plan)
      .expect(not(keepWindows))

  run ungatedPaintMisfitsTest =
    init.then(reload).then(hubStart).then(reconnect).then(settle).then(paint)
      .expect(not(paintFits))
}
