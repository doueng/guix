module modal {
  type Mode = Normal | Insert | Replace | Visual | VisualLine | VisualBlock | Cmdline

  type Key = Esc | KInsert | KReplace | Kv | KV | KCtrlV | KColon | KEnter
    | KOp | KChangeOp | KMotion | KType | KEdit | KCount
    | KJump
    | KLand
    | KNone

  var mode: Mode
  type Pend = NoPend | CountPend | OpPend | ChangePend

  var pend: Pend
  type Jump = NoJump | Char1 | Char2 | Labels

  var jump: Jump
  var dirty: bool
  var steps: int

  pure def isVisual(m: Mode): bool = m == Visual or m == VisualLine or m == VisualBlock

  pure def keyStep(m: Mode, p: Pend, k: Key): (Mode, Pend, bool) =
    match m {
      | Normal =>
        if (p == OpPend) match k {
          | KMotion => (Normal, NoPend, true)
          | KOp => (Normal, NoPend, true)
          | KCount => (Normal, OpPend, false)
          | _ => (Normal, NoPend, false)
        } else if (p == ChangePend) match k {
          | KMotion => (Insert, NoPend, true)
          | KChangeOp => (Insert, NoPend, true)
          | KCount => (Normal, ChangePend, false)
          | _ => (Normal, NoPend, false)
        } else match k {
          | KInsert => (Insert, NoPend, false)
          | KReplace => (Replace, NoPend, false)
          | Kv => (Visual, NoPend, false)
          | KV => (VisualLine, NoPend, false)
          | KCtrlV => (VisualBlock, NoPend, false)
          | KColon => (Cmdline, NoPend, false)
          | KOp => (Normal, OpPend, false)
          | KChangeOp => (Normal, ChangePend, false)
          | KCount => (Normal, CountPend, false)
          | KEdit => (Normal, NoPend, true)
          | _ => (Normal, NoPend, false)
        }
      | Insert => match k { | Esc => (Normal, NoPend, false) | _ => (Insert, NoPend, k == KType) }
      | Replace => match k { | Esc => (Normal, NoPend, false) | _ => (Replace, NoPend, k == KType) }
      | Cmdline => match k {
          | Esc => (Normal, NoPend, false)
          | KEnter => (Normal, NoPend, true)
          | _ => (Cmdline, NoPend, false)
        }
      | _ => match k {
          | Esc => (Normal, NoPend, false)
          | Kv => if (m == Visual) (Normal, NoPend, false) else (Visual, NoPend, false)
          | KV => if (m == VisualLine) (Normal, NoPend, false) else (VisualLine, NoPend, false)
          | KCtrlV => if (m == VisualBlock) (Normal, NoPend, false) else (VisualBlock, NoPend, false)
          | KOp => (Normal, NoPend, true)
          | KChangeOp => (Insert, NoPend, true)
          | KEdit => (Normal, NoPend, true)
          | KColon => (Cmdline, NoPend, false)
          | _ => (m, NoPend, false)
        }
    }

  pure def jumpStep(m: Mode, p: Pend, j: Jump, k: Key): (Mode, Pend, Jump, bool) =
    if (j == NoJump) {
      if (k == KJump and (m == Normal or isVisual(m))) (m, p, Char1, false)
      else {
        val k2 = if (k == KJump) KType else if (k == KLand) KMotion else if (k == KNone) KType else k
        val r = keyStep(m, p, k2)
        (r._1, r._2, NoJump, r._3)
      }
    }
    else if (k == Esc) (m, NoPend, NoJump, false)
    else if (j == Char1) (m, p, Char2, false)
    else if (j == Char2 and k == KNone) (m, NoPend, NoJump, false)
    else if (j == Char2 and k != KLand) (m, p, Labels, false)
    else if (k == KLand) {
      val r = keyStep(m, p, KMotion)
      (r._1, r._2, NoJump, r._3)
    }
    else (m, p, Labels, false)

  action init = all { mode' = Normal, pend' = NoPend, jump' = NoJump, dirty' = false, steps' = 0 }

  action press(k: Key): bool = {
    val r = jumpStep(mode, pend, jump, k)
    val d = dirty or r._4
    val idle = r._1 == Normal and r._2 == NoPend and r._3 == NoJump
    all {
      steps < 4,
      mode' = r._1,
      pend' = r._2,
      jump' = r._3,
      dirty' = if (idle) false else d,
      steps' = if (idle and d) steps + 1 else steps,
    }
  }

  action step = nondet k = Set(Esc, KInsert, KReplace, Kv, KV, KCtrlV, KColon, KEnter, KOp, KChangeOp, KMotion, KType, KEdit, KCount, KJump, KLand, KNone).oneOf()
    press(k)

  val pendingOnlyInNormal = pend != NoPend implies mode == Normal
  val idleIsCommitted = (mode == Normal and pend == NoPend and jump == NoJump) implies not(dirty)
  val jumpOnlyInNormalOrVisual = jump != NoJump implies (mode == Normal or isVisual(mode))
  val jumpInVisualHasNoOperator = (jump != NoJump and isVisual(mode)) implies pend == NoPend
  val inv = pendingOnlyInNormal and idleIsCommitted and jumpOnlyInNormalOrVisual and jumpInVisualHasNoOperator
}

module modal1 {
  import modal.*

  run insertIsOneStepTest = init.then(press(KInsert)).then(press(KType)).then(press(KType))
    .expect(dirty and steps == 0).then(press(Esc)).expect(mode == Normal and not(dirty) and steps == 1)
  run escapeFromEveryModeTest = init.then(press(Kv)).then(press(Esc)).expect(mode == Normal)
    .then(press(KColon)).then(press(Esc)).expect(mode == Normal)
    .then(press(KOp)).then(press(Esc)).expect(mode == Normal and pend == NoPend)
  run changeEntersInsertTest = init.then(press(KChangeOp)).then(press(KChangeOp)).expect(mode == Insert and dirty)
  run visualToggleTest = init.then(press(Kv)).then(press(KV)).expect(mode == VisualLine).then(press(KV)).expect(mode == Normal)
  run countedMotionMovesTest = init.then(press(KCount)).then(press(KMotion)).expect(pend == NoPend and steps == 0)
  run countedDeleteIsOneStepTest = init.then(press(KCount)).then(press(KOp)).then(press(KCount)).expect(pend == OpPend)
    .then(press(KMotion)).expect(pend == NoPend and steps == 1)
  run jumpDeleteIsOneStepTest = init.then(press(KOp)).then(press(KJump)).then(press(KType)).then(press(KType))
    .expect(jump == Labels and pend == OpPend and not(dirty))
    .then(press(KType)).expect(jump == Labels and pend == OpPend)
    .then(press(KLand)).expect(jump == NoJump and pend == NoPend and steps == 1)
  run jumpChangeEntersInsertTest = init.then(press(KChangeOp)).then(press(KJump)).then(press(KType)).then(press(KLand))
    .expect(mode == Insert and jump == NoJump and dirty)
  run jumpEscapeKeepsVisualTest = init.then(press(Kv)).then(press(KJump)).then(press(KType)).then(press(Esc))
    .expect(mode == Visual and jump == NoJump).then(press(Esc)).expect(mode == Normal)
  run jumpNoMatchDropsOperatorTest = init.then(press(KOp)).then(press(KJump)).then(press(KType)).then(press(KNone))
    .expect(mode == Normal and pend == NoPend and jump == NoJump and steps == 0)
  run jumpKeysAreNotCommandsTest = init.then(press(KJump)).then(press(Kv)).then(press(KColon)).then(press(KInsert))
    .expect(mode == Normal and jump == Labels and not(dirty))
}
