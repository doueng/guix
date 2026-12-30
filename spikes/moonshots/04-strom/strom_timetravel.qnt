// STRÖM (Project 4) — Quint Formal Model of Bitemporal Keyframe, Retraction,
// Post-Tombstone Assert Filtering & Time-Travel Scrub Consistency.
//
// Models virke.facts OpKind semantics (aligned with format.zig:51-52 & rollup.zig:98):
//   - "assert"    : sets (entity, attr) -> val (+1 delta, -1 delta on previous val).
//                   Post-tombstone asserts are ALLOWED as inputs (modeling a producer
//                   that keeps emitting after `facts forget`), and the engine MUST drop them!
//   - "retract"   : retracts (entity, attr) (reversible by backward scrub for live entities).
//   - "keyframe"  : value-carrying state checkpoint (format.zig:51-52; treated like assert
//                   in rollup.zig:98) that ALSO records an engine snapshot for O(1) jump replay.
//   - "tombstone" : physical privacy erasure (`facts forget`) of an entity across ALL history
//                   including keyframes and scrub views (monotonic erasure; never resurrects!).
//
// Verification modes:
//   - `quint verify` (Apalache bounded symbolic SMT checking up to --max-steps=K)
//   - `quint run`    (randomized trace simulation — NOT exhaustive proof!)
//   - Coverage witness `invWitnessNeverReached` MUST be violated under `quint run` to prove
//     traces genuinely exercise tombstones + post-tombstone asserts + backward scrub.

module strom_timetravel_base {
  const ENTITIES: Set[int]
  const ATTRS: Set[int]
  const VALS: Set[int]
  const MAX_TX: int

  type Key = (int, int) // (entity, attr)

  type LogEntry = {
    tx: int,
    op: str,       // "assert" | "retract" | "keyframe" | "tombstone"
    entity: int,
    attr: int,
    v: int,        // new value (0 for retract/tombstone)
    prevVal: int   // value of (entity, attr) immediately before this tx (0 if absent)
  }

  var log: List[LogEntry]
  var tombstoned: Set[int]
  var liveState: Key -> int
  var keyframes: int -> (Key -> int)
  var cursor: int
  var scrubState: Key -> int
  var scrubbedBackOnce: bool
  var postTombstoneAsserts: int

  pure def mapRemove(m: Key -> int, k: Key): Key -> int =
    m.keys().exclude(Set(k)).mapBy(x => m.get(x))

  pure def scrubEntityFromMap(m: Key -> int, e: int): Key -> int =
    m.keys().filter(k => k._1 != e).mapBy(x => m.get(x))

  // Apply one log entry forward to a materialized state (given current tombstoned set).
  // Both "assert" and value-carrying "keyframe" write (entity, attr) -> v unless tombstoned.
  pure def applyForward(st: Key -> int, entry: LogEntry, tombs: Set[int]): Key -> int =
    if (entry.op == "tombstone")
      scrubEntityFromMap(st, entry.entity)
    else if (tombs.contains(entry.entity))
      scrubEntityFromMap(st, entry.entity)
    else if (entry.op == "assert" or entry.op == "keyframe")
      st.put((entry.entity, entry.attr), entry.v)
    else // "retract"
      mapRemove(st, (entry.entity, entry.attr))

  // Apply the exact inverse delta of one log entry when scrubbing backward
  // from tx = entry.tx to tx = entry.tx - 1.
  pure def applyInverse(st: Key -> int, entry: LogEntry, tombs: Set[int]): Key -> int =
    if (entry.op == "tombstone")
      st
    else if (tombs.contains(entry.entity))
      scrubEntityFromMap(st, entry.entity)
    else if (entry.prevVal == 0)
      mapRemove(st, (entry.entity, entry.attr))
    else
      st.put((entry.entity, entry.attr), entry.prevVal)

  // Constant-bound fold (Apalache-compatible): ground-truth bitemporal reference oracle
  // replaying prefix log[0..upto) from empty with monotonic tombstones enforced.
  pure def oracleAt(entries: List[LogEntry], upto: int, tombs: Set[int]): Key -> int =
    range(0, MAX_TX).foldl(Map(), (acc, i) =>
      if (i < upto and i < entries.length())
        applyForward(acc, entries[i], tombs)
      else
        acc
    )

  // Constant-bound replay from a keyframe index `kfIdx` up to `target` (kfIdx <= target)
  pure def replayFromKeyframe(
    kfState: Key -> int,
    entries: List[LogEntry],
    kfIdx: int,
    target: int,
    tombs: Set[int]
  ): Key -> int =
    range(0, MAX_TX).foldl(kfState, (acc, i) =>
      if (i >= kfIdx and i < target and i < entries.length())
        applyForward(acc, entries[i], tombs)
      else
        acc
    )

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
    postTombstoneAsserts' = 0,
  }

  // Ingest an OpKind.assert. Post-tombstone asserts ARE ALLOWED as producer inputs;
  // the engine must actively drop them while still logging the event for scrub replay.
  action stepAssert = {
    nondet e = oneOf(ENTITIES)
    nondet a = oneOf(ATTRS)
    nondet v = oneOf(VALS)
    val k = (e, a)
    val isTomb = tombstoned.contains(e)
    val pv = if (not(isTomb) and liveState.keys().contains(k)) liveState.get(k) else 0
    val nextTx = log.length() + 1
    val entry = { tx: nextTx, op: "assert", entity: e, attr: a, v: v, prevVal: pv }
    val nextLive = if (isTomb) liveState else liveState.put(k, v)
    all {
      log.length() < MAX_TX,
      log' = log.append(entry),
      tombstoned' = tombstoned,
      liveState' = nextLive,
      keyframes' = keyframes,
      cursor' = if (cursor == log.length()) nextTx else cursor,
      scrubState' = if (cursor == log.length()) nextLive else scrubState,
      scrubbedBackOnce' = scrubbedBackOnce,
      postTombstoneAsserts' = if (isTomb) postTombstoneAsserts + 1 else postTombstoneAsserts,
    }
  }

  // Ingest an OpKind.retract (reversible temporal deletion for live entities; no-op for tombstoned)
  action stepRetract = {
    nondet e = oneOf(ENTITIES)
    nondet a = oneOf(ATTRS)
    val k = (e, a)
    val isTomb = tombstoned.contains(e)
    val pv = if (not(isTomb) and liveState.keys().contains(k)) liveState.get(k) else 0
    val nextTx = log.length() + 1
    val entry = { tx: nextTx, op: "retract", entity: e, attr: a, v: 0, prevVal: pv }
    val nextLive = if (isTomb) liveState else mapRemove(liveState, k)
    all {
      log.length() < MAX_TX,
      log' = log.append(entry),
      tombstoned' = tombstoned,
      liveState' = nextLive,
      keyframes' = keyframes,
      cursor' = if (cursor == log.length()) nextTx else cursor,
      scrubState' = if (cursor == log.length()) nextLive else scrubState,
      scrubbedBackOnce' = scrubbedBackOnce,
      postTombstoneAsserts' = postTombstoneAsserts,
    }
  }

  // Emit a value-carrying OpKind.keyframe (matching format.zig:51-52 / rollup.zig:98)
  // AND capture an engine snapshot at nextTx.
  action stepKeyframe = {
    nondet e = oneOf(ENTITIES)
    nondet a = oneOf(ATTRS)
    nondet v = oneOf(VALS)
    val k = (e, a)
    val isTomb = tombstoned.contains(e)
    val pv = if (not(isTomb) and liveState.keys().contains(k)) liveState.get(k) else 0
    val nextTx = log.length() + 1
    val entry = { tx: nextTx, op: "keyframe", entity: e, attr: a, v: v, prevVal: pv }
    val nextLive = if (isTomb) liveState else liveState.put(k, v)
    all {
      log.length() < MAX_TX,
      log' = log.append(entry),
      tombstoned' = tombstoned,
      liveState' = nextLive,
      keyframes' = keyframes.put(nextTx, nextLive),
      cursor' = if (cursor == log.length()) nextTx else cursor,
      scrubState' = if (cursor == log.length()) nextLive else scrubState,
      scrubbedBackOnce' = scrubbedBackOnce,
      postTombstoneAsserts' = if (isTomb) postTombstoneAsserts + 1 else postTombstoneAsserts,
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
      postTombstoneAsserts' = postTombstoneAsserts,
    }
  }

  // Time-travel scrub 1 step backward using inverse delta (no full replay)
  action scrubBackOne = {
    all {
      cursor > 0,
      val entry = log[cursor - 1]
      all {
        log' = log,
        tombstoned' = tombstoned,
        liveState' = liveState,
        keyframes' = keyframes,
        cursor' = cursor - 1,
        scrubState' = applyInverse(scrubState, entry, tombstoned),
        scrubbedBackOnce' = true,
        postTombstoneAsserts' = postTombstoneAsserts,
      }
    }
  }

  // Time-travel scrub 1 step forward using forward delta
  action scrubForwardOne = {
    all {
      cursor < log.length(),
      val entry = log[cursor]
      all {
        log' = log,
        tombstoned' = tombstoned,
        liveState' = liveState,
        keyframes' = keyframes,
        cursor' = cursor + 1,
        scrubState' = applyForward(scrubState, entry, tombstoned),
        scrubbedBackOnce' = scrubbedBackOnce,
        postTombstoneAsserts' = postTombstoneAsserts,
      }
    }
  }

  // Random-access jump to any target timestamp using nearest keyframe <= target + forward deltas
  action scrubJumpKeyframe = {
    nondet target = oneOf(0.to(MAX_TX))
    val kfIdx = bestKeyframeLe(keyframes, target)
    val kfState = keyframes.get(kfIdx)
    val rebuilt = replayFromKeyframe(kfState, log, kfIdx, target, tombstoned)
    all {
      log.length() > 0,
      target <= log.length(),
      log' = log,
      tombstoned' = tombstoned,
      liveState' = liveState,
      keyframes' = keyframes,
      cursor' = target,
      scrubState' = rebuilt,
      scrubbedBackOnce' = (scrubbedBackOnce or (target < cursor)),
      postTombstoneAsserts' = postTombstoneAsserts,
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
  // Safety & Consistency Invariants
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

  // Coverage witness (negated reachability property): MUST be VIOLATED under `quint run`
  // to prove randomized simulation actually explores tombstones + post-tombstone asserts
  // + backward scrubbing with cursor < log.length().
  val invWitnessNeverReached: bool =
    not(scrubbedBackOnce and tombstoned.size() > 0 and cursor < log.length() and postTombstoneAsserts > 0)
}

// Simulation instance (5 entities x 2 attrs x 3 vals, MAX_TX = 16) for `quint run`
module strom_timetravel {
  import strom_timetravel_base(
    ENTITIES = Set(1, 2, 3, 4, 5),
    ATTRS = Set(10, 20),
    VALS = Set(100, 200, 300),
    MAX_TX = 16
  ).*
}

// Compact symbolic BMC instance (2 entities x 1 attr x 2 vals, MAX_TX = 4) for
// exhaustive Apalache SMT bounded model checking (`quint verify --main=strom_timetravel_bmc`).
// Exact same transitions & invariants as `strom_timetravel`, sized so SMT explores
// all assert / retract / value-carrying keyframe / tombstone / post-tombstone assert /
// backward-scrub / keyframe-jump interleavings up to depth 4 (all 7 transitions active).
module strom_timetravel_bmc {
  import strom_timetravel_base(
    ENTITIES = Set(1, 2),
    ATTRS = Set(10),
    VALS = Set(100, 200),
    MAX_TX = 4
  ).*
}
