// -*- mode: quint; -*-
module unwind {
  const Depth: int
  const Tries: int
  pure val Vars = Set("x", "y")
  pure val Vals = Set(0, 1, 2)
  pure val roots = Map("x" -> 0, "y" -> 0)

  type Binding = { v: str, value: int }
  type Frame =
    | Bind
    | Try({ id: int, catches: bool, fin: bool, depth: int })
    | Handler({ id: int, fin: bool, depth: int })
    | Fin({ id: int, pending: Mode })
  type Mode = Normal | Unwinding(int)

  var stack: List[Frame]
  var binds: List[Binding]
  var mode: Mode
  var nextTry: int
  var finRuns: int -> int
  var lastSetFailed: str

  pure def visible(bs: List[Binding], v: str): int =
    bs.foldl(roots.get(v), (cur, b) => if (b.v == v) b.value else cur)
  pure def view(bs: List[Binding]): str -> int = Vars.mapBy(v => visible(bs, v))
  pure def markers(st: List[Frame]): int = st.foldl(0, (n, f) => if (f == Bind) n + 1 else n)

  def top: Frame = stack[stack.length() - 1]
  def rest: List[Frame] = stack.slice(0, stack.length() - 1)
  def room: bool = stack.length() < Depth
  action keep = all { nextTry' = nextTry, finRuns' = finRuns, lastSetFailed' = "" }

  pure def isBind(f: Frame): bool = f == Bind
  pure def isFin(f: Frame): bool = match f { | Fin(_) => true | _ => false }
  pure def isTryOrHandler(f: Frame): bool = match f { | Try(_) => true | Handler(_) => true | _ => false }
  pure def finId(f: Frame): int = match f { | Fin(x) => x.id | _ => -1 }
  pure def finPending(f: Frame): Mode = match f { | Fin(x) => x.pending | _ => Normal }

  pure def afterLeave(f: Frame, below: List[Frame]): List[Frame] = match f {
    | Try(t) => if (t.fin) below.append(Fin({ id: t.id, pending: Normal })) else below
    | Handler(h) => if (h.fin) below.append(Fin({ id: h.id, pending: Normal })) else below
    | _ => below
  }

  pure def unwindNext(f: Frame, below: List[Frame], m: Mode): { st: List[Frame], mode: Mode, ran: int } = match f {
    | Bind => { st: below, mode: m, ran: -1 }
    | Try(t) =>
      if (t.catches) { st: below.append(Handler({ id: t.id, fin: t.fin, depth: t.depth })), mode: Normal, ran: -1 }
      else if (t.fin) { st: below.append(Fin({ id: t.id, pending: m })), mode: Normal, ran: -1 }
      else { st: below, mode: m, ran: -1 }
    | Handler(h) => { st: if (h.fin) below.append(Fin({ id: h.id, pending: m })) else below, mode: m, ran: -1 }
    | Fin(x) => { st: below, mode: m, ran: x.id }
  }

  action init = all {
    stack' = [], binds' = [], mode' = Normal, nextTry' = 0, finRuns' = Map(), lastSetFailed' = "",
  }

  action bind(v: str, x: int): bool = all {
    mode == Normal, room, stack' = stack.append(Bind), binds' = binds.append({ v: v, value: x }), mode' = mode, keep,
  }
  def popBinds = binds.slice(0, binds.length() - 1)
  action unbind = all { mode == Normal, stack.length() > 0, isBind(top), stack' = rest, binds' = popBinds, mode' = mode, keep }
  action enterTry(c: bool, f: bool): bool = all {
    mode == Normal, room, nextTry < Tries,
    stack' = stack.append(Try({ id: nextTry, catches: c, fin: f, depth: binds.length() })), binds' = binds,
    mode' = mode, nextTry' = nextTry + 1, lastSetFailed' = "",
    finRuns' = if (f) finRuns.put(nextTry, 0) else finRuns,
  }
  action leaveTry = all {
    mode == Normal, stack.length() > 0, isTryOrHandler(top),
    stack' = afterLeave(top, rest), binds' = binds, mode' = mode, keep,
  }
  action finishFinally = all {
    mode == Normal, stack.length() > 0, isFin(top),
    stack' = rest, binds' = binds, mode' = finPending(top), nextTry' = nextTry,
    finRuns' = finRuns.setBy(finId(top), n => n + 1), lastSetFailed' = "",
  }
  action raise(e: int): bool = all { mode == Normal, stack' = stack, binds' = binds, mode' = Unwinding(e), keep }
  action unwindStep = all {
    stack.length() > 0, mode != Normal,
    val r = unwindNext(top, rest, mode)
    all {
      stack' = r.st, mode' = r.mode, nextTry' = nextTry, lastSetFailed' = "",
      binds' = if (isBind(top)) popBinds else binds,
      finRuns' = if (r.ran >= 0) finRuns.setBy(r.ran, n => n + 1) else finRuns,
    },
  }
  pure def innermost(bs: List[Binding], v: str): int =
    bs.indices().fold(-1, (best, i) => if (bs[i].v == v) i else best)
  action setBang(v: str, x: int): bool = all {
    mode == Normal, stack' = stack, nextTry' = nextTry, finRuns' = finRuns,
    val i = innermost(binds, v)
    if (i < 0) all { binds' = binds, mode' = Unwinding(99), lastSetFailed' = v }
    else all { binds' = binds.replaceAt(i, { v: v, value: x }), mode' = mode, lastSetFailed' = "" },
  }

  action step = any {
    nondet v = Vars.oneOf()
    nondet x = Vals.oneOf()
    nondet c = Set(true, false).oneOf()
    nondet f = Set(true, false).oneOf()
    any { bind(v, x), setBang(v, x), enterTry(c, f) },
    unbind, leaveTry, finishFinally, raise(1), unwindStep,
  }

  val vars = (stack, binds, mode, nextTry, finRuns, lastSetFailed)

  val bindsMatchMarkers = binds.length() == markers(stack)
  val catchRestoresBindings = stack.indices().forall(i => match stack[i] {
    | Handler(h) => markers(stack.slice(0, i)) == h.depth
    | Try(t) => markers(stack.slice(0, i)) == t.depth
    | _ => true
  })
  val finallyAtMostOnce = finRuns.keys().forall(t => finRuns.get(t) <= 1)
  pure def frameId(f: Frame): int = match f { | Try(t) => t.id | Handler(h) => h.id | Fin(x) => x.id | _ => -1 }
  val goneTriesRanFinally = finRuns.keys().forall(t =>
    stack.indices().exists(i => frameId(stack[i]) == t) or finRuns.get(t) == 1)
  val setNeedsBinding = lastSetFailed != "" implies (mode != Normal and innermost(binds, lastSetFailed) < 0)
  val emptyStackSeesRoots = stack.length() == 0 implies view(binds) == roots
  temporal unwindingOnlyPops = always(orKeep(
    (mode != Normal and next(mode) != Normal) implies next(stack).length() <= stack.length(), vars))
}

module small {
  import unwind(Depth = 4, Tries = 2).*

  run catchSeesRootTest =
    init.then(enterTry(true, true)).then(bind("x", 1)).then(raise(1))
        .then(unwindStep).then(unwindStep)
        .expect(visible(binds, "x") == 0 and mode == Normal)

  run finallyThrowReplacesTest =
    init.then(enterTry(false, true)).then(raise(1)).then(unwindStep)
        .then(raise(2)).then(unwindStep)
        .expect(mode == Unwinding(2) and finRuns.get(0) == 1)

  run setBangUnboundTest = init.then(setBang("x", 2)).expect(lastSetFailed == "x" and mode != Normal)
  run setBangBoundTest =
    init.then(bind("x", 1)).then(setBang("x", 2)).expect(visible(binds, "x") == 2)
        .then(unbind).expect(visible(binds, "x") == 0)
}
