// KÖL (Keel) Formal Verification Model:
// EL2 Stage-2 16 KB CoW Multiverse Fork / Commit / Abort / Ring-1 Panic-Rewind Protocol
//
// Checked with Quint:
//   quint test --max-samples=1 --seed=0x2026 kol_multiverse.qnt
//   quint run --max-steps=50 --max-samples=2000 --invariant=invAllSafety kol_multiverse.qnt
//   quint verify --max-steps=<k> --invariant=invAllSafety kol_multiverse.qnt (Apalache bounded SMT)
//
// Models:
//  - Physical 16 KB frame pool with strict reference counting (no leaks, no double-free)
//  - ARMv8 Stage-2 S2AP permission bits (writable=true iff exclusive owner, refCount == 1)
//  - Multiverse fork (demotes parent + child to S2AP RO, bumps refCounts)
//  - Stage-2 CoW write fault (in-place upgrade if refCount==1, else allocate+copy+remap)
//  - Speculative timeline abort & atomic commit to activeRoot
//  - Ring-1 bounded circular crash-proof Time-Machine snapshot ring + atomic Panic-Rewind

module kol_multiverse {

  // Small finite model bounds for bounded SMT checking and randomized simulation
  // (NOT an unbounded proof of real 64 GiB / L2+L3 / DMA / concurrent hardware!)
  pure val NUM_IPA: int = 4          // Guest IPA pages per timeline (0..3)
  pure val MAX_PHYS: int = 16        // Total physical 16 KB frames (0..15)
  pure val MAX_TIMELINES: int = 6    // Bound on concurrently active timelines
  pure val RING_CAP: int = 3         // Ring-1 Time-Machine circular snapshot capacity

  pure val IPAS: Set[int] = 0.to(NUM_IPA - 1)
  pure val PHYS_ALL: Set[int] = 0.to(MAX_PHYS - 1)

  type PageEntry = { phys: int, writable: bool }

  type Timeline = {
    id: int,
    parent: int,              // -1 for initial root
    status: str,              // "ACTIVE" | "ABORTED" | "COMMITTED" | "PANICKED"
    pt: int -> PageEntry,     // Stage-2 page table: IPA -> {phys, writable}
    dirty: Set[int],          // IPAs written since fork
  }

  type RingSnap = {
    epoch: int,
    pt: int -> int,           // Immutable snapshot: IPA -> phys
    expectedData: int -> int, // Ghost state: exact content at snapshot time for immutability proof
  }

  // ---- State Variables ----
  var physData: int -> int          // Physical frame contents (abstract value)
  var refCount: int -> int          // Reference count per physical frame
  var freePool: Set[int]            // Unallocated physical frames
  var timelines: int -> Timeline    // All created timelines by ID
  var nextTid: int                  // Monotonic timeline ID generator
  var activeRoot: int               // Currently live OS timeline ID
  var ringSnaps: List[RingSnap]     // Ring-1 circular snapshot buffer (oldest at head)
  var nextEpoch: int                // Monotonic snapshot epoch
  var nextVal: int                  // Monotonic guest write payload value
  var stats: {
    forks: int,
    cowCopies: int,
    cowUpgrades: int,
    commits: int,
    aborts: int,
    snaps: int,
    rewinds: int,
  }

  // ---- Pure Helpers ----

  // Demote every Stage-2 entry in a page table to read-only (S2AP = RO)
  pure def demotePt(pt: int -> PageEntry): int -> PageEntry =
    IPAS.mapBy(ipa => { phys: pt.get(ipa).phys, writable: false })

  // Extract raw IPA -> phys mapping from a Stage-2 page table
  pure def ptPhysMap(pt: int -> PageEntry): int -> int =
    IPAS.mapBy(ipa => pt.get(ipa).phys)

  // Increment refCount for each IPA entry in a phys mapping (handles multi-IPA aliasing cleanly)
  pure def addRefs(rc: int -> int, pmap: int -> int): int -> int =
    PHYS_ALL.mapBy(p => rc.get(p) + IPAS.filter(i => pmap.get(i) == p).size())

  // Decrement refCount for each IPA entry in a phys mapping
  pure def subRefs(rc: int -> int, pmap: int -> int): int -> int =
    PHYS_ALL.mapBy(p => rc.get(p) - IPAS.filter(i => pmap.get(i) == p).size())

  // Recompute exact free pool from a refCount map
  pure def freeFromRc(rc: int -> int): Set[int] =
    PHYS_ALL.filter(p => rc.get(p) == 0)

  // Active timeline IDs
  def activeIds: Set[int] =
    timelines.keys().filter(tid => timelines.get(tid).status == "ACTIVE")

  // Compute exact ground-truth reference count across ALL active timelines + ALL Ring-1 snapshots
  def trueRefCount(p: int): int = {
    val fromTimelines = activeIds.fold(0, (acc, tid) =>
      acc + IPAS.filter(i => timelines.get(tid).pt.get(i).phys == p).size()
    )
    val fromRing = ringSnaps.foldl(0, (acc, sn) =>
      acc + IPAS.filter(i => sn.pt.get(i) == p).size()
    )
    fromTimelines + fromRing
  }

  // ---- Initial State ----
  // Root timeline 0 owns physical frames 0..(NUM_IPA-1) exclusively (writable=true),
  // and Ring-1 takes an initial boot checkpoint (epoch 0) before OS execution starts,
  // so root starts CoW-shared with Ring-1 snapshot 0 (writable=false, refCount=2).
  action init = {
    val initPt = IPAS.mapBy(i => { phys: i, writable: false })
    val initPhysMap = IPAS.mapBy(i => i)
    val initData = PHYS_ALL.mapBy(p => if (p < NUM_IPA) (p + 1) * 10 else 0)
    val initSnap: RingSnap = {
      epoch: 0,
      pt: initPhysMap,
      expectedData: IPAS.mapBy(i => initData.get(i)),
    }
    val initRc = PHYS_ALL.mapBy(p => if (p < NUM_IPA) 2 else 0)
    all {
      physData' = initData,
      refCount' = initRc,
      freePool' = freeFromRc(initRc),
      timelines' = Map(0 -> {
        id: 0,
        parent: -1,
        status: "ACTIVE",
        pt: initPt,
        dirty: Set(),
      }),
      nextTid' = 1,
      activeRoot' = 0,
      ringSnaps' = [initSnap],
      nextEpoch' = 1,
      nextVal' = 100,
      stats' = {
        forks: 0, cowCopies: 0, cowUpgrades: 0,
        commits: 0, aborts: 0, snaps: 1, rewinds: 0,
      },
    }
  }

  // ---- Action 1: Multiverse Fork (Stage-2 CoW clone of an active timeline) ----
  action forkTimeline(parentId: int): bool = all {
    parentId.in(activeIds),
    activeIds.size() < MAX_TIMELINES,
    val parentTl = timelines.get(parentId)
    val roPt = demotePt(parentTl.pt)
    val pmap = ptPhysMap(parentTl.pt)
    val newRc = addRefs(refCount, pmap)
    val childTl: Timeline = {
      id: nextTid,
      parent: parentId,
      status: "ACTIVE",
      pt: roPt,
      dirty: Set(),
    }
    all {
      // Demote parent to S2AP RO and install child sharing the exact same frames
      timelines' = timelines
        .set(parentId, { ...parentTl, pt: roPt })
        .put(nextTid, childTl),
      refCount' = newRc,
      freePool' = freeFromRc(newRc),
      nextTid' = nextTid + 1,
      physData' = physData,
      activeRoot' = activeRoot,
      ringSnaps' = ringSnaps,
      nextEpoch' = nextEpoch,
      nextVal' = nextVal,
      stats' = { ...stats, forks: stats.forks + 1 },
    }
  }

  // ---- Action 2: Guest Memory Write (Fast-path RW or EL2 Stage-2 CoW Trap) ----
  action guestWrite(tid: int, ipa: int): bool = all {
    tid.in(activeIds),
    ipa.in(IPAS),
    val tl = timelines.get(tid)
    val entry = tl.pt.get(ipa)
    val oldPhys = entry.phys
    val writeVal = nextVal
    if (entry.writable) {
      // Fast path: exclusive Stage-2 RW mapping (no EL2 trap!)
      all {
        physData' = physData.set(oldPhys, writeVal),
        timelines' = timelines.set(tid, { ...tl, dirty: tl.dirty.union(Set(ipa)) }),
        refCount' = refCount,
        freePool' = freePool,
        nextTid' = nextTid,
        activeRoot' = activeRoot,
        ringSnaps' = ringSnaps,
        nextEpoch' = nextEpoch,
        nextVal' = nextVal + 1,
        stats' = stats,
      }
    } else if (refCount.get(oldPhys) == 1) {
      // EL2 Stage-2 CoW Trap — Fast Upgrade: last surviving owner, promote to RW in-place!
      val newPt = tl.pt.set(ipa, { phys: oldPhys, writable: true })
      all {
        physData' = physData.set(oldPhys, writeVal),
        timelines' = timelines.set(tid, { ...tl, pt: newPt, dirty: tl.dirty.union(Set(ipa)) }),
        refCount' = refCount,
        freePool' = freePool,
        nextTid' = nextTid,
        activeRoot' = activeRoot,
        ringSnaps' = ringSnaps,
        nextEpoch' = nextEpoch,
        nextVal' = nextVal + 1,
        stats' = { ...stats, cowUpgrades: stats.cowUpgrades + 1 },
      }
    } else {
      // EL2 Stage-2 CoW Trap — Allocate fresh 16 KB frame, copy, write, remap RW
      all {
        freePool.size() > 0,
        nondet newPhys = freePool.oneOf()
        val newRc = refCount.set(oldPhys, refCount.get(oldPhys) - 1).set(newPhys, 1)
        val newPt = tl.pt.set(ipa, { phys: newPhys, writable: true })
        all {
          physData' = physData.set(newPhys, writeVal),
          refCount' = newRc,
          freePool' = freeFromRc(newRc),
          timelines' = timelines.set(tid, { ...tl, pt: newPt, dirty: tl.dirty.union(Set(ipa)) }),
          nextTid' = nextTid,
          activeRoot' = activeRoot,
          ringSnaps' = ringSnaps,
          nextEpoch' = nextEpoch,
          nextVal' = nextVal + 1,
          stats' = { ...stats, cowCopies: stats.cowCopies + 1 },
        }
      }
    }
  }

  // ---- Action 3: Abort Speculative Child Timeline ----
  action abortTimeline(tid: int): bool = all {
    tid.in(activeIds),
    tid != activeRoot,
    val tl = timelines.get(tid)
    val newRc = subRefs(refCount, ptPhysMap(tl.pt))
    all {
      timelines' = timelines.set(tid, { ...tl, status: "ABORTED" }),
      refCount' = newRc,
      freePool' = freeFromRc(newRc),
      physData' = physData,
      nextTid' = nextTid,
      activeRoot' = activeRoot,
      ringSnaps' = ringSnaps,
      nextEpoch' = nextEpoch,
      nextVal' = nextVal,
      stats' = { ...stats, aborts: stats.aborts + 1 },
    }
  }

  // ---- Action 4: Atomic Commit of Speculative Child -> New activeRoot ----
  // Replaces activeRoot with a verified child timeline (e.g., agent sandbox passed tests),
  // retiring the previous activeRoot and freeing any unshared pages atomically.
  action commitTimeline(childId: int): bool = all {
    childId.in(activeIds),
    childId != activeRoot,
    val oldRoot = timelines.get(activeRoot)
    val newRc = subRefs(refCount, ptPhysMap(oldRoot.pt))
    all {
      timelines' = timelines.set(activeRoot, { ...oldRoot, status: "COMMITTED" }),
      activeRoot' = childId,
      refCount' = newRc,
      freePool' = freeFromRc(newRc),
      physData' = physData,
      nextTid' = nextTid,
      ringSnaps' = ringSnaps,
      nextEpoch' = nextEpoch,
      nextVal' = nextVal,
      stats' = { ...stats, commits: stats.commits + 1 },
    }
  }

  // ---- Action 5: Ring-1 Periodic Time-Machine Snapshot (Bounded Circular Ring) ----
  action takeRingSnapshot: bool = {
    val rootTl = timelines.get(activeRoot)
    val roPt = demotePt(rootTl.pt)
    val pmap = ptPhysMap(rootTl.pt)
    val newSnap: RingSnap = {
      epoch: nextEpoch,
      pt: pmap,
      expectedData: IPAS.mapBy(i => physData.get(pmap.get(i))),
    }
    val rcWithNew = addRefs(refCount, pmap)
    if (ringSnaps.length() >= RING_CAP) {
      val evicted = ringSnaps[0]
      val rcFinal = subRefs(rcWithNew, evicted.pt)
      all {
        timelines' = timelines.set(activeRoot, { ...rootTl, pt: roPt }),
        ringSnaps' = ringSnaps.slice(1, ringSnaps.length()).append(newSnap),
        refCount' = rcFinal,
        freePool' = freeFromRc(rcFinal),
        physData' = physData,
        nextTid' = nextTid,
        activeRoot' = activeRoot,
        nextEpoch' = nextEpoch + 1,
        nextVal' = nextVal,
        stats' = { ...stats, snaps: stats.snaps + 1 },
      }
    } else {
      all {
        timelines' = timelines.set(activeRoot, { ...rootTl, pt: roPt }),
        ringSnaps' = ringSnaps.append(newSnap),
        refCount' = rcWithNew,
        freePool' = freeFromRc(rcWithNew),
        physData' = physData,
        nextTid' = nextTid,
        activeRoot' = activeRoot,
        nextEpoch' = nextEpoch + 1,
        nextVal' = nextVal,
        stats' = { ...stats, snaps: stats.snaps + 1 },
      }
    }
  }

  // ---- Action 6: Ring-1 Crash-Proof Panic-Rewind ----
  // Triggered on EL1 kernel panic / j313-sched BPF fault / Btrfs corruption!
  // Discards the panicked activeRoot frames (releasing their refcounts here;
  // forensic quarantine in a real system would keep them pinned until freed)
  // and atomically spawns a fresh activeRoot from the newest immutable Ring-1 snapshot.
  action panicAndRewind: bool = all {
    ringSnaps.length() > 0,
    val oldRoot = timelines.get(activeRoot)
    val latest = ringSnaps[ringSnaps.length() - 1]
    val restoredPt = IPAS.mapBy(i => { phys: latest.pt.get(i), writable: false })
    val restoredTl: Timeline = {
      id: nextTid,
      parent: -1,
      status: "ACTIVE",
      pt: restoredPt,
      dirty: Set(),
    }
    // Release old panicked root's refs and add refs for the restored root
    val rcAfterDrop = subRefs(refCount, ptPhysMap(oldRoot.pt))
    val rcFinal = addRefs(rcAfterDrop, latest.pt)
    all {
      timelines' = timelines
        .set(activeRoot, { ...oldRoot, status: "PANICKED" })
        .put(nextTid, restoredTl),
      activeRoot' = nextTid,
      nextTid' = nextTid + 1,
      refCount' = rcFinal,
      freePool' = freeFromRc(rcFinal),
      physData' = physData,
      ringSnaps' = ringSnaps,
      nextEpoch' = nextEpoch,
      nextVal' = nextVal,
      stats' = { ...stats, rewinds: stats.rewinds + 1 },
    }
  }

  // ---- Nondeterministic Step Relation ----
  action step = any {
    nondet tid = activeIds.oneOf()
    forkTimeline(tid),
    nondet tid = activeIds.oneOf()
    nondet ipa = IPAS.oneOf()
    guestWrite(tid, ipa),
    nondet tid = activeIds.oneOf()
    abortTimeline(tid),
    nondet tid = activeIds.oneOf()
    commitTimeline(tid),
    takeRingSnapshot,
    panicAndRewind,
  }

  // ==================== SAFETY INVARIANTS ====================

  // 1. Exact reference-count conservation: zero leaks, zero use-after-free, zero double-free
  val invRefCountExact: bool =
    PHYS_ALL.forall(p => refCount.get(p) == trueRefCount(p) and refCount.get(p) >= 0)

  // 2. Free pool exactness: frame is free iff refCount == 0
  val invFreePoolExact: bool =
    PHYS_ALL.forall(p => p.in(freePool) == (refCount.get(p) == 0))

  // 3. Strict physical frame conservation
  val invFrameConservation: bool =
    freePool.size() + PHYS_ALL.filter(p => refCount.get(p) > 0).size() == MAX_PHYS

  // 4. Stage-2 CoW Exclusive-Write Invariant (ZERO cross-timeline dirty leakage!)
  //    If ANY active timeline has S2AP writable=true on phys frame p, then refCount[p] MUST be 1.
  val invWritableExclusive: bool =
    activeIds.forall(tid =>
      IPAS.forall(ipa => {
        val e = timelines.get(tid).pt.get(ipa)
        e.writable implies (refCount.get(e.phys) == 1)
      })
    )

  // 5. Ring-1 Time-Machine Snapshot Immutability:
  //    Every pinned snapshot retains its exact byte-for-byte memory content forever.
  val invSnapshotImmutability: bool =
    ringSnaps.indices().forall(idx => {
      val sn = ringSnaps[idx]
      IPAS.forall(ipa => physData.get(sn.pt.get(ipa)) == sn.expectedData.get(ipa))
    })

  // 6. Live Root Integrity & Bounded Ring
  val invRootAndRing: bool = all {
    activeRoot.in(activeIds),
    ringSnaps.length() >= 1,
    ringSnaps.length() <= RING_CAP,
  }

  // Combined master safety invariant
  val invAllSafety: bool = all {
    invRefCountExact,
    invFreePoolExact,
    invFrameConservation,
    invWritableExclusive,
    invSnapshotImmutability,
    invRootAndRing,
  }

  // Reachability ("sometimes") witness: proves non-vacuous coverage of every protocol path
  // (fork, CoW copy, CoW in-place upgrade, abort, atomic commit, Ring-1 snapshot eviction, panic-rewind)
  val reachedFullProtocol: bool = all {
    stats.forks >= 2,
    stats.cowCopies >= 2,
    stats.cowUpgrades >= 1,
    stats.aborts >= 1,
    stats.commits >= 1,
    stats.snaps > RING_CAP,
    stats.rewinds >= 1,
  }

  // Deterministic scenario test confirming reachability of ALL protocol paths
  // (including in-place refcount==1 CoW upgrade!) + safety invariants together.
  run fullProtocolScenarioTest = {
    init
      .then(forkTimeline(0))                  // tid 1 forked from root 0 (all RO, rc=3)
      .then(guestWrite(1, 0))                 // CoW copy on child tid 1 (ipa 0 -> fresh frame p1, rc=1, writable=true)
      .then(guestWrite(0, 1))                 // CoW copy on root 0 (ipa 1 -> fresh frame p2, rc=1, writable=true)
      .then(takeRingSnapshot)                 // Ring-1 epoch 1
      .then(takeRingSnapshot)                 // Ring-1 epoch 2
      .then(takeRingSnapshot)                 // Ring-1 epoch 3 (evicts epoch 0!)
      .then(forkTimeline(1))                  // tid 2 forked from tid 1 (demotes tid 1 ipa 0 to RO, rc[p1]=2!)
      .then(abortTimeline(2))                 // abort tid 2 (drops rc[p1] back to 1 while tid 1 ipa 0 stays RO!)
      .then(guestWrite(1, 0))                 // IN-PLACE CoW UPGRADE on tid 1 ipa 0 (rc==1, writable=false -> true; cowUpgrades=1!)
      .then(commitTimeline(1))                // atomic commit: tid 1 becomes activeRoot
      .then(panicAndRewind)                   // EL1 panic -> Ring-1 rewind to epoch 3!
      .then(all {
        assert(invAllSafety),
        assert(reachedFullProtocol),
        assert(stats.cowUpgrades >= 1),
        assert(stats.forks >= 2),
        assert(stats.cowCopies >= 2),
        assert(stats.aborts >= 1),
        assert(stats.commits >= 1),
        assert(stats.snaps > RING_CAP),
        assert(stats.rewinds >= 1),
        physData' = physData,
        refCount' = refCount,
        freePool' = freePool,
        timelines' = timelines,
        nextTid' = nextTid,
        activeRoot' = activeRoot,
        ringSnaps' = ringSnaps,
        nextEpoch' = nextEpoch,
        nextVal' = nextVal,
        stats' = stats,
      })
  }
}
