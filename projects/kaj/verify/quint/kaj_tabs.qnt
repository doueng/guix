// Formal model of kaj's tab ordering, close-heir focus (right else left), and close guards.
module kaj_tabs {
  pure val MAX_TABS = 5

  var tabs: List[int]
  var guarded: Set[int]
  var active: int
  var next_id: int

  action init = all {
    tabs' = [],
    guarded' = Set(),
    active' = 0,
    next_id' = 1,
  }

  action openTab(is_guarded: bool): bool = {
    val id = next_id
    all {
      tabs.length() < MAX_TABS,
      tabs' = tabs.append(id),
      guarded' = if (is_guarded) guarded.union(Set(id)) else guarded,
      active' = tabs.length(),
      next_id' = next_id + 1,
    }
  }

  action closeTab(idx: int, force: bool): bool = {
    val n = tabs.length()
    val pid = if (idx >= 0 and idx < n) tabs[idx] else -1
    val can_close = force or not(guarded.contains(pid))
    val new_tabs = tabs.slice(0, idx).concat(tabs.slice(idx + 1, n))
    val new_active =
      if (n <= 1) 0
      else if (active == idx) (if (idx < n - 1) idx else n - 2)
      else if (active > idx) active - 1
      else active
    all {
      idx >= 0 and idx < n,
      can_close,
      tabs' = new_tabs,
      guarded' = guarded.exclude(Set(pid)),
      active' = new_active,
      next_id' = next_id,
    }
  }

  action step = any {
    openTab(false),
    openTab(true),
    nondet idx = 0.to(MAX_TABS - 1).oneOf()
    any {
      closeTab(idx, false),
      closeTab(idx, true),
    }
  }

  val activeInBounds = (tabs.length() == 0 and active == 0) or (active >= 0 and active < tabs.length())
  val uniqueTabIds = tabs.indices().map(i => tabs[i]).size() == tabs.length()
  val allInvariants = and { activeInBounds, uniqueTabIds }
}
