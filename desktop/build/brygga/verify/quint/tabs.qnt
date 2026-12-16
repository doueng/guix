module tabs {
  const MaxTabs: int
  const MaxPanes: int
  const RecentHeir: bool
  const WrapFocus: bool
  const WrapMove: bool

  pure val Ids = 1.to(MaxTabs)
  pure val Labels = Set("", "x")
  pure val Numbers = 1.to(9)

  var tabs: List[int]
  var active: int
  var label: int -> str
  var panes: int -> int
  var rank: int -> int

  // Bounded range(0, MaxTabs) folds so Apalache can unroll symbolically.
  pure def idx(l: List[int]): Set[int] = 0.to(MaxTabs - 1).filter(i => i < l.length())
  pure def indexOf(l: List[int], x: int): int =
    idx(l).fold(-1, (acc, i) => if (l[i] == x) i else acc)
  pure def removeAt(l: List[int], i: int): List[int] =
    range(0, MaxTabs).foldl([], (acc, k) => if (k < l.length() and k != i) acc.append(l[k]) else acc)
  pure def prepend(x: int, l: List[int]): List[int] =
    range(0, MaxTabs).foldl([x], (acc, k) => if (k < l.length()) acc.append(l[k]) else acc)
  pure def elems(l: List[int]): Set[int] = idx(l).map(i => l[i])
  pure def neighbour(l: List[int], x: int): int =
    val i = indexOf(l, x)
    if (i + 1 < l.length()) l[i + 1] else if (i > 0) l[i - 1] else 0
  pure def ranked(r: int -> int, k: int): int = Ids.fold(0, (a, i) => if (r.get(i) == k) i else a)
  pure def heir(l: List[int], r: int -> int, x: int): int =
    if (RecentHeir) ranked(r, 1) else neighbour(l, x)
  pure def touch(r: int -> int, x: int): int -> int =
    if (x == 0) r else Ids.mapBy(i => if (i == x) 0 else if (r.get(i) < r.get(x)) r.get(i) + 1 else r.get(i))
  pure def drop(r: int -> int, x: int): int -> int =
    Ids.mapBy(i => if (i == x) MaxTabs else if (r.get(i) > r.get(x) and r.get(i) < MaxTabs) r.get(i) - 1 else r.get(i))
  pure def tabAt(l: List[int], n: int): int =
    if (n < 9 and n <= l.length()) l[n - 1] else l[l.length() - 1]
  pure def insertBefore(l: List[int], x: int, y: int): List[int] =
    range(0, MaxTabs).foldl([], (acc, k) =>
      if (k >= l.length()) acc else if (l[k] == y) acc.append(x).append(y) else acc.append(l[k]))

  val open = elems(tabs)
  def number(t: int): int = indexOf(tabs, t) + 1
  def closeHeir(t: int): int = heir(tabs, rank, t)

  action init = all {
    tabs' = [1], active' = 1, rank' = Ids.mapBy(i => if (i == 1) 0 else MaxTabs),
    label' = Ids.mapBy(_ => ""),
    panes' = Ids.mapBy(i => if (i == 1) 1 else 0),
  }

  action newTab = all {
    tabs.length() < MaxTabs,
    val id = Ids.exclude(open).fold(MaxTabs + 1, (a, i) => if (i < a) i else a)
    all {
      tabs' = tabs.append(id), active' = id, rank' = touch(rank, id),
      label' = label.set(id, ""), panes' = panes.set(id, 1),
    },
  }

  action closeTab(t: int): bool = all {
    open.contains(t),
    val rest = removeAt(tabs, indexOf(tabs, t))
    val now = if (t == active) closeHeir(t) else active
    all {
      tabs' = rest,
      active' = now,
      rank' = touch(drop(rank, t), now),
      panes' = panes.set(t, 0), label' = label.set(t, ""),
    },
  }

  action split = all {
    active != 0, panes.get(active) < MaxPanes,
    panes' = panes.setBy(active, p => p + 1),
    tabs' = tabs, active' = active, label' = label, rank' = rank,
  }

  action closePane = all {
    active != 0,
    if (panes.get(active) > 1)
      all { panes' = panes.setBy(active, p => p - 1), tabs' = tabs, active' = active, label' = label, rank' = rank }
    else closeTab(active),
  }

  action focus(t: int): bool = all {
    active' = t, rank' = touch(rank, t), tabs' = tabs, label' = label, panes' = panes,
  }

  action nextTab = all {
    active != 0,
    val i = indexOf(tabs, active)
    focus(if (i + 1 < tabs.length()) tabs[i + 1] else if (WrapFocus) tabs[0] else active),
  }
  action previousTab = all {
    active != 0,
    val i = indexOf(tabs, active)
    focus(if (i > 0) tabs[i - 1] else if (WrapFocus) tabs[tabs.length() - 1] else active),
  }

  action selectTab(n: int): bool = all { active != 0, tabs.length() > 0, focus(tabAt(tabs, n)) }

  action focusElsewhere(t: int): bool = all { open.contains(t), focus(t) }

  action move(d: int): bool = all {
    active != 0,
    val i = indexOf(tabs, active)
    val j = i + d
    val n = tabs.length()
    val rest = removeAt(tabs, indexOf(tabs, active))
    tabs' = if (j >= 0 and j < n)
              (if (d < 0) insertBefore(rest, active, tabs[j])
               else if (j + 1 < n) insertBefore(rest, active, tabs[j + 1])
               else rest.append(active))
            else if (WrapMove and n > 1)
              (if (d < 0) rest.append(active) else insertBefore(rest, active, tabs[0]))
            else tabs,
    active' = active, label' = label, panes' = panes, rank' = rank,
  }

  action rename(l: str): bool = all {
    active != 0,
    label' = label.set(active, l),
    tabs' = tabs, active' = active, panes' = panes, rank' = rank,
  }

  action step = any {
    newTab,
    all { tabs.length() > 0, nondet t = open.oneOf() closeTab(t) },
    split, closePane, nextTab, previousTab,
    nondet n = Numbers.oneOf() selectTab(n),
    nondet d = Set(-1, 1).oneOf() move(d),
    nondet l = Labels.oneOf() rename(l),
    all { tabs.length() > 0, nondet t = open.oneOf() focusElsewhere(t) },
  }

  val typeOK = and {
    tabs.length() <= MaxTabs, open.subseteq(Ids),
    Ids.forall(i => Labels.contains(label.get(i)) and panes.get(i) >= 0 and panes.get(i) <= MaxPanes),
  }
  val focusValid = if (tabs.length() == 0) active == 0 else open.contains(active)
  val distinct = open.size() == tabs.length()
  val panesValid = Ids.forall(i => (panes.get(i) > 0) == open.contains(i) and (open.contains(i) or label.get(i) == ""))
  val recentValid = Ids.forall(i => if (open.contains(i)) rank.get(i) < tabs.length() else rank.get(i) == MaxTabs)
    and Ids.forall(i => Ids.forall(j => (i != j and open.contains(i) and open.contains(j)) implies rank.get(i) != rank.get(j)))
    and (active != 0 implies rank.get(active) == 0)
  val numbersReach = tabs.length() > 0 implies Numbers.forall(n => open.contains(tabAt(tabs, n)))

  val vars = (tabs, active, label, panes, rank)

  temporal closeFocusesHeir = always(orKeep(
    (active != 0 and not(elems(next(tabs)).contains(active))) implies next(active) == closeHeir(active),
    vars))
  temporal otherCloseKeepsFocus = always(orKeep(
    (next(tabs).length() < tabs.length() and elems(next(tabs)).contains(active)) implies next(active) == active,
    vars))
  temporal closeKeepsOrder = always(orKeep(
    next(tabs).length() < tabs.length() implies idx(tabs).exists(i => next(tabs) == removeAt(tabs, i)),
    vars))
  temporal newTabIsLastAndFocused = always(orKeep(
    next(tabs).length() > tabs.length() implies
      (next(active) == next(tabs)[tabs.length()] and next(tabs).slice(0, tabs.length()) == tabs),
    vars))
  temporal moveKeepsFocus = always(orKeep(
    (next(tabs) != tabs and next(tabs).length() == tabs.length()) implies
      (next(active) == active and next(label) == label and next(panes) == panes
       and removeAt(next(tabs), indexOf(next(tabs), active)) == removeAt(tabs, indexOf(tabs, active))),
    vars))
  temporal renameFocusedOnly = always(orKeep(
    Ids.forall(i => (next(label).get(i) != label.get(i) and next(panes).get(i) > 0) implies (i == active and next(active) == active)),
    vars))

  temporal lastTabReachable =
    weakFair(selectTab(9), vars) implies always(eventually(tabs.length() == 0 or active == tabs[tabs.length() - 1]))
}

module fixed {
  import tabs(MaxTabs = 4, MaxPanes = 2, RecentHeir = false, WrapFocus = false, WrapMove = false).*

  run closeFocusesNeighbourTest =
    init.then(newTab).then(newTab).then(newTab).then(selectTab(1)).then(selectTab(2)).then(closeTab(2))
      .expect(tabs == [1, 3, 4] and active == 3)

  run closeMiddleFocusesRightTest =
    init.then(newTab).then(newTab).then(selectTab(2)).then(closeTab(2))
      .expect(tabs == [1, 3] and active == 3)
  run closeLastFocusesLeftTest =
    init.then(newTab).then(newTab).then(closeTab(3))
      .expect(tabs == [1, 2] and active == 2)
  run closeOnlyTabTest = init.then(closeTab(1)).expect(tabs == [] and active == 0)
  run closeLastPaneClosesTabTest =
    init.then(newTab).then(split).then(closePane).then(closePane)
      .expect(tabs == [1] and active == 1)
  run missingNumberIsLastTest =
    init.then(newTab).then(newTab).then(selectTab(1)).then(selectTab(5)).expect(active == 3)
  run moveRightTest =
    init.then(newTab).then(newTab).then(selectTab(1)).then(move(1))
      .expect(tabs == [2, 1, 3] and active == 1)
  run moveAtEndStaysTest = init.then(newTab).then(move(1)).expect(tabs == [1, 2])
  run nextStopsTest = init.then(newTab).then(nextTab).expect(active == 2)
  run renameTest = init.then(newTab).then(rename("x")).expect(label.get(2) == "x" and label.get(1) == "")
}

module rex {
  import tabs(MaxTabs = 4, MaxPanes = 2, RecentHeir = true, WrapFocus = false, WrapMove = false).*

  run closeFocusesRecentTest =
    init.then(newTab).then(newTab).then(newTab).then(selectTab(1)).then(selectTab(2)).then(closeTab(2))
      .expect(tabs == [1, 3, 4] and active == 1 and neighbour([1, 2, 3, 4], 2) == 3)
}

module wrapping {
  import tabs(MaxTabs = 4, MaxPanes = 2, RecentHeir = true, WrapFocus = true, WrapMove = true).*

  run nextWrapsTest = init.then(newTab).then(nextTab).expect(active == 1)
  run moveLeftWrapsTest =
    init.then(newTab).then(newTab).then(selectTab(1)).then(move(-1))
      .expect(tabs == [2, 3, 1] and active == 1)
}
