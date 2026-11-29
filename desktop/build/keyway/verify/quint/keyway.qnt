// -*- mode: quint; -*-
// keyway's remapping engine (desktop/build/keyway/src/engine.zig) on five
// physical keys, enough for every rule remap.edn uses:
//   T  a tap-hold: tapped it types E, held it is the modifier C (Caps: Esc/Ctrl)
//   S  a second tap-hold: tap P, hold H (Shift: parenthesis/Shift)
//   M  holds the modifier G and the layer L while held (Cmd)
//   X  in L an unmod: G up, C and X down, G back on release (Cmd+C); else X
//   A  types A
// Another key's press, a trackpad touch or the timeout makes a pending tap-hold
// hold. Output keys carry a press count and an unmod count; applications see a
// key down when it is pressed and no unmod holds it up. The engine emits only
// changes, so applications never see a key pressed twice or released unpressed,
// and once every physical key is up nothing is left down.
module keyway {
  type Leaf = Up | Pend | Own | Hold | Layer | Unmod

  pure val physKeys = Set("T", "S", "M", "X", "A")
  pure val outKeys = Set("E", "C", "P", "H", "G", "X", "A")

  type Out = { count: str -> int, supp: str -> int, app: Set[str], bad: bool }

  var phys: Set[str]
  var leaf: str -> Leaf
  var pending: str      // "" when no tap-hold decides
  var layer: bool       // L held
  var out: Out

  pure def emit(o: Out, k: str, down: bool): Out =
    if (down) { ...o, app: o.app.union(Set(k)), bad: o.bad or o.app.contains(k) }
    else { ...o, app: o.app.exclude(Set(k)), bad: o.bad or not(o.app.contains(k)) }

  pure def press(o: Out, k: str): Out = {
    val c = o.count.get(k) + 1
    val o2 = { ...o, count: o.count.set(k, c) }
    if (c == 1 and o.supp.get(k) == 0) emit(o2, k, true) else o2
  }

  pure def release(o: Out, k: str): Out =
    if (o.count.get(k) == 0) o
    else {
      val c = o.count.get(k) - 1
      val o2 = { ...o, count: o.count.set(k, c) }
      if (c == 0 and o.supp.get(k) == 0) emit(o2, k, false) else o2
    }

  pure def suppress(o: Out, k: str): Out = {
    val o2 = if (o.count.get(k) > 0 and o.supp.get(k) == 0) emit(o, k, false) else o
    { ...o2, supp: o2.supp.set(k, o2.supp.get(k) + 1) }
  }

  pure def restore(o: Out, k: str): Out = {
    val s = o.supp.get(k) - 1
    val o2 = { ...o, supp: o.supp.set(k, s) }
    if (s == 0 and o2.count.get(k) > 0) emit(o2, k, true) else o2
  }

  pure def tapKey(k: str): str = if (k == "T") "E" else "P"
  pure def holdKey(k: str): str = if (k == "T") "C" else "H"
  pure def isTapHold(k: str): bool = k == "T" or k == "S"

  // What applications see as a key down.
  def seen(o: Out): Set[str] = outKeys.filter(k => o.count.get(k) > 0 and o.supp.get(k) == 0)

  action init = all {
    phys' = Set(),
    leaf' = physKeys.mapBy(_ => Up),
    pending' = "",
    layer' = false,
    out' = { count: outKeys.mapBy(_ => 0), supp: outKeys.mapBy(_ => 0), app: Set(), bad: false },
  }

  // The pending tap-hold holds: by another press, a touch or the timeout.
  pure def resolved(p: str, lf: str -> Leaf, o: Out): (str -> Leaf, Out) =
    if (p == "") (lf, o) else (lf.set(p, Hold), press(o, holdKey(p)))

  action pressKey(k: str): bool = all {
    not(phys.contains(k)),
    val r = if (pending != "" and pending != k) resolved(pending, leaf, out) else (leaf, out)
    val lf = r._1
    val o = r._2
    val p = if (pending != k) "" else pending
    if (isTapHold(k)) all {
      leaf' = lf.set(k, Pend), out' = o, pending' = k, layer' = layer,
    } else if (k == "M") all {
      leaf' = lf.set(k, Layer), out' = press(o, "G"), pending' = p, layer' = true,
    } else if (k == "X" and layer) all {
      leaf' = lf.set(k, Unmod), out' = press(press(suppress(o, "G"), "C"), "X"), pending' = p, layer' = layer,
    } else all {
      leaf' = lf.set(k, Own), out' = press(o, k), pending' = p, layer' = layer,
    },
    phys' = phys.union(Set(k)),
  }

  action releaseKey(k: str): bool = all {
    phys.contains(k),
    phys' = phys.exclude(Set(k)),
    leaf' = leaf.set(k, Up),
    match leaf.get(k) {
      | Up => all { out' = out, pending' = pending, layer' = layer }
      | Pend => all { out' = release(press(out, tapKey(k)), tapKey(k)), pending' = "", layer' = layer }
      | Own => all { out' = release(out, k), pending' = pending, layer' = layer }
      | Hold => all { out' = release(out, holdKey(k)), pending' = pending, layer' = layer }
      | Layer => all { out' = release(out, "G"), pending' = pending, layer' = false }
      | Unmod => all { out' = restore(release(release(out, "C"), "X"), "G"), pending' = pending, layer' = layer }
    },
  }

  // The timeout or a trackpad touch: the same step for the engine.
  action decide = all {
    pending != "",
    val r = resolved(pending, leaf, out)
    all { leaf' = r._1, out' = r._2 },
    pending' = "",
    phys' = phys,
    layer' = layer,
  }

  action step = any {
    nondet k = physKeys.oneOf()
    any { pressKey(k), releaseKey(k) },
    decide,
  }

  val vars = (phys, leaf, pending, layer, out)

  val typeOK = phys.subseteq(physKeys) and (pending == "" or isTapHold(pending))
  // Applications never see a key pressed twice or released while up.
  val noDoubleEmit = not(out.bad)
  // What was emitted is exactly what the counts say is down.
  val emittedMatchesCounts = out.app == seen(out)
  // Every physical key up: nothing is left down and nothing decides.
  val noStuckKeys = phys == Set() implies (out.app == Set() and pending == "")
  val pendingIsHeld = pending != "" implies (phys.contains(pending) and leaf.get(pending) == Pend)
  val onePending = physKeys.filter(k => leaf.get(k) == Pend).size() <= 1
  val layerWhileM = layer == (leaf.get("M") == Layer)
  val upWhileUnmod = (out.supp.get("G") > 0) == (leaf.get("X") == Unmod)

  // A pending tap-hold is decided once it may be: by its release, or the timeout.
  temporal decides = (weakFair(decide, vars)) implies always(pending != "" implies eventually(pending == ""))
}

module engine {
  import keyway.*

  run capsTapIsEscapeTest = init.then(pressKey("T")).then(releaseKey("T"))
    .expect(out.app == Set() and out.count.get("E") == 0 and not(out.bad))
  run capsThenKeyIsCtrlTest = init.then(pressKey("T")).then(pressKey("A"))
    .expect(out.app == Set("C", "A"))
  run cmdCReleasesCmdTest = init.then(pressKey("M")).then(pressKey("X"))
    .expect(out.app == Set("C", "X"))
    .then(releaseKey("X")).expect(out.app == Set("G"))
  run touchHoldsTest = init.then(pressKey("S")).then(decide).expect(out.app == Set("H"))
}
