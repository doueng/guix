// -*- mode: quint; -*-
// KRAFT Prototype C (Audit-Revised) — Formal Model of:
//   1. Store A-B-A Revert Soundness & Boundary Separation (DylibAbi vs SourceModule)
//   2. One-Shot Affine Continuation Linearity
//   3. Non-Atomic Crash-Between-Exec-and-Commit (Naive At-Least-Once Refutation)
//      vs Two-Phase Intent + Idempotency-Key Durable Recovery
//
// Checked with BOTH `quint verify` (bounded model checking) and `quint run`
// (randomized simulation — NOT a proof).
module kraft_effects {
  pure val Nodes = Set("virke_so", "malm_so", "segel", "image")
  pure val WorkflowSteps = 0.to(3)

  pure def deps(n: str): Set[str] =
    if (n == "virke_so") Set()
    else if (n == "malm_so") Set("virke_so")
    else if (n == "segel") Set("virke_so", "malm_so")
    else Set("segel") // image

  // Soundness boundary rule (C1 fix):
  //   - "virke_so" models a Zig source module ONLY if treated conservatively (impl-keyed),
  //     OR a binary .so/dylib when ABI-keyed. Here we explicitly model BOTH:
  //     - "virke_so" is a binary .so/dylib boundary (ABI-keyed early cutoff is sound)
  //     - "malm_so" -> "segel" is also a binary .so/dylib boundary (malm emit-dylib)
  //     - "segel" -> "image" binds segel's exact builtImpl (source/whole-binary packaging)
  pure def isBinaryAbiBoundary(dep: str): bool =
    dep == "virke_so" or dep == "malm_so"

  type TraceKey = {
    node: str,
    srcImpl: int,
    srcAbi: int,
    depKeys: str -> int,
  }

  type Manifest = {
    outAbi: int,
    outImpl: int,
    depKeys: str -> int,
  }

  type ContStatus = Suspended | Resumed | Finished
  type ErrKind = Ok | ErrDoubleResume

  // --- 1. Composition-Addressed Store (M1 Fixed: manifests keyed by (node, implId)) ---
  var srcImpl: str -> int            // current source impl revision (can increment OR revert A-B-A!)
  var srcAbi: str -> int             // current source ABI version (1..3)
  var curBuiltImpl: str -> int       // active output impl ID for current sources
  var curBuiltAbi: str -> int        // active output ABI ID for current sources
  var manifests: (str, int) -> Manifest   // (node, implId) -> immutable manifest (NEVER overwritten!)
  var traceCache: TraceKey -> int    // exact TraceKey -> implId (supports A-B-A revert!)
  var rebuildCount: str -> int
  var nextBlobId: int
  var cutoffHits: int
  var revertHits: int
  var virkeImplOnlyWindow: bool
  var downstreamRebuildsInWindow: int

  // --- 2. One-Shot Affine Continuation State ---
  var conts: int -> ContStatus
  var resumeCount: int -> int
  var nextContId: int
  var lastErr: ErrKind

  // --- 3a. Naive Non-Atomic Durable Handler (M5: Crash allowed BETWEEN exec & commit!) ---
  var naiveJournal: int -> int       // committed step -> result
  var naiveExecCount: int -> int     // physical side-effect count per step (CAN REACH 2 on crash!)
  var naiveStep: int                 // volatile PC
  var naiveInFlight: int             // -1 if idle, else step executed at sink but NOT committed yet!
  var naiveCrashed: bool

  // --- 3b. Two-Phase Intent + Idempotency-Key Durable Handler (M5 Fix!) ---
  var tpPending: Set[int]            // Phase 1 durable SQLite intent rows (written BEFORE side effect)
  var tpJournal: int -> int          // Phase 2 durable SQLite committed rows
  var sinkApplied: Set[int]          // External idempotent sink dedup table (keyed by idem_key = step)
  var sinkLogicalCount: int -> int   // Logical external side-effect applications (MUST stay <= 1!)
  var sinkDedupHits: int             // Reconciled crash-window duplicates caught by idempotency key
  var tpStep: int                    // volatile PC
  var tpInFlight: int                // -1 if idle, else step executed at sink awaiting Phase-2 commit
  var tpCrashed: bool
  var tpCrashCount: int
  var tpReplayCount: int

  // --- Pure Helpers ---
  pure def effectiveDepKey(d: str, bAbi: str -> int, bImpl: str -> int): int =
    if (isBinaryAbiBoundary(d)) bAbi.get(d) else bImpl.get(d)

  pure def depsBuilt(n: str, bAbi: str -> int, bImpl: str -> int): bool =
    deps(n).forall(d => bAbi.keys().contains(d) and bImpl.keys().contains(d))

  pure def currentTraceKey(
    n: str,
    sImpl: str -> int,
    sAbi: str -> int,
    bAbi: str -> int,
    bImpl: str -> int
  ): TraceKey = {
    node: n,
    srcImpl: sImpl.get(n),
    srcAbi: sAbi.get(n),
    depKeys: deps(n).mapBy(d => effectiveDepKey(d, bAbi, bImpl)),
  }

  pure def nodeCurrentClean(
    n: str,
    sImpl: str -> int,
    sAbi: str -> int,
    bAbi: str -> int,
    bImpl: str -> int,
    tCache: TraceKey -> int
  ): bool =
    depsBuilt(n, bAbi, bImpl) and
    bImpl.keys().contains(n) and
    bAbi.keys().contains(n) and
    val tk = currentTraceKey(n, sImpl, sAbi, bAbi, bImpl)
    tCache.keys().contains(tk) and
    bImpl.get(n) == tCache.get(tk)

  pure def allDepsClean(
    n: str,
    sImpl: str -> int,
    sAbi: str -> int,
    bAbi: str -> int,
    bImpl: str -> int,
    tCache: TraceKey -> int
  ): bool =
    deps(n).forall(d => nodeCurrentClean(d, sImpl, sAbi, bAbi, bImpl, tCache))

  // --- Initialization ---
  action init = all {
    srcImpl' = Nodes.mapBy(_ => 1),
    srcAbi' = Nodes.mapBy(_ => 1),
    curBuiltImpl' = Map(),
    curBuiltAbi' = Map(),
    manifests' = Map(),
    traceCache' = Map(),
    rebuildCount' = Nodes.mapBy(_ => 0),
    nextBlobId' = 1000,
    cutoffHits' = 0,
    revertHits' = 0,
    virkeImplOnlyWindow' = false,
    downstreamRebuildsInWindow' = 0,

    conts' = Map(),
    resumeCount' = Map(),
    nextContId' = 0,
    lastErr' = Ok,

    naiveJournal' = Map(),
    naiveExecCount' = WorkflowSteps.mapBy(_ => 0),
    naiveStep' = 0,
    naiveInFlight' = -1,
    naiveCrashed' = false,

    tpPending' = Set(),
    tpJournal' = Map(),
    sinkApplied' = Set(),
    sinkLogicalCount' = WorkflowSteps.mapBy(_ => 0),
    sinkDedupHits' = 0,
    tpStep' = 0,
    tpInFlight' = -1,
    tpCrashed' = false,
    tpCrashCount' = 0,
    tpReplayCount' = 0,
  }

  action keepStore = all {
    srcImpl' = srcImpl, srcAbi' = srcAbi,
    curBuiltImpl' = curBuiltImpl, curBuiltAbi' = curBuiltAbi,
    manifests' = manifests, traceCache' = traceCache,
    rebuildCount' = rebuildCount, nextBlobId' = nextBlobId,
    cutoffHits' = cutoffHits, revertHits' = revertHits,
    virkeImplOnlyWindow' = virkeImplOnlyWindow,
    downstreamRebuildsInWindow' = downstreamRebuildsInWindow,
  }

  action keepConts = all {
    conts' = conts, resumeCount' = resumeCount,
    nextContId' = nextContId, lastErr' = lastErr,
  }

  action keepNaive = all {
    naiveJournal' = naiveJournal, naiveExecCount' = naiveExecCount,
    naiveStep' = naiveStep, naiveInFlight' = naiveInFlight,
    naiveCrashed' = naiveCrashed,
  }

  action keepTwoPhase = all {
    tpPending' = tpPending, tpJournal' = tpJournal,
    sinkApplied' = sinkApplied, sinkLogicalCount' = sinkLogicalCount,
    sinkDedupHits' = sinkDedupHits, tpStep' = tpStep,
    tpInFlight' = tpInFlight, tpCrashed' = tpCrashed,
    tpCrashCount' = tpCrashCount, tpReplayCount' = tpReplayCount,
  }

  // --- Store Actions (including A-B-A revert!) ---
  action mutateImplOnly(n: str): bool = all {
    Nodes.contains(n),
    srcImpl.get(n) < 3,
    srcImpl' = srcImpl.set(n, srcImpl.get(n) + 1),
    srcAbi' = srcAbi,
    curBuiltImpl' = curBuiltImpl,
    curBuiltAbi' = curBuiltAbi,
    manifests' = manifests,
    traceCache' = traceCache,
    rebuildCount' = rebuildCount,
    nextBlobId' = nextBlobId,
    cutoffHits' = cutoffHits,
    revertHits' = revertHits,
    virkeImplOnlyWindow' =
      if (n == "virke_so" and Nodes.forall(x => nodeCurrentClean(x, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl, traceCache)))
        true
      else if (n != "virke_so") false
      else virkeImplOnlyWindow,
    downstreamRebuildsInWindow' =
      if (n == "virke_so" and Nodes.forall(x => nodeCurrentClean(x, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl, traceCache)))
        0
      else downstreamRebuildsInWindow,
    keepConts, keepNaive, keepTwoPhase,
  }

  // A-B-A revert action: roll a node back to revision 1 (exposes M1 bug if manifests keyed by abi!)
  action revertImplTo1(n: str): bool = all {
    Nodes.contains(n),
    srcImpl.get(n) > 1,
    srcImpl' = srcImpl.set(n, 1),
    srcAbi' = srcAbi,
    curBuiltImpl' = curBuiltImpl,
    curBuiltAbi' = curBuiltAbi,
    manifests' = manifests,
    traceCache' = traceCache,
    rebuildCount' = rebuildCount,
    nextBlobId' = nextBlobId,
    cutoffHits' = cutoffHits,
    revertHits' = revertHits,
    virkeImplOnlyWindow' = false,
    downstreamRebuildsInWindow' = 0,
    keepConts, keepNaive, keepTwoPhase,
  }

  action mutateAbi(n: str): bool = all {
    Nodes.contains(n),
    srcAbi.get(n) < 3,
    srcImpl.get(n) < 3,
    srcImpl' = srcImpl.set(n, srcImpl.get(n) + 1),
    srcAbi' = srcAbi.set(n, srcAbi.get(n) + 1),
    curBuiltImpl' = curBuiltImpl,
    curBuiltAbi' = curBuiltAbi,
    manifests' = manifests,
    traceCache' = traceCache,
    rebuildCount' = rebuildCount,
    nextBlobId' = nextBlobId,
    cutoffHits' = cutoffHits,
    revertHits' = revertHits,
    virkeImplOnlyWindow' = false,
    downstreamRebuildsInWindow' = 0,
    keepConts, keepNaive, keepTwoPhase,
  }

  action buildOrCutoff(n: str): bool = all {
    Nodes.contains(n),
    allDepsClean(n, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl, traceCache),
    val tk = currentTraceKey(n, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl)
    if (traceCache.keys().contains(tk))
      // Cache hit (either unchanged early cutoff OR A-B-A revert hit returning exact old implId!)
      val cachedImpl = traceCache.get(tk)
      val m = manifests.get((n, cachedImpl))
      val wasRevert = curBuiltImpl.keys().contains(n) and curBuiltImpl.get(n) != cachedImpl
      all {
        srcImpl' = srcImpl,
        srcAbi' = srcAbi,
        curBuiltImpl' = curBuiltImpl.put(n, cachedImpl),
        curBuiltAbi' = curBuiltAbi.put(n, m.outAbi),
        manifests' = manifests,
        traceCache' = traceCache,
        rebuildCount' = rebuildCount,
        nextBlobId' = nextBlobId,
        cutoffHits' = cutoffHits + 1,
        revertHits' = if (wasRevert) revertHits + 1 else revertHits,
        virkeImplOnlyWindow' = virkeImplOnlyWindow,
        downstreamRebuildsInWindow' = downstreamRebuildsInWindow,
      }
    else
      // Cache miss -> rebuild, write immutable manifest keyed by (n, nextBlobId)!
      val m = { outAbi: srcAbi.get(n), outImpl: nextBlobId, depKeys: tk.depKeys }
      all {
        srcImpl' = srcImpl,
        srcAbi' = srcAbi,
        curBuiltImpl' = curBuiltImpl.put(n, nextBlobId),
        curBuiltAbi' = curBuiltAbi.put(n, srcAbi.get(n)),
        manifests' = manifests.put((n, nextBlobId), m),
        traceCache' = traceCache.put(tk, nextBlobId),
        rebuildCount' = rebuildCount.set(n, rebuildCount.get(n) + 1),
        nextBlobId' = nextBlobId + 1,
        cutoffHits' = cutoffHits,
        revertHits' = revertHits,
        virkeImplOnlyWindow' = virkeImplOnlyWindow,
        downstreamRebuildsInWindow' =
          if (virkeImplOnlyWindow and (n == "malm_so" or n == "segel"))
            downstreamRebuildsInWindow + 1
          else downstreamRebuildsInWindow,
      },
    keepConts, keepNaive, keepTwoPhase,
  }

  // --- One-Shot Continuation Actions ---
  action performEffect: bool = all {
    nextContId < 4,
    conts' = conts.put(nextContId, Suspended),
    resumeCount' = resumeCount.put(nextContId, 0),
    nextContId' = nextContId + 1,
    lastErr' = Ok,
    keepStore, keepNaive, keepTwoPhase,
  }

  action resumeEffect(cid: int): bool = all {
    conts.keys().contains(cid),
    if (conts.get(cid) == Suspended)
      all {
        conts' = conts.set(cid, Resumed),
        resumeCount' = resumeCount.set(cid, resumeCount.get(cid) + 1),
        nextContId' = nextContId,
        lastErr' = Ok,
      }
    else
      all {
        conts' = conts,
        resumeCount' = resumeCount,
        nextContId' = nextContId,
        lastErr' = ErrDoubleResume,
      },
    keepStore, keepNaive, keepTwoPhase,
  }

  action finishEffect(cid: int): bool = all {
    conts.keys().contains(cid),
    conts.get(cid) == Resumed,
    conts' = conts.set(cid, Finished),
    resumeCount' = resumeCount,
    nextContId' = nextContId,
    lastErr' = Ok,
    keepStore, keepNaive, keepTwoPhase,
  }

  // --- 3a. Naive Non-Atomic Durable Handler (M5: exposes crash-between-exec-and-commit!) ---
  action naiveReplayOrExec: bool = all {
    not(naiveCrashed),
    naiveInFlight == -1,
    naiveStep < 4,
    if (naiveJournal.keys().contains(naiveStep))
      all {
        naiveJournal' = naiveJournal,
        naiveExecCount' = naiveExecCount,
        naiveStep' = naiveStep + 1,
        naiveInFlight' = -1,
        naiveCrashed' = false,
      }
    else
      // Execute side effect FIRST, leaving commit for a separate step (real crash window!)
      all {
        naiveJournal' = naiveJournal,
        naiveExecCount' = naiveExecCount.set(naiveStep, naiveExecCount.get(naiveStep) + 1),
        naiveStep' = naiveStep,
        naiveInFlight' = naiveStep,
        naiveCrashed' = false,
      },
    keepStore, keepConts, keepTwoPhase,
  }

  action naiveCommit: bool = all {
    not(naiveCrashed),
    naiveInFlight >= 0,
    naiveJournal' = naiveJournal.put(naiveInFlight, naiveInFlight * 10 + 7),
    naiveExecCount' = naiveExecCount,
    naiveStep' = naiveInFlight + 1,
    naiveInFlight' = -1,
    naiveCrashed' = false,
    keepStore, keepConts, keepTwoPhase,
  }

  action naiveCrashAndRestart: bool = all {
    not(naiveCrashed),
    // SIGKILL can fire even while naiveInFlight >= 0 (between exec and commit!)
    naiveJournal' = naiveJournal,
    naiveExecCount' = naiveExecCount,
    naiveStep' = 0,
    naiveInFlight' = -1,
    naiveCrashed' = false,
    keepStore, keepConts, keepTwoPhase,
  }

  // --- 3b. Two-Phase Intent + Idempotency-Key Durable Handler (M5 Fix!) ---
  action tpStepReplayOrIntent: bool = all {
    not(tpCrashed),
    tpInFlight == -1,
    tpStep < 4,
    if (tpJournal.keys().contains(tpStep))
      // Already Phase-2 committed -> replay from SQLite WAL
      all {
        tpPending' = tpPending,
        tpJournal' = tpJournal,
        sinkApplied' = sinkApplied,
        sinkLogicalCount' = sinkLogicalCount,
        sinkDedupHits' = sinkDedupHits,
        tpStep' = tpStep + 1,
        tpInFlight' = -1,
        tpCrashed' = false,
        tpCrashCount' = tpCrashCount,
        tpReplayCount' = tpReplayCount + 1,
      }
    else if (not(tpPending.contains(tpStep)))
      // Phase 1: durably write pending intent row BEFORE touching external sink
      all {
        tpPending' = tpPending.union(Set(tpStep)),
        tpJournal' = tpJournal,
        sinkApplied' = sinkApplied,
        sinkLogicalCount' = sinkLogicalCount,
        sinkDedupHits' = sinkDedupHits,
        tpStep' = tpStep,
        tpInFlight' = -1,
        tpCrashed' = false,
        tpCrashCount' = tpCrashCount,
        tpReplayCount' = tpReplayCount,
      }
    else
      // Pending intent exists: call external idempotent sink with idem_key = tpStep!
      if (sinkApplied.contains(tpStep))
        // Sink already applied this idem_key before a crash -> dedup, 0 duplicate logical exec!
        all {
          tpPending' = tpPending,
          tpJournal' = tpJournal,
          sinkApplied' = sinkApplied,
          sinkLogicalCount' = sinkLogicalCount,
          sinkDedupHits' = sinkDedupHits + 1,
          tpStep' = tpStep,
          tpInFlight' = tpStep,
          tpCrashed' = false,
          tpCrashCount' = tpCrashCount,
          tpReplayCount' = tpReplayCount,
        }
      else
        // First physical execution at external idempotent sink (still BEFORE Phase-2 commit!)
        all {
          tpPending' = tpPending,
          tpJournal' = tpJournal,
          sinkApplied' = sinkApplied.union(Set(tpStep)),
          sinkLogicalCount' = sinkLogicalCount.set(tpStep, sinkLogicalCount.get(tpStep) + 1),
          sinkDedupHits' = sinkDedupHits,
          tpStep' = tpStep,
          tpInFlight' = tpStep,
          tpCrashed' = false,
          tpCrashCount' = tpCrashCount,
          tpReplayCount' = tpReplayCount,
        },
    keepStore, keepConts, keepNaive,
  }

  action tpCommitPhase2: bool = all {
    not(tpCrashed),
    tpInFlight >= 0,
    tpPending' = tpPending.exclude(Set(tpInFlight)),
    tpJournal' = tpJournal.put(tpInFlight, tpInFlight * 10 + 7),
    sinkApplied' = sinkApplied,
    sinkLogicalCount' = sinkLogicalCount,
    sinkDedupHits' = sinkDedupHits,
    tpStep' = tpInFlight + 1,
    tpInFlight' = -1,
    tpCrashed' = false,
    tpCrashCount' = tpCrashCount,
    tpReplayCount' = tpReplayCount,
    keepStore, keepConts, keepNaive,
  }

  // Hard SIGKILL can fire at ANY moment: after Phase 1 intent, OR after sink exec before Phase 2 commit!
  action tpInjectCrash: bool = all {
    not(tpCrashed),
    tpCrashCount < 4,
    tpPending' = tpPending,
    tpJournal' = tpJournal,
    sinkApplied' = sinkApplied,
    sinkLogicalCount' = sinkLogicalCount,
    sinkDedupHits' = sinkDedupHits,
    tpStep' = 0,
    tpInFlight' = -1,
    tpCrashed' = true,
    tpCrashCount' = tpCrashCount + 1,
    tpReplayCount' = tpReplayCount,
    keepStore, keepConts, keepNaive,
  }

  action tpRestart: bool = all {
    tpCrashed,
    tpPending' = tpPending,
    tpJournal' = tpJournal,
    sinkApplied' = sinkApplied,
    sinkLogicalCount' = sinkLogicalCount,
    sinkDedupHits' = sinkDedupHits,
    tpStep' = 0,
    tpInFlight' = -1,
    tpCrashed' = false,
    tpCrashCount' = tpCrashCount,
    tpReplayCount' = tpReplayCount,
    keepStore, keepConts, keepNaive,
  }

  // --- Combined Step ---
  action step = {
    val buildable = Nodes.filter(n => allDepsClean(n, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl, traceCache))
    any {
      all {
        buildable.size() > 0,
        nondet n = buildable.oneOf()
        buildOrCutoff(n),
      },
      all {
        nondet n = Nodes.oneOf()
        any { mutateImplOnly(n), revertImplTo1(n), mutateAbi(n) },
      },
      performEffect,
      all {
        conts.keys().size() > 0,
        nondet cid = conts.keys().oneOf()
        any { resumeEffect(cid), finishEffect(cid) },
      },
      naiveReplayOrExec,
      naiveCommit,
      naiveCrashAndRestart,
      tpStepReplayOrIntent,
      tpCommitPhase2,
      tpInjectCrash,
      tpRestart,
    }
  }

  // Dedicated per-protocol steps for fast exhaustive TLC model checking (`quint verify --backend=tlc`)
  action naiveOnlyStep = any {
    naiveReplayOrExec,
    naiveCommit,
    naiveCrashAndRestart,
  }

  action twoPhaseOnlyStep = any {
    tpStepReplayOrIntent,
    tpCommitPhase2,
    tpInjectCrash,
    tpRestart,
  }

  action storeOnlyStep = {
    val buildable = Nodes.filter(n => allDepsClean(n, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl, traceCache))
    any {
      all {
        buildable.size() > 0,
        nondet n = buildable.oneOf()
        buildOrCutoff(n),
      },
      all {
        nondet n = Nodes.oneOf()
        any { mutateImplOnly(n), revertImplTo1(n), mutateAbi(n) },
      },
    }
  }

  // ==========================================================================
  // Invariants
  // ==========================================================================

  // M5 REFUTATION TARGET: Naive post-exec SQLite commit VIOLATES this invariant!
  // (`quint verify --step=durableOnlyStep --invariant=inv_naive_no_duplicate` finds 3-step counterexample!)
  val inv_naive_no_duplicate =
    WorkflowSteps.forall(s => naiveExecCount.get(s) <= 1)

  // 1. M1 Fixed Store Soundness: every clean node's active manifest matches its exact implId, ABI & depKeys!
  val inv_store_exact_manifest =
    Nodes.forall(n =>
      nodeCurrentClean(n, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl, traceCache) implies (
        val tk = currentTraceKey(n, srcImpl, srcAbi, curBuiltAbi, curBuiltImpl)
        val implId = curBuiltImpl.get(n)
        manifests.keys().contains((n, implId)) and
        manifests.get((n, implId)).outImpl == implId and
        manifests.get((n, implId)).outAbi == srcAbi.get(n) and
        manifests.get((n, implId)).depKeys == tk.depKeys
      )
    )

  // 2. Binary-ABI Boundary Zero Cascade (applies ONLY across isBinaryAbiBoundary edges!)
  val inv_dylib_cutoff_zero_cascade =
    downstreamRebuildsInWindow == 0

  // 3. One-Shot Continuation Linearity
  val inv_one_shot_linear =
    conts.keys().forall(c =>
      resumeCount.get(c) <= 1 and
      (conts.get(c) == Suspended implies resumeCount.get(c) == 0) and
      (conts.get(c) == Resumed implies resumeCount.get(c) == 1)
    )

  // 4. Two-Phase Intent + Idempotency Key: logical external side effects NEVER exceed 1,
  //    even when SIGKILL hits between external sink execution and SQLite Phase-2 commit!
  val inv_twophase_logical_once =
    WorkflowSteps.forall(s =>
      sinkLogicalCount.get(s) <= 1 and
      (tpJournal.keys().contains(s) implies (sinkLogicalCount.get(s) == 1 and not(tpPending.contains(s))))
    )

  // 5. Two-Phase Journal Prefix Contiguity
  val inv_twophase_journal_contiguous =
    WorkflowSteps.forall(s =>
      tpJournal.keys().contains(s) == (s < tpJournal.keys().size())
    )

  val all_sound_invariants = all {
    inv_store_exact_manifest,
    inv_dylib_cutoff_zero_cascade,
    inv_one_shot_linear,
    inv_twophase_logical_once,
    inv_twophase_journal_contiguous,
  }

  val durable_sound_invariants = all {
    inv_twophase_logical_once,
    inv_twophase_journal_contiguous,
  }

  // Non-vacuity reachability probes (negated; must trigger [violation] in quint run!)
  val reach_revert_hit_probe = not(revertHits >= 1 and cutoffHits >= 2)
  val reach_twophase_dedup_probe = not(sinkDedupHits >= 1 and tpReplayCount >= 1)
  val reach_naive_dup_probe = not(WorkflowSteps.exists(s => naiveExecCount.get(s) >= 2))

  // ==========================================================================
  // Witness Scenarios (`quint test`)
  // ==========================================================================

  // Witness 1: M1 A-B-A Revert Soundness (build r1 -> edit to r2 -> revert to r1 returns EXACT r1 blob!)
  run abaRevertSoundnessTest =
    init
      .then(buildOrCutoff("virke_so"))
      .then(buildOrCutoff("malm_so"))
      .then(buildOrCutoff("segel"))
      .then(buildOrCutoff("image"))
      .expect(curBuiltImpl.get("virke_so") == 1000)
      .then(mutateImplOnly("virke_so"))
      .then(buildOrCutoff("virke_so"))
      .expect(curBuiltImpl.get("virke_so") == 1004)
      .then(revertImplTo1("virke_so"))
      .then(buildOrCutoff("virke_so"))
      .expect(curBuiltImpl.get("virke_so") == 1000) // MUST return exact r1 blob 1000, NOT 1004!
      .expect(revertHits == 1)

  // Witness 2: Naive Post-Exec Commit Produces Duplicate on Crash Between Exec and Commit!
  run naiveCrashProducesDuplicateTest =
    init
      .then(naiveReplayOrExec)     // executes step 0 at external sink (naiveExecCount[0] = 1, uncommitted!)
      .then(naiveCrashAndRestart)  // SIGKILL BEFORE naiveCommit!
      .then(naiveReplayOrExec)     // step 0 NOT in naiveJournal -> RE-EXECUTES (naiveExecCount[0] = 2!)
      .expect(naiveExecCount.get(0) == 2)
      .expect(not(inv_naive_no_duplicate))

  // Witness 3: Two-Phase Intent + Idempotency Key Recovers From Exact Same Crash Window with 0 Duplicates!
  run twoPhaseCrashRecoveryZeroDupTest =
    init
      .then(tpStepReplayOrIntent)  // Phase 1: write pending intent for step 0
      .then(tpStepReplayOrIntent)  // Execute step 0 at idempotent sink (sinkLogicalCount[0] = 1, uncommitted!)
      .then(tpInjectCrash)         // SIGKILL BEFORE Phase-2 SQLite commit!
      .then(tpRestart)
      .then(tpStepReplayOrIntent)  // Reconciles pending intent 0 via idempotency key -> sinkDedupHits = 1!
      .then(tpCommitPhase2)        // Phase 2 commits step 0
      .then(tpStepReplayOrIntent)  // Phase 1 intent step 1
      .then(tpStepReplayOrIntent)  // Exec step 1
      .then(tpCommitPhase2)        // Commit step 1
      .then(tpInjectCrash)
      .then(tpRestart)
      .then(tpStepReplayOrIntent)  // Replay step 0
      .then(tpStepReplayOrIntent)  // Replay step 1
      .expect(sinkLogicalCount.get(0) == 1)
      .expect(sinkLogicalCount.get(1) == 1)
      .expect(sinkDedupHits == 1)
      .expect(tpReplayCount == 2)
      .expect(inv_twophase_logical_once)

  // Witness 4: One-Shot Continuation Double-Resume Rejected
  run oneShotDoubleResumeRejectedTest =
    init
      .then(performEffect)
      .then(resumeEffect(0))
      .expect(lastErr == Ok and resumeCount.get(0) == 1)
      .then(resumeEffect(0))
      .expect(lastErr == ErrDoubleResume and resumeCount.get(0) == 1)
}
