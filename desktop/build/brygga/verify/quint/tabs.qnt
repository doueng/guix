// -*- mode: quint; -*-
// Rex's tabs as the person sees them in brygga (T431): the tab bar's order and
// numbers, which tab has focus, each tab's name and panes, and what every tab
// command does to them.
//
// Where each rule lives:
// - Rex's server keeps the order (session.view's windows) and the active
//   window: session.new_window appends and focuses; session.close_window and
//   the close of a window's last block focus the tab focused most recently
//   before (Rex 1.0.1; its API notes say the next tab, else the previous,
//   which RecentHeir = false models); focus_next_window and
//   focus_previous_window stop at the ends; move_window reorders and leaves
//   focus.
// - The sidecar's commands (desktop/build/rexmux/sidecar/rexmux/commands.clj)
//   turn keys into those calls: Tabs: select N (Ctrl+N, Alt+Space t N) shows
//   tab N, the last for 9 or a number past the end (T385); Tabs: move
//   left/right swap the focused tab with its neighbour (T293).
// - brygga numbers the tabs 1..n in that order (screen.clj, windows.clj) and
//   shows a tab's label once the person renamed it.
// - In the windows mode (brygga.windows) each pane is a window in segel's tab
//   group, and closing a pane's window closes its tab as Tabs: close does
//   (T482), so closeTab covers it: no tab is open without a window. (A tab
//   holding an editor or a live agent asks first; kept, nothing changes.)
//
// The constants pick behaviour that is a choice, not a fact: RecentHeir
// gives a closed focused tab's focus to the tab focused before it, else to
// its right neighbour (left when it was last); WrapFocus makes
// next and previous go round at the ends, WrapMove makes moving the first tab
// left put it last (and the last right put it first).
module tabs {
  const MaxTabs: int
  const MaxPanes: int
  const RecentHeir: bool
  const WrapFocus: bool
  const WrapMove: bool

  pure val Ids = 1.to(MaxTabs)
  pure val Labels = Set("", "x")
  pure val Numbers = 1.to(9)

  // The tabs in tab-bar order, by id.
  var tabs: List[int]
  // The focused tab, 0 when there is none.
  var active: int
  // Each id's label: "" for Rex's default, else the name the person gave.
  var label: int -> str
  // Each id's panes, 0 for an id with no open tab.
  var panes: int -> int
  // How recently each open tab had focus: 0 the focused one, 1 the one
  // before, ...; MaxTabs for an id with no open tab. A rank per id, not a
  // list, so Apalache's symbolic check stays quick.
  var rank: int -> int

  // Indices up to MaxTabs, so Apalache sees a constant range.
  pure def idx(l: List[int]): Set[int] = 0.to(MaxTabs - 1).filter(i => i < l.length())
  pure def indexOf(l: List[int], x: int): int =
    idx(l).fold(-1, (acc, i) => if (l[i] == x) i else acc)
  // L without its element at I, and X before L, by appends over a constant
  // range, which Apalache can unroll.
  pure def removeAt(l: List[int], i: int): List[int] =
    range(0, MaxTabs).foldl([], (acc, k) => if (k < l.length() and k != i) acc.append(l[k]) else acc)
  pure def prepend(x: int, l: List[int]): List[int] =
    range(0, MaxTabs).foldl([x], (acc, k) => if (k < l.length()) acc.append(l[k]) else acc)
  pure def elems(l: List[int]): Set[int] = idx(l).map(i => l[i])
  // Focused tab X's neighbour in L when it closes: the next, else the
  // previous, else none.
  pure def neighbour(l: List[int], x: int): int =
    val i = indexOf(l, x)
    if (i + 1 < l.length()) l[i + 1] else if (i > 0) l[i - 1] else 0
  // The open tab of rank K in R, or 0.
  pure def ranked(r: int -> int, k: int): int = Ids.fold(0, (a, i) => if (r.get(i) == k) i else a)
  // The tab that gets focus when focused tab X closes, with ranks R.
  pure def heir(l: List[int], r: int -> int, x: int): int =
    if (RecentHeir) ranked(r, 1) else neighbour(l, x)
  // Ranks R after a focus on open tab X: X first, those before it one later.
  pure def touch(r: int -> int, x: int): int -> int =
    if (x == 0) r else Ids.mapBy(i => if (i == x) 0 else if (r.get(i) < r.get(x)) r.get(i) + 1 else r.get(i))
  // Ranks R after tab X closes: those after it one sooner.
  pure def drop(r: int -> int, x: int): int -> int =
    Ids.mapBy(i => if (i == x) MaxTabs else if (r.get(i) > r.get(x) and r.get(i) < MaxTabs) r.get(i) - 1 else r.get(i))
  // Tab N of L for Tabs: select N: the last for 9 or past the end.
  pure def tabAt(l: List[int], n: int): int =
    if (n < 9 and n <= l.length()) l[n - 1] else l[l.length() - 1]
  // L with X placed just before Y (L lacks X).
  pure def insertBefore(l: List[int], x: int, y: int): List[int] =
    range(0, MaxTabs).foldl([], (acc, k) =>
      if (k >= l.length()) acc else if (l[k] == y) acc.append(x).append(y) else acc.append(l[k]))

  val open = elems(tabs)
  // The number the bar shows on open tab T.
  def number(t: int): int = indexOf(tabs, t) + 1
  // Who gets focus when focused tab T closes.
  def closeHeir(t: int): int = heir(tabs, rank, t)

  action init = all {
    tabs' = [1], active' = 1, rank' = Ids.mapBy(i => if (i == 1) 0 else MaxTabs),
    label' = Ids.mapBy(_ => ""),
    panes' = Ids.mapBy(i => if (i == 1) 1 else 0),
  }

  // Tabs: new (Alt+Space t n): a new tab with one pane, last, focused. Rex
  // makes a new id; the model takes the least free one, which keeps it finite.
  action newTab = all {
    tabs.length() < MaxTabs,
    val id = Ids.exclude(open).fold(MaxTabs + 1, (a, i) => if (i < a) i else a)
    all {
      tabs' = tabs.append(id), active' = id, rank' = touch(rank, id),
      label' = label.set(id, ""), panes' = panes.set(id, 1),
    },
  }

  // Tab T closes: Tabs: close (Alt+Space t d, Alt+W) on the focused tab, its
  // windows closed in the windows mode, its last program ending, or another
  // client closing it.
  action closeTab(t: int): bool = all {
    open.contains(t),
    val rest = removeAt(tabs, indexOf(tabs, t))
    val now = if (t == active) closeHeir(t) else active
    all {
      tabs' = rest,
      active' = now,
      rank' = touch(drop(rank, t), now),
      // A closed id forgets its name; Rex never reuses an id.
      panes' = panes.set(t, 0), label' = label.set(t, ""),
    },
  }

  // Panes: split right in the focused tab.
  action split = all {
    active != 0, panes.get(active) < MaxPanes,
    panes' = panes.setBy(active, p => p + 1),
    tabs' = tabs, active' = active, label' = label, rank' = rank,
  }

  // Panes: close on the focused pane: the tab closes with its last pane.
  action closePane = all {
    active != 0,
    if (panes.get(active) > 1)
      all { panes' = panes.setBy(active, p => p - 1), tabs' = tabs, active' = active, label' = label, rank' = rank }
    else closeTab(active),
  }

  // Focus on tab T.
  action focus(t: int): bool = all {
    active' = t, rank' = touch(rank, t), tabs' = tabs, label' = label, panes' = panes,
  }

  // Tabs: next and previous (Alt+Space t l, t h).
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

  // Tabs: select N (Ctrl+N, Cmd+N, Alt+Space t N).
  action selectTab(n: int): bool = all { active != 0, tabs.length() > 0, focus(tabAt(tabs, n)) }

  // Another client focuses tab T: the phone, varv's inbox, rexctl.
  action focusElsewhere(t: int): bool = all { open.contains(t), focus(t) }

  // Tabs: move left and right (Alt+Space t H, t L): past the neighbour, with
  // Rex's session.move_window (before a tab, or last); at an end, wrap or
  // stay.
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

  // Tabs: rename (Alt+Space t r); an empty name gives Rex's default back.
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

  // ---- invariants ----

  val typeOK = and {
    tabs.length() <= MaxTabs, open.subseteq(Ids),
    Ids.forall(i => Labels.contains(label.get(i)) and panes.get(i) >= 0 and panes.get(i) <= MaxPanes),
  }
  // Exactly one focused tab while any are open, and it is one of them.
  val focusValid = if (tabs.length() == 0) active == 0 else open.contains(active)
  // No tab shows twice.
  val distinct = open.size() == tabs.length()
  // An open tab has a pane, a closed id none and no name.
  val panesValid = Ids.forall(i => (panes.get(i) > 0) == open.contains(i) and (open.contains(i) or label.get(i) == ""))
  // The open tabs' ranks are 0..n-1, each once, the focused tab's 0.
  val recentValid = Ids.forall(i => if (open.contains(i)) rank.get(i) < tabs.length() else rank.get(i) == MaxTabs)
    and Ids.forall(i => Ids.forall(j => (i != j and open.contains(i) and open.contains(j)) implies rank.get(i) != rank.get(j)))
    and (active != 0 implies rank.get(active) == 0)
  // Every number names a tab while any are open: 9 and a missing number
  // name the last.
  val numbersReach = tabs.length() > 0 implies Numbers.forall(n => open.contains(tabAt(tabs, n)))

  // ---- rules about one step ----

  val vars = (tabs, active, label, panes, rank)

  // Closing the focused tab focuses its heir: the tab focused before it,
  // or with RecentHeir false its right neighbour, else its left.
  temporal closeFocusesHeir = always(orKeep(
    (active != 0 and not(elems(next(tabs)).contains(active))) implies next(active) == closeHeir(active),
    vars))
  // A tab closing elsewhere leaves the focus where it is.
  temporal otherCloseKeepsFocus = always(orKeep(
    (next(tabs).length() < tabs.length() and elems(next(tabs)).contains(active)) implies next(active) == active,
    vars))
  // Closing keeps the others' order: no tab jumps (T271).
  temporal closeKeepsOrder = always(orKeep(
    next(tabs).length() < tabs.length() implies idx(tabs).exists(i => next(tabs) == removeAt(tabs, i)),
    vars))
  // A new tab is last and focused, and the others stay in order.
  temporal newTabIsLastAndFocused = always(orKeep(
    next(tabs).length() > tabs.length() implies
      (next(active) == next(tabs)[tabs.length()] and next(tabs).slice(0, tabs.length()) == tabs),
    vars))
  // Reordering keeps the focus, names and panes; it moves the focused tab
  // one place, or round an end.
  temporal moveKeepsFocus = always(orKeep(
    (next(tabs) != tabs and next(tabs).length() == tabs.length()) implies
      (next(active) == active and next(label) == label and next(panes) == panes
       and removeAt(next(tabs), indexOf(next(tabs), active)) == removeAt(tabs, indexOf(tabs, active))),
    vars))
  // Renaming names the focused tab only (a closing tab forgets its name).
  temporal renameFocusedOnly = always(orKeep(
    Ids.forall(i => (next(label).get(i) != label.get(i) and next(panes).get(i) > 0) implies (i == active and next(active) == active)),
    vars))

  // Under weak fairness of Tabs: select the last, the last tab keeps
  // getting focus (or every tab is closed): no number ever leaves it out.
  temporal lastTabReachable =
    weakFair(selectTab(9), vars) implies always(eventually(tabs.length() == 0 or active == tabs[tabs.length() - 1]))
}

// What brygga does since T431: a closed tab's focus goes to its right
// neighbour, else its left, as Rex's API notes promise and Chrome does; next,
// previous and move stop at the ends.
module fixed {
  import tabs(MaxTabs = 4, MaxPanes = 2, RecentHeir = false, WrapFocus = false, WrapMove = false).*

  // Visit 1, then 2, and close 2: focus goes on to 3, whatever came before.
  run closeFocusesNeighbourTest =
    init.then(newTab).then(newTab).then(newTab).then(selectTab(1)).then(selectTab(2)).then(closeTab(2))
      .expect(tabs == [1, 3, 4] and active == 3)

  // Close the focused middle tab: its right neighbour gets focus.
  run closeMiddleFocusesRightTest =
    init.then(newTab).then(newTab).then(selectTab(2)).then(closeTab(2))
      .expect(tabs == [1, 3] and active == 3)
  // Close the focused last tab: its left neighbour gets focus.
  run closeLastFocusesLeftTest =
    init.then(newTab).then(newTab).then(closeTab(3))
      .expect(tabs == [1, 2] and active == 2)
  // The last tab can close, and then there is none.
  run closeOnlyTabTest = init.then(closeTab(1)).expect(tabs == [] and active == 0)
  // A pane's close takes its tab with it once it is the last.
  run closeLastPaneClosesTabTest =
    init.then(newTab).then(split).then(closePane).then(closePane)
      .expect(tabs == [1] and active == 1)
  // Tab 5 of three is the last (T385); 9 is always the last.
  run missingNumberIsLastTest =
    init.then(newTab).then(newTab).then(selectTab(1)).then(selectTab(5)).expect(active == 3)
  // Moving right swaps with the neighbour and keeps focus (T293).
  run moveRightTest =
    init.then(newTab).then(newTab).then(selectTab(1)).then(move(1))
      .expect(tabs == [2, 1, 3] and active == 1)
  // At the right end nothing moves.
  run moveAtEndStaysTest = init.then(newTab).then(move(1)).expect(tabs == [1, 2])
  // Next stops at the last tab.
  run nextStopsTest = init.then(newTab).then(nextTab).expect(active == 2)
  // Renaming names the focused tab.
  run renameTest = init.then(newTab).then(rename("x")).expect(label.get(2) == "x" and label.get(1) == "")
}

// Rex 1.0.1 on its own: session.close_window and a window's last block
// closing give the focus back to the tab focused before (T431). Before T431
// brygga left it there; the test is a trace where that breaks fixed's rule.
module rex {
  import tabs(MaxTabs = 4, MaxPanes = 2, RecentHeir = true, WrapFocus = false, WrapMove = false).*

  // Visit 1, then 2, and close 2: focus goes back to 1, not on to 3.
  run closeFocusesRecentTest =
    init.then(newTab).then(newTab).then(newTab).then(selectTab(1)).then(selectTab(2)).then(closeTab(2))
      .expect(tabs == [1, 3, 4] and active == 1 and neighbour([1, 2, 3, 4], 2) == 3)
}

// The alternative: next, previous and move go round at the ends.
module wrapping {
  import tabs(MaxTabs = 4, MaxPanes = 2, RecentHeir = true, WrapFocus = true, WrapMove = true).*

  run nextWrapsTest = init.then(newTab).then(nextTab).expect(active == 1)
  run moveLeftWrapsTest =
    init.then(newTab).then(newTab).then(selectTab(1)).then(move(-1))
      .expect(tabs == [2, 3, 1] and active == 1)
}

