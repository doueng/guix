// -*- mode: quint; -*-
// The windows mode (src/brygga/windows.clj): one Rex pane shown in a Ghostty
// window of its own, whose relay connects to the bb hub. Two rules:
//
// - Fit: the relay paints the stream's snapshot once, so the stream must
//   start after Rex resized the block to the window. The hub sends
//   own_block and resize, waits for the resize's answer, and only then asks
//   for a ticket and opens the stream (Gate).
// - Keep: M-x Client: reload replaces the hub; the windows stay and their
//   relays connect again within 250 ms. The new hub waits 1.5 s before it
//   plans, so it repoints the windows it has instead of opening new ones.
//   An exec'd hub would keep the old one's descriptors, so a relay that
//   connected in the last instant hangs on a socket nobody reads (a zombie),
//   and the new hub opens a second window for its pane. So the hub starts a
//   new process and exits (Spawn).
//
// The 1.5 s grace is a timing assumption: settle waits for every live relay
// that can reconnect.
module windows {
  const Gate: bool
  const Spawn: bool

  type Hub = Up | Down | Fresh | Settled
  type Conn = NoConn | HubConn | Zombie
  type Paint = NotYet | Fits | Misfit

  var hub: Hub
  var oldLive: bool     // the pane's window from before the reload
  var oldConn: Conn     // where its relay is connected
  var newWin: bool      // the hub opened another window for the pane
  var churned: bool     // it did while the old window was alive
  var sized: bool       // Rex has the block at the showing window's size
  var painted: Paint

  action init = all {
    hub' = Up, oldLive' = true, oldConn' = HubConn, newWin' = false, churned' = false,
    sized' = true, painted' = Fits,
  }

  // M-x Client: reload: the hub goes; the window stays.
  action reload = all {
    hub == Up or hub == Settled,
    hub' = Down, oldConn' = if (oldLive) NoConn else oldConn, painted' = NotYet, sized' = false,
    oldLive' = oldLive, newWin' = newWin, churned' = churned,
  }

  // With an exec, the relay can connect to the old socket, kept open.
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

  // The relay tries every 250 ms and reaches the new hub.
  action reconnect = all {
    hub == Fresh or hub == Settled, oldLive, oldConn == NoConn,
    oldConn' = HubConn,
    hub' = hub, oldLive' = oldLive, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  // The grace ends, after every relay that can has connected.
  action settle = all {
    hub == Fresh, not(oldLive and oldConn == NoConn),
    hub' = Settled,
    oldLive' = oldLive, oldConn' = oldConn, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  // brygga.slots/plan: the pane takes a free window, else a new one opens.
  action plan = all {
    hub == Settled, oldConn != HubConn, not(newWin),
    newWin' = true, churned' = oldLive,
    hub' = hub, oldLive' = oldLive, oldConn' = oldConn, sized' = sized, painted' = painted,
  }

  val showing = (oldConn == HubConn) or newWin

  // own_block, resize, and Rex's answer.
  action resized = all {
    hub == Settled, showing, not(sized),
    sized' = true,
    hub' = hub, oldLive' = oldLive, oldConn' = oldConn, newWin' = newWin, churned' = churned, painted' = painted,
  }

  // The stream opens and the relay paints its snapshot.
  action paint = all {
    hub == Settled, showing, painted == NotYet, Gate implies sized,
    painted' = if (sized) Fits else Misfit,
    hub' = hub, oldLive' = oldLive, oldConn' = oldConn, newWin' = newWin, churned' = churned, sized' = sized,
  }

  // The person closes the old window.
  action close = all {
    oldLive,
    oldLive' = false, oldConn' = NoConn,
    hub' = hub, newWin' = newWin, churned' = churned, sized' = sized, painted' = painted,
  }

  action step = any { reload, zombie, hubStart, reconnect, settle, plan, resized, paint, close }

  // A reload never opens a second window for a pane whose window is alive.
  val keepWindows = not(churned)
  // Every paint is at the window's size.
  val paintFits = painted != Misfit
  val typeOK = (oldConn == Zombie) implies not(Spawn)
}

// As the code does: every rule holds.
module fixed {
  import windows(Gate = true, Spawn = true).*

  run reloadKeepsTheWindowTest =
    init.then(reload).then(hubStart).then(reconnect).then(settle).then(resized).then(paint)
      .expect(keepWindows and paintFits and not(newWin) and painted == Fits)

  run aClosedWindowGetsANewOneTest =
    init.then(close).then(reload).then(hubStart).then(settle).then(plan).then(resized).then(paint)
      .expect(keepWindows and newWin and painted == Fits)
}

// A hub without either rule: exec'd, and streaming as soon as Rex gives a ticket.
module before {
  import windows(Gate = false, Spawn = false).*

  run execOpensASecondWindowTest =
    init.then(reload).then(zombie).then(hubStart).then(settle).then(plan)
      .expect(not(keepWindows))

  run ungatedPaintMisfitsTest =
    init.then(reload).then(hubStart).then(reconnect).then(settle).then(paint)
      .expect(not(paintFits))
}
