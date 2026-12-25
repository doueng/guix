module activation {
  type Token = { by: int, serial: bool, valid: bool, fromFocused: bool }
  type Cause = { person: bool, token: int }

  pure val WINS = Set(1, 2, 3)
  pure val MAX_TOKENS = 6

  var kb: int
  var ptr: int
  var tokens: int -> Token
  var used: Set[int]
  var urgent: Set[int]
  var cause: Cause
  var uses: int -> int

  action init = all {
    kb' = 1, ptr' = 1,
    tokens' = Map(), used' = Set(), urgent' = Set(),
    cause' = { person: true, token: -1 }, uses' = Map(),
  }

  action focus(w: int): bool = all {
    kb' = w, urgent' = urgent.exclude(Set(w)), cause' = { person: true, token: -1 },
    ptr' = ptr, tokens' = tokens, used' = used, uses' = uses,
  }

  action hover(w: int): bool = all {
    ptr' = w,
    kb' = kb, tokens' = tokens, used' = used, urgent' = urgent, cause' = cause, uses' = uses,
  }

  action token(w: int, serial: bool): bool = {
    val t = tokens.keys().size()
    all {
      t < MAX_TOKENS,
      tokens' = tokens.put(t, {
        by: w, serial: serial,
        valid: not(serial) or w == kb or w == ptr,
        fromFocused: w == kb,
      }),
      kb' = kb, ptr' = ptr, used' = used, urgent' = urgent, cause' = cause, uses' = uses,
    }
  }

  action activate(t: int, w: int): bool = {
    val tok = tokens.get(t)
    val live = tok.valid and not(used.contains(t))
    val focuses = live and tok.serial and tok.fromFocused
    all {
      tokens.keys().contains(t),
      used' = if (live) used.union(Set(t)) else used,
      kb' = if (focuses) w else kb,
      urgent' = if (focuses) urgent.exclude(Set(w))
                else if (live and w != kb) urgent.union(Set(w))
                else urgent,
      cause' = if (focuses) { person: false, token: t } else cause,
      uses' = if (live) uses.put(t, if (uses.keys().contains(t)) uses.get(t) + 1 else 1) else uses,
      ptr' = ptr, tokens' = tokens,
    }
  }

  action step = {
    nondet w = WINS.oneOf()
    nondet serial = Set(true, false).oneOf()
    any {
      all { w != kb, focus(w) },
      all { w != ptr, hover(w) },
      token(w, serial),
      token(w, serial),
      nondet t = tokens.keys().union(Set(0)).oneOf()
      all { tokens.keys().contains(t), activate(t, w) },
    }
  }

  val noSteal = cause.person or {
    val tok = tokens.get(cause.token)
    tok.serial and tok.fromFocused and used.contains(cause.token)
  }

  val urgentUnfocused = not(urgent.contains(kb))

  val singleUse = uses.keys().forall(t => uses.get(t) <= 1)

  val allInvariants = and { noSteal, urgentUnfocused, singleUse }

  run linkFocusesTest =
    init.then(token(1, true)).then(activate(0, 2)).expect(kb == 2 and urgent == Set())

  run hoveredTokenOnlyMarksTest =
    init.then(hover(3)).then(token(3, true)).then(activate(0, 2))
      .expect(kb == 1 and urgent == Set(2))

  run staleTokenDoesNothingTest =
    init.then(token(2, true)).then(activate(0, 3)).expect(kb == 1 and urgent == Set())

  run tokenIsSingleUseTest =
    init.then(token(1, true)).then(activate(0, 2)).then(focus(1)).then(activate(0, 3))
      .expect(kb == 1 and urgent == Set())
}
