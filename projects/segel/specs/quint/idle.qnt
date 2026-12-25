module idle {
  type Note = { timeout: int, obeys: bool, idle: bool, armedAt: int }

  pure val NOTES = Set(0, 1, 2)
  pure val WINS = Set(1, 2)
  pure val WS = Set(1, 2)
  pure val DISARMED = -1

  var now: int
  var notes: int -> Note
  var inhibitors: Set[int]
  var winWs: int -> int
  var activeWs: int
  var inhibited: bool
  var lastInput: int
  var lastUninhibit: int

  def wantInhibited(inh: Set[int], ws: int -> int, active: int): bool =
    inh.exists(w => ws.get(w) == active)

  def resetTimer(n: Note, inh: bool, t: int): Note =
    if (inh and n.obeys) { ...n, idle: false, armedAt: DISARMED }
    else { ...n, armedAt: t }

  action init = all {
    now' = 0,
    notes' = Map(
      0 -> { timeout: 3, obeys: true, idle: false, armedAt: 0 },
      1 -> { timeout: 3, obeys: false, idle: false, armedAt: 0 },
      2 -> { timeout: 5, obeys: true, idle: false, armedAt: 0 }),
    inhibitors' = Set(),
    winWs' = Map(1 -> 1, 2 -> 2),
    activeWs' = 1,
    inhibited' = false,
    lastInput' = 0,
    lastUninhibit' = 0,
  }

  action settle(inh: Set[int], ws: int -> int, active: int): bool = {
    val want = wantInhibited(inh, ws, active)
    all {
      inhibitors' = inh,
      winWs' = ws,
      activeWs' = active,
      inhibited' = want,
      notes' = if (want == inhibited) notes
               else notes.keys().mapBy(k => if (notes.get(k).obeys) resetTimer(notes.get(k), want, now) else notes.get(k)),
      lastUninhibit' = if (inhibited and not(want)) now else lastUninhibit,
      now' = now,
      lastInput' = lastInput,
    }
  }

  action tick = {
    val t = now + 1
    all {
      now' = t,
      notes' = notes.keys().mapBy(k => {
        val n = notes.get(k)
        if (n.armedAt != DISARMED and n.armedAt + n.timeout <= t) { ...n, idle: true, armedAt: DISARMED } else n
      }),
      inhibitors' = inhibitors, winWs' = winWs, activeWs' = activeWs, inhibited' = inhibited,
      lastInput' = lastInput, lastUninhibit' = lastUninhibit,
    }
  }

  action input = all {
    notes' = notes.keys().mapBy(k => {
      val n = notes.get(k)
      if (inhibited and n.obeys) n else resetTimer({ ...n, idle: false }, inhibited, now)
    }),
    lastInput' = now,
    now' = now, inhibitors' = inhibitors, winWs' = winWs, activeWs' = activeWs,
    inhibited' = inhibited, lastUninhibit' = lastUninhibit,
  }

  action inhibit(w: int): bool = settle(inhibitors.union(Set(w)), winWs, activeWs)
  action uninhibit(w: int): bool = settle(inhibitors.exclude(Set(w)), winWs, activeWs)
  action switchWs(k: int): bool = settle(inhibitors, winWs, k)
  action moveWin(w: int, k: int): bool = settle(inhibitors, winWs.set(w, k), activeWs)

  action step = any {
    tick,
    tick,
    tick,
    input,
    nondet w = WINS.oneOf()
    nondet k = WS.oneOf()
    any {
      all { not(inhibitors.contains(w)), inhibit(w) },
      all { inhibitors.contains(w), uninhibit(w) },
      all { k != activeWs, switchWs(k) },
      all { winWs.get(w) != k, moveWin(w, k) },
    },
  }

  def max2(a: int, b: int): int = if (a > b) a else b

  val inputIdleExact = NOTES.forall(k => {
    val n = notes.get(k)
    not(n.obeys) implies (n.idle == (now - lastInput >= n.timeout))
  })

  val idleExact = NOTES.forall(k => {
    val n = notes.get(k)
    n.obeys implies (n.idle == (not(inhibited) and now - max2(lastInput, lastUninhibit) >= n.timeout))
  })

  val inhibitedRight = inhibited == wantInhibited(inhibitors, winWs, activeWs)

  val timersSane = NOTES.forall(k => {
    val n = notes.get(k)
    and {
      n.armedAt != DISARMED implies now < n.armedAt + n.timeout,
      (n.armedAt != DISARMED) == (not(n.idle) and not(inhibited and n.obeys)),
    }
  })

  val allInvariants = and { inputIdleExact, idleExact, inhibitedRight, timersSane }

  run hiddenVideoStopsInhibitingTest =
    init.then(inhibit(1)).expect(inhibited)
      .then(tick).then(tick).then(tick).expect(not(notes.get(0).idle) and notes.get(1).idle)
      .then(switchWs(2)).expect(not(inhibited))
      .then(tick).then(tick).then(tick).expect(notes.get(0).idle)
}
