// -*- mode: quint; -*-
module readerModel {
  const MaxLen: int
  const MaxRuns: int

  type Mode = Blank | Clj | Shell

  var buf: List[str]
  var ran: List[(Mode, List[str])]

  pure val Chars = Set("(", ")", "a")

  pure def mode(b: List[str]): Mode =
    if (b.length() == 0) Blank else if (b[0] == "(") Clj else Shell

  pure def scan(b: List[str]): { depth: int, broken: bool } =
    b.foldl({ depth: 0, broken: false }, (s, c) =>
      if (c == "(") { ...s, depth: s.depth + 1 }
      else if (c == ")" and s.depth == 0) { ...s, broken: true }
      else if (c == ")") { ...s, depth: s.depth - 1 }
      else s)

  pure def incomplete(b: List[str]): bool = {
    val s = scan(b)
    match mode(b) {
      | Blank => false
      | Clj => s.depth > 0 and not(s.broken)
      | Shell => s.depth > 0
    }
  }

  pure def closers(n: int): List[str] = 1.to(n).fold([], (l, _i) => l.append(")"))

  pure def trimEnd(b: List[str]): List[str] = {
    val keep = b.indices().filter(i => b[i] != "NL").fold(-1, (m, i) => if (i > m) i else m)
    b.slice(0, keep + 1)
  }

  action init = all { buf' = [], ran' = [] }

  action typeChar(c: str): bool = all {
    buf.length() < MaxLen,
    buf' = buf.append(c), ran' = ran,
  }

  action enter = all {
    ran.length() < MaxRuns,
    if (mode(buf) == Clj and incomplete(buf) and buf.length() > 0 and buf[buf.length() - 1] == "NL") {
      all { buf' = [], ran' = ran.append((Clj, trimEnd(buf).concat(closers(scan(buf).depth)))) }
    } else if (incomplete(buf)) {
      all { buf.length() < MaxLen, buf' = buf.append("NL"), ran' = ran }
    } else if (mode(buf) == Blank) {
      all { buf' = [], ran' = ran }
    } else {
      all { buf' = [], ran' = ran.append((mode(buf), buf)) }
    }
  }

  action step = any {
    nondet c = oneOf(Chars)
    typeChar(c),
    enter,
  }

  val ranComplete = ran.indices().forall(i => not(incomplete(ran[i]._2)))
  val modeByFirstChar = ran.indices().forall(i => ran[i]._1 == mode(ran[i]._2))
  val newlineOnlyWhenOpen = buf.indices().forall(i => buf[i] != "NL" or incomplete(buf.slice(0, i)))
  val typeOK = buf.length() <= MaxLen and ran.length() <= MaxRuns
}

module readerAll {
  import readerModel(MaxLen = 4, MaxRuns = 1).*

  run openFormContinuesTest =
    init.then(typeChar("(")).then(typeChar("a")).then(enter)
      .expect(buf == ["(", "a", "NL"] and ran == [])
      .then(enter)
      .expect(buf == [] and ran == [(Clj, ["(", "a", ")"])])

  run commandLineRunsTest =
    init.then(typeChar("a")).then(typeChar("(")).then(enter)
      .expect(buf == ["a", "(", "NL"])
      .then(typeChar(")")).then(enter)
      .expect(ran == [(Shell, ["a", "(", "NL", ")"])])

  run strayCloserRunsTest =
    init.then(typeChar("(")).then(typeChar(")")).then(typeChar(")")).then(typeChar("(")).then(enter)
      .expect(ran == [(Clj, ["(", ")", ")", "("])])
}

module reader {
  import readerModel(MaxLen = 5, MaxRuns = 2).*
}
