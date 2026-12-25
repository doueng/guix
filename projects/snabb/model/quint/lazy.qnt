// -*- mode: quint; -*-
module lazy {
  const N: int
  const C: int
  const Throws: Set[int]
  const Match: int
  const Calls: int
  const Retry: bool

  var realized: Set[int]
  var calls: List[int]
  var pos: int
  var someDone: bool
  var threw: bool
  var endAt: int

  pure def chunkOf(i: int): Set[int] =
    val s = (i / C) * C
    s.to(if (s + C - 1 < N - 1) s + C - 1 else N - 1)
  pure def count(l: List[int], x: int): int = l.foldl(0, (n, y) => if (y == x) n + 1 else n)
  pure def sorted(l: List[int]): bool = l.indices().forall(i => i == 0 or l[i - 1] <= l[i])

  pure def force(r: Set[int], cs: List[int], e: int, i: int): { r: Set[int], cs: List[int], threw: bool, e: int } =
    if (i >= N or i >= e or r.contains(i)) { r: r, cs: cs, threw: false, e: e }
    else
      val todo = chunkOf(i).filter(j => not(r.contains(j)))
      val lo = todo.fold(N, (m, j) => if (j < m) j else m)
      val hi = todo.fold(-1, (m, j) => if (j > m) j else m)
      val bad = todo.filter(j => Throws.contains(j)).fold(N, (m, j) => if (j < m) j else m)
      val upto = if (bad < N) bad else hi
      { r: if (bad < N) r else r.union(todo), cs: cs.concat(range(lo, upto + 1)), threw: bad < N,
        e: if (bad < N and not(Retry)) (bad / C) * C else e }

  action init = all { realized' = Set(), calls' = [], pos' = 0, someDone' = false, threw' = false, endAt' = N }

  action access(i: int, newPos: int): bool = all {
    val f = force(realized, calls, endAt, i)
    all { realized' = f.r, calls' = f.cs, threw' = f.threw, endAt' = f.e, pos' = if (f.threw) pos else newPos, someDone' = someDone },
  }
  action first = all { pos < N, access(pos, pos) }
  action rest = all { pos < N, access(pos, pos + 1) }
  action nxt = all {
    pos < N,
    val a = force(realized, calls, endAt, pos)
    val b = if (a.threw) a else force(a.r, a.cs, a.e, pos + 1)
    all { realized' = b.r, calls' = b.cs, threw' = b.threw, endAt' = b.e, pos' = if (b.threw) pos else pos + 1, someDone' = someDone },
  }
  action someStep = all {
    not(someDone), pos < N,
    if (pos == Match) {
      val f = force(realized, calls, endAt, pos)
      all { realized' = f.r, calls' = f.cs, threw' = f.threw, endAt' = f.e, pos' = pos, someDone' = not(f.threw) }
    }
    else nxt,
  }

  action ended = all { someDone or pos >= N or calls.length() >= Calls, realized' = realized, calls' = calls, pos' = pos, someDone' = someDone, threw' = threw, endAt' = endAt }

  action step = if (someDone or calls.length() >= Calls) ended else any { first, rest, nxt, someStep, ended }
  val vars = (realized, calls, pos, someDone, threw, endAt)

  val memoOnce = 0.to(N - 1).forall(i => count(calls, i) <= 1 or (Retry and Throws.contains(i)))
  val retryKeepsEnd = Retry implies endAt == N
  val nothingPastEnd = realized.forall(i => i < endAt)
  val inOrder = sorted(calls)
  val wholeChunks = realized.forall(i => chunkOf(i).subseteq(realized))
  val onDemand = C == 1 implies realized.forall(i => i <= pos)
  val someStopsAtMatch = (someDone and C == 1) implies realized == 0.to(Match)
}

module unchunked {
  import lazy(N = 5, C = 1, Throws = Set(3), Match = 1, Calls = 8, Retry = false).*

  run restVsNextTest = init.then(rest).expect(realized == Set(0))
  run nextTest = init.then(nxt).expect(realized == Set(0, 1))
  run someTest = init.then(someStep).then(someStep).expect(someDone and realized == Set(0, 1))
  run throwEndsTest =
    init.then(nxt).then(nxt).then(nxt).then(nxt).then(first)
        .expect(count(calls, 3) == 1 and endAt == 3 and realized == Set(0, 1, 2))
}

module body {
  import lazy(N = 5, C = 1, Throws = Set(3), Match = 1, Calls = 8, Retry = true).*

  run throwRetriesTest =
    init.then(nxt).then(nxt).then(nxt).then(nxt)
        .expect(calls == [0, 1, 2, 3, 3] and threw and endAt == 5 and realized == Set(0, 1, 2))
}

module chunked {
  import lazy(N = 6, C = 3, Throws = Set(4), Match = 1, Calls = 8, Retry = false).*

  run firstChunkTest = init.then(first).expect(calls == [0, 1, 2])
  run someChunkTest = init.then(someStep).then(someStep).expect(someDone and realized == Set(0, 1, 2))
  run throwChunkTest = init.then(nxt).then(nxt).then(nxt).then(first)
                           .expect(calls == [0, 1, 2, 3, 4] and endAt == 3 and realized == Set(0, 1, 2))
}
