// STRÖM (Project 4) — Quint Formal Model of Bitemporal Keyframe, Retraction,
// Privacy Tombstone & Time-Travel Scrub Consistency.
//
// Models virke.facts OpKind semantics:
//   - "assert"    : sets (entity, attr) -> val (+1 delta, and -1 delta on previous val)
//   - "retract"   : retracts (entity, attr) (-1 delta on previous val; reversible by backward scrub)
//   - "keyframe"  : full state checkpoint at current tx for O(1) bounded jump + forward replay
//   - "tombstone" : physical privacy erasure (`facts forget`) of an entity across ALL history
//                   including keyframes and scrub views (monotonic erasure; never resurrects!)
//
// Key invariants verified via randomized trace simulation (`quint run`):
//   1. invLiveMatchesOracle      : incremental DBSP tip state == reference bitemporal oracle at tip
//   2. invScrubMatchesOracle     : time-travel scrub view == reference oracle at cursor after ANY
//                                  sequence of forward, backward (inverse-delta), and keyframe jumps
//   3. invRoundTripEquivalence   : scrubbing backward then returning to tip yields exact liveState
//   4. invTombstoneNeverResurrects: no tombstoned entity ever exists in liveState, scrubState, or keyframes
//   5. invKeyframeSound          : every stored keyframe snapshot equals oracle state at its tx

module strom_timetravel {
  // Finite domain for dense state-space exploration; cap tombstones at 2 entities
  // so every trace exercises rich assert/retract/keyframe/scrub over live state
  // simultaneously with irreversible privacy tombstones.
  pure val ENTITIES: Set[int] = Set(1, 2, 3, 4, 5)
  pure val ATTRS: Set[int] = Set(10, 20)
  pure val VALS: Set[int] = Set(100, 200, 300)
  pure val MAX_TX: int = 24

  type Key = (int, int) // (entity, attr)

  // Stored log record also captures previous value (prevVal = 0 means absent)
  // so O(1) inverse-delta backward scrub is well-defined for assert/retract.
  type LogEntry = {
    tx: int,
    op: str,       // "assert" | "retract" | "keyframe" | "tombstone"
    entity: int,
    attr: int,
    v: int,        // new value (0 for retract/keyframe/tombstone)
    prevVal: int   // value of (entity, attr) immediately before this tx (0 if absent)
  }

  var log: List[LogEntry]
  var tombstoned: Set[int]
  var liveState: Key -> int
  var keyframes: int -> (Key -> int)
  var cursor: int
  var scrubState: Key -> int
  var scrubbedBackOnce: bool

  // Remove a key from a map (if present)
  pure def mapRemove(m: Key -> int, k: Key): Key -> int =
    m.keys().exclude(Set(k)).mapBy(x => m.get(x))

  // Remove all keys belonging to an entity from a map (privacy erasure)
  pure def scrubEntityFromMap(m: Key -> int, e: int): Key -> int =
    m.keys().filter(k => k._1 != e).mapBy(x => m.get(x))

  // Apply one log entry forward to a materialized state (given current tombstoned set)
  pure def applyForward(st: Key -> int, entry: LogEntry, tombs: Set[int]): Key -> int =
    if (entry.op == "tombstone")
      scrubEntityFromMap(st, entry.entity)
    else if (entry.op == "keyframe")
      st
    else if (tombs.contains(entry.entity))
      scrubEntityFromMap(st, entry.entity)
    else if (entry.op == "assert")
      st.put((entry.entity, entry.attr), entry.v)
    else // "retract"
      mapRemove(st, (entry.entity, entry.attr))

  // Apply the exact DBSP inverse delta of one log entry when scrubbing backward
  // from tx = entry.tx to tx = entry.tx - 1.
  pure def applyInverse(st: Key -> int, entry: LogEntry, tombs: Set[int]): Key -> int =
    if (entry.op == "keyframe" or entry.op == "tombstone")
      st
    else if (tombs.contains(entry.entity))
      scrubEntityFromMap(st, entry.entity)
    else if (entry.prevVal == 0)
      mapRemove(st, (entry.entity, entry.attr))
    else
      st.put((entry.entity, entry.attr), entry.prevVal)

  // Ground-truth bitemporal reference oracle: replay prefix log[0..upto) from empty,
  // enforcing global privacy tombstones (matching `facts forget` physical compaction).
  pure def oracleAt(entries: List[LogEntry], upto: int, tombs: Set[int]): Key -> int =
    range(0, upto).foldl(Map(), (acc, i) => applyForward(acc, entries[i], tombs))

  // Replay from a keyframe index `kfIdx` up to `target` (kfIdx <= target)
  pure def replayFromKeyframe(
    kfState: Key -> int,
    entries: List[LogEntry],
    kfIdx: int,
    target: int,
    tombs: Set[int]
  ): Key -> int =
    range(kfIdx, target).foldl(kfState, (acc, i) => applyForward(acc, entries[i], tombs))

  // Largest keyframe tx <= target (0 if none, since keyframe 0 is always empty Map())
  pure def bestKeyframeLe(kfs: int -> (Key -> int), target: int): int =
    kfs.keys().filter(k => k <= target).fold(0, (a, b) => if (a >= b) a else b)

  action init = all {
    log' = List(),
    tombstoned' = Set(),
    liveState' = Map(),
    keyframes' = Map(0 -> Map()),
    cursor' = 0,
    scrubState' = Map(),
    scrubbedBackOnce' = false,
  }

  // Ingest an OpKind.assert (only for non-tombstoned entities, matching factd privacy check)
  action stepAssert = {
    nondet e = oneOf(ENTITIES)
    nondet a = oneOf(ATTRS)
    nondet v = oneOf(VALS)
    val k = (e, a)
    val pv = if (liveState.keys().contains(k)) liveState.get(k) else 0
    val nextTx = log.length() + 1
    val entry = { tx: nextTx, op: "assert", entity: e, attr: a, v: v, prevVal: pv }
    val nextLive = liveState.put(k, v)
    all {
      log.length() < MAX_TX,
      tombstoned.size() < 2,
      not(tombstoned.contains(e)),
      log' = log.append(entry),
      tombstoned' = tombstoned,
      liveState' = nextLive,
      keyframes' = keyframes,
      // If scrub cursor was tracking live tip, advance with tip; else stay pinned at historical cursor
      cursor' = if (cursor == log.length()) nextTx else cursor,
      scrubState' = if (cursor == log.length()) nextLive else scrubState,
      scrubbedBackOnce' = scrubbedBackOnce,
    }
  }

  // Ingest an OpKind.retract (reversible temporal deletion)
  action stepRetract = {
    nondet e = oneOf(ENTITIES)
    nondet a = oneOf(ATTRS)
    val k = (e, a)
    val pv = if (liveState.keys().contains(k)) liveState.get(k) else 0
    val nextTx = log.length() + 1
    val entry = { tx: nextTx, op: "retract", entity: e, attr: a, v: 0, prevVal: pv }
    val nextLive = mapRemove(liveState, k)
    all {
      log.length() < MAX_TX,
      tombstoned.size() < 2,
      not(tombstoned.contains(e)),
      liveState.keys().contains(k),
      log' = log.append(entry),
      tombstoned' = tombstoned,
      liveState' = nextLive,
      keyframes' = keyframes,
      cursor' = if (cursor == log.length()) nextTx else cursor,
      scrubState' = if (cursor == log.length()) nextLive else scrubState,
      scrubbedBackOnce' = scrubbedBackOnce,
    }
  }

  // Emit an OpKind.keyframe snapshot at current tip
  action stepKeyframe = {
    val nextTx = log.length() + 1
    val entry = { tx: nextTx, op: "keyframe", entity: 0, attr: 0, v: 0, prevVal: 0 }
    all {
      log.length() < MAX_TX,
      log' = log.append(entry),
      tombstoned' = tombstoned,
      liveState' = liveState,
      keyframes' = keyframes.put(nextTx, liveState),
      cursor' = if (cursor == log.length()) nextTx else cursor,
      scrubState' = scrubState,
      scrubbedBackOnce' = scrubbedBackOnce,
    }
  }

  // Emit an OpKind.tombstone (physical privacy redaction across live state, scrub state, & all keyframes)
  action stepTombstone = {
    nondet e = oneOf(ENTITIES)
    val nextTx = log.length() + 1
    val entry = { tx: nextTx, op: "tombstone", entity: e, attr: 0, v: 0, prevVal: 0 }
    val nextTombs = tombstoned.union(Set(e))
    val nextLive = scrubEntityFromMap(liveState, e)
    val nextKeyframes = keyframes.keys().mapBy(k => scrubEntityFromMap(keyframes.get(k), e))
    all {
      log.length() < MAX_TX,
      tombstoned.size() < 2,
      not(tombstoned.contains(e)),
      log' = log.append(entry),
      tombstoned' = nextTombs,
      liveState' = nextLive,
      keyframes' = nextKeyframes,
      cursor' = if (cursor == log.length()) nextTx else cursor,
      scrubState' = scrubEntityFromMap(scrubState, e),
      scrubbedBackOnce' = scrubbedBackOnce,
    }
  }

  // Time-travel scrub 1 step backward using DBSP inverse delta (no full replay!)
  action scrubBackOne = {
    val entry = log[cursor - 1]
    all {
      cursor > 0,
      log' = log,
      tombstoned' = tombstoned,
      liveState' = liveState,
      keyframes' = keyframes,
      cursor' = cursor - 1,
      scrubState' = applyInverse(scrubState, entry, tombstoned),
      scrubbedBackOnce' = true,
    }
  }

  // Time-travel scrub 1 step forward using forward DBSP delta
  action scrubForwardOne = {
    val entry = log[cursor]
    all {
      cursor < log.length(),
      log' = log,
      tombstoned' = tombstoned,
      liveState' = liveState,
      keyframes' = keyframes,
      cursor' = cursor + 1,
      scrubState' = applyForward(scrubState, entry, tombstoned),
      scrubbedBackOnce' = scrubbedBackOnce,
    }
  }

  // Random-access jump to any target timestamp using nearest keyframe <= target + forward deltas
  action scrubJumpKeyframe = {
    nondet target = oneOf(range(0, log.length() + 1).foldl(Set(), (s, i) => s.union(Set(i))))
    val kfIdx = bestKeyframeLe(keyframes, target)
    val kfState = keyframes.get(kfIdx)
    val rebuilt = replayFromKeyframe(kfState, log, kfIdx, target, tombstoned)
    all {
      log.length() > 0,
      log' = log,
      tombstoned' = tombstoned,
      liveState' = liveState,
      keyframes' = keyframes,
      cursor' = target,
      scrubState' = rebuilt,
      scrubbedBackOnce' = (scrubbedBackOnce or (target < cursor)),
    }
  }

  action step = any {
    stepAssert,
    stepRetract,
    stepKeyframe,
    stepTombstone,
    scrubBackOne,
    scrubForwardOne,
    scrubJumpKeyframe,
  }

  // ---------------------------------------------------------------------------
  // Formal Safety & Consistency Invariants
  // ---------------------------------------------------------------------------

  val invCursorBounds: bool =
    cursor >= 0 and cursor <= log.length()

  val invLiveMatchesOracle: bool =
    liveState == oracleAt(log, log.length(), tombstoned)

  val invScrubMatchesOracle: bool =
    scrubState == oracleAt(log, cursor, tombstoned)

  val invRoundTripEquivalence: bool =
    (cursor == log.length()) implies (scrubState == liveState)

  val invTombstoneNeverResurrects: bool =
    and {
      liveState.keys().forall(k => not(tombstoned.contains(k._1))),
      scrubState.keys().forall(k => not(tombstoned.contains(k._1))),
      keyframes.keys().forall(kf =>
        keyframes.get(kf).keys().forall(k => not(tombstoned.contains(k._1)))
      ),
    }

  val invKeyframeSound: bool =
    keyframes.keys().forall(kf =>
      kf <= log.length() and keyframes.get(kf) == oracleAt(log, kf, tombstoned)
    )

  val invAll: bool = and {
    invCursorBounds,
    invLiveMatchesOracle,
    invScrubMatchesOracle,
    invRoundTripEquivalence,
    invTombstoneNeverResurrects,
    invKeyframeSound,
  }
}
