// -*- mode: quint; -*-
// KRAFT Prototype C — Formal Specification of Composition-Addressed Early Cutoff,
// One-Shot Algebraic Effect Linearity, and Durable Crash-Resume Idempotency.
module kraft_effects {
  pure val Nodes = Set("virke", "malm", "segel", "tern", "image")
  pure val DownstreamOfVirke = Set("malm", "segel", "tern", "image")
  pure val WorkflowSteps = 0.to(5)

  pure def deps(n: str): Set[str] =
    if (n == "virke") Set()
    else if (n == "malm") Set("virke")
    else if (n == "segel") Set("virke", "malm")
    else if (n == "tern") Set("virke", "malm")
    else Set("segel", "tern") // image

  type Trace = {
    srcImpl: int,
    srcAbi: int,
    depAbis: str -> int,
    outAbi: int,
    outImpl: int,
  }

  type ContStatus = Suspended | Resumed | Finished
  type ErrKind = Ok | ErrDoubleResume

  // --- Composition-Addressed Store & Constructive Trace State ---
  var srcImpl: str -> int
  var srcAbi: str -> int
  var builtImpl: str -> int        // CAS blob IDs (1000+) — decoupled from ABI
  var builtAbi: str -> int         // External signed interface manifest ABI IDs (1..999)
  var traces: str -> Trace
  var rebuildCount: str -> int
  var nextBlobId: int
  var cutoffHits: int

  // Track pure impl-only edit window on virke to verify 0 downstream cascades
  var virkeImplOnlyWindow: bool
  var downstreamRebuildsInWindow: int

  // --- One-Shot Algebraic Effect Continuation State ---
  var conts: int -> ContStatus
  var resumeCount: int -> int
  var nextContId: int
  var lastErr: ErrKind

  // --- Durable SQLite WAL Effect Journal & Crash-Resume State ---
  var journal: int -> int          // committed step_idx -> deterministic result hash
  var execCount: int -> int        // physical execution count per step (must stay <= 1!)
  var workflowStep: int            // volatile instruction pointer (wiped to 0 on crash)
  var crashed: bool
  var crashCount: int
  var replayCount: int

  // --- Pure Predicates ---
  pure def depAbisMatch(
    n: str,
    t: Trace,
    bAbi: str -> int
  ): bool =
    deps(n).forall(d => bAbi.keys().contains(d) and t.depAbis.keys().contains(d) and t.depAbis.get(d) == bAbi.get(d))

  pure def nodeTraceValid(
    n: str,
    sImpl: str -> int,
    sAbi: str -> int,
    bAbi: str -> int,
    trs: str -> Trace
  ): bool =
    trs.keys().contains(n) and
    bAbi.keys().contains(n) and
    trs.get(n).srcImpl == sImpl.get(n) and
    trs.get(n).srcAbi == sAbi.get(n) and
    depAbisMatch(n, trs.get(n), bAbi)

  pure def allDepsValid(
    n: str,
    sImpl: str -> int,
    sAbi: str -> int,
    bAbi: str -> int,
    trs: str -> Trace
  ): bool =
    deps(n).forall(d => nodeTraceValid(d, sImpl, sAbi, bAbi, trs))

  // --- Initialization ---
  action init = all {
    srcImpl' = Nodes.mapBy(_ => 1),
    srcAbi' = Nodes.mapBy(_ => 1),
    builtImpl' = Map(),
    builtAbi' = Map(),
    traces' = Map(),
    rebuildCount' = Nodes.mapBy(_ => 0),
    nextBlobId' = 1000,
    cutoffHits' = 0,
    virkeImplOnlyWindow' = false,
    downstreamRebuildsInWindow' = 0,

    conts' = Map(),
    resumeCount' = Map(),
    nextContId' = 0,
    lastErr' = Ok,

    journal' = Map(),
    execCount' = WorkflowSteps.mapBy(_ => 0),
    workflowStep' = 0,
    crashed' = false,
    crashCount' = 0,
    replayCount' = 0,
  }

  // Keep store vars unchanged helper
  action keepStore = all {
    srcImpl' = srcImpl,
    srcAbi' = srcAbi,
    builtImpl' = builtImpl,
    builtAbi' = builtAbi,
    traces' = traces,
    rebuildCount' = rebuildCount,
    nextBlobId' = nextBlobId,
    cutoffHits' = cutoffHits,
    virkeImplOnlyWindow' = virkeImplOnlyWindow,
    downstreamRebuildsInWindow' = downstreamRebuildsInWindow,
  }

  // Keep continuation vars unchanged helper
  action keepConts = all {
    conts' = conts,
    resumeCount' = resumeCount,
    nextContId' = nextContId,
    lastErr' = lastErr,
  }

  // Keep durable journal vars unchanged helper
  action keepDurable = all {
    journal' = journal,
    execCount' = execCount,
    workflowStep' = workflowStep,
    crashed' = crashed,
    crashCount' = crashCount,
    replayCount' = replayCount,
  }

  // --- Action 1: Mutate internal implementation of a node WITHOUT changing its ABI ---
  action mutateImplOnly(n: str): bool = all {
    Nodes.contains(n),
    srcImpl.get(n) < 10,
    srcImpl' = srcImpl.set(n, srcImpl.get(n) + 1),
    srcAbi' = srcAbi,
    builtImpl' = builtImpl,
    builtAbi' = builtAbi,
    traces' = traces,
    rebuildCount' = rebuildCount,
    nextBlobId' = nextBlobId,
    cutoffHits' = cutoffHits,
    // If all 5 nodes are already clean and we edit ONLY virke's internals, enter early-cutoff observation window!
    virkeImplOnlyWindow' = if (n == "virke" and Nodes.forall(x => nodeTraceValid(x, srcImpl, srcAbi, builtAbi, traces)))
                             true
                           else if (n != "virke")
                             false
                           else
                             virkeImplOnlyWindow,
    downstreamRebuildsInWindow' = if (n == "virke" and Nodes.forall(x => nodeTraceValid(x, srcImpl, srcAbi, builtAbi, traces)))
                                    0
                                  else
                                    downstreamRebuildsInWindow,
    keepConts,
    keepDurable,
  }

  // --- Action 2: Breaking ABI mutation (bumps both impl and external interface ABI) ---
  action mutateAbi(n: str): bool = all {
    Nodes.contains(n),
    srcAbi.get(n) < 10,
    srcImpl.get(n) < 10,
    srcImpl' = srcImpl.set(n, srcImpl.get(n) + 1),
    srcAbi' = srcAbi.set(n, srcAbi.get(n) + 1),
    builtImpl' = builtImpl,
    builtAbi' = builtAbi,
    traces' = traces,
    rebuildCount' = rebuildCount,
    nextBlobId' = nextBlobId,
    cutoffHits' = cutoffHits,
    virkeImplOnlyWindow' = false,
    downstreamRebuildsInWindow' = 0,
    keepConts,
    keepDurable,
  }

  // --- Action 3: Constructive-Trace Check / Early Cutoff / Rebuild ---
  action buildOrCutoff(n: str): bool = all {
    Nodes.contains(n),
    allDepsValid(n, srcImpl, srcAbi, builtAbi, traces),
    if (nodeTraceValid(n, srcImpl, srcAbi, builtAbi, traces))
      // Early cutoff / constructive trace hit! Zero rebuild!
      all {
        cutoffHits' = cutoffHits + 1,
        srcImpl' = srcImpl,
        srcAbi' = srcAbi,
        builtImpl' = builtImpl,
        builtAbi' = builtAbi,
        traces' = traces,
        rebuildCount' = rebuildCount,
        nextBlobId' = nextBlobId,
        virkeImplOnlyWindow' = virkeImplOnlyWindow,
        downstreamRebuildsInWindow' = downstreamRebuildsInWindow,
      }
    else
      // Rebuild node n, emit decoupled CAS blob (1000+) & external ABI manifest (1..999)
      val newDepAbis = deps(n).mapBy(d => builtAbi.get(d))
      val newTrace = {
        srcImpl: srcImpl.get(n),
        srcAbi: srcAbi.get(n),
        depAbis: newDepAbis,
        outAbi: srcAbi.get(n),
        outImpl: nextBlobId,
      }
      all {
        srcImpl' = srcImpl,
        srcAbi' = srcAbi,
        builtImpl' = builtImpl.put(n, nextBlobId),
        builtAbi' = builtAbi.put(n, srcAbi.get(n)),
        traces' = traces.put(n, newTrace),
        rebuildCount' = rebuildCount.set(n, rebuildCount.get(n) + 1),
        nextBlobId' = nextBlobId + 1,
        cutoffHits' = cutoffHits,
        virkeImplOnlyWindow' = virkeImplOnlyWindow,
        downstreamRebuildsInWindow' =
          if (virkeImplOnlyWindow and DownstreamOfVirke.contains(n))
            downstreamRebuildsInWindow + 1
          else
            downstreamRebuildsInWindow,
      },
    keepConts,
    keepDurable,
  }

  // --- Action 4: Perform algebraic effect -> allocate suspended one-shot continuation ---
  action performEffect: bool = all {
    nextContId < 8,
    conts' = conts.put(nextContId, Suspended),
    resumeCount' = resumeCount.put(nextContId, 0),
    nextContId' = nextContId + 1,
    lastErr' = Ok,
    keepStore,
    keepDurable,
  }

  // --- Action 5: Resume continuation (CompCertFX one-shot affine guard) ---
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
      // Attempting a second resume is deterministically rejected!
      all {
        conts' = conts,
        resumeCount' = resumeCount,
        nextContId' = nextContId,
        lastErr' = ErrDoubleResume,
      },
    keepStore,
    keepDurable,
  }

  // --- Action 6: Complete resumed fiber ---
  action finishEffect(cid: int): bool = all {
    conts.keys().contains(cid),
    conts.get(cid) == Resumed,
    conts' = conts.set(cid, Finished),
    resumeCount' = resumeCount,
    nextContId' = nextContId,
    lastErr' = Ok,
    keepStore,
    keepDurable,
  }

  // --- Action 7: Durable workflow step (SQLite WAL replay vs execute) ---
  action durableStep: bool = all {
    not(crashed),
    workflowStep < 6,
    if (journal.keys().contains(workflowStep))
      // Replay committed effect from SQLite WAL with ZERO re-execution!
      all {
        journal' = journal,
        execCount' = execCount,
        workflowStep' = workflowStep + 1,
        crashed' = false,
        crashCount' = crashCount,
        replayCount' = replayCount + 1,
      }
    else
      // Execute effect physically once and atomically commit to SQLite WAL
      all {
        journal' = journal.put(workflowStep, workflowStep * 10 + 7),
        execCount' = execCount.set(workflowStep, execCount.get(workflowStep) + 1),
        workflowStep' = workflowStep + 1,
        crashed' = false,
        crashCount' = crashCount,
        replayCount' = replayCount,
      },
    keepStore,
    keepConts,
  }

  // --- Action 8: Hard OS process crash (wipes volatile workflowStep, preserves SQLite WAL) ---
  action injectCrash: bool = all {
    not(crashed),
    crashCount < 6,
    crashed' = true,
    workflowStep' = 0, // volatile stack/PC lost!
    journal' = journal, // SQLite WAL survives!
    execCount' = execCount,
    crashCount' = crashCount + 1,
    replayCount' = replayCount,
    keepStore,
    keepConts,
  }

  // --- Action 9: Fresh process restart after crash ---
  action restartAfterCrash: bool = all {
    crashed,
    crashed' = false,
    workflowStep' = 0,
    journal' = journal,
    execCount' = execCount,
    crashCount' = crashCount,
    replayCount' = replayCount,
    keepStore,
    keepConts,
  }

  // --- Combined Nondeterministic Step (biased to pick buildable nodes so DAG builds deeply) ---
  action step = {
    val buildable = Nodes.filter(n => allDepsValid(n, srcImpl, srcAbi, builtAbi, traces))
    val dirtyBuildable = buildable.filter(n => not(nodeTraceValid(n, srcImpl, srcAbi, builtAbi, traces)))
    any {
      all {
        buildable.size() > 0,
        nondet n = buildable.oneOf()
        buildOrCutoff(n),
      },
      all {
        dirtyBuildable.size() > 0,
        nondet n = dirtyBuildable.oneOf()
        buildOrCutoff(n),
      },
      all {
        nondet n = Nodes.oneOf()
        any { mutateImplOnly(n), mutateAbi(n) },
      },
      performEffect,
      all {
        conts.keys().size() > 0,
        nondet cid = conts.keys().oneOf()
        any { resumeEffect(cid), finishEffect(cid) },
      },
      durableStep,
      injectCrash,
      restartAfterCrash,
    }
  }

  // ==========================================================================
  // Formal Safety Invariants (Verified via Quint 0.34.0)
  // ==========================================================================

  // 1. Soundness of Early Cutoff: Any node passing trace validation has exact current ABI & dep ABIs.
  val inv_sound_early_cutoff =
    Nodes.forall(n =>
      nodeTraceValid(n, srcImpl, srcAbi, builtAbi, traces) implies (
        builtAbi.get(n) == srcAbi.get(n) and
        traces.get(n).outAbi == srcAbi.get(n) and
        deps(n).forall(d => traces.get(n).depAbis.get(d) == builtAbi.get(d))
      )
    )

  // 2. Zero Cascading Rebuilds: During a pure impl-only edit of virke, 0 downstream nodes rebuild.
  val inv_early_cutoff_zero_cascade =
    downstreamRebuildsInWindow == 0

  // 3. External Interface Manifest Decoupling: CAS impl blobs (1000+) never collide with external ABI IDs (1..999).
  val inv_manifest_decoupled =
    builtImpl.keys().forall(n =>
      builtAbi.keys().contains(n) and
      builtImpl.get(n) >= 1000 and
      builtAbi.get(n) < 1000 and
      builtImpl.get(n) != builtAbi.get(n)
    )

  // 4. CompCertFX One-Shot Linearity: No continuation is EVER resumed more than once.
  val inv_one_shot_linear =
    conts.keys().forall(c =>
      resumeCount.get(c) <= 1 and
      (conts.get(c) == Suspended implies resumeCount.get(c) == 0) and
      (conts.get(c) == Resumed implies resumeCount.get(c) == 1)
    )

  // 5. Durable Crash-Resume Idempotency: Across arbitrary crashes/restarts, NO effect executes twice!
  val inv_no_duplicate_effect_exec =
    WorkflowSteps.forall(s =>
      execCount.get(s) <= 1 and
      (journal.keys().contains(s) implies execCount.get(s) == 1) and
      (not(journal.keys().contains(s)) implies execCount.get(s) == 0)
    )

  // 6. SQLite WAL Journal Prefix Contiguity: Committed journal is always an exact prefix 0..k-1.
  val inv_journal_contiguous =
    WorkflowSteps.forall(s =>
      journal.keys().contains(s) == (s < journal.keys().size())
    )

  val all_invariants = all {
    inv_sound_early_cutoff,
    inv_early_cutoff_zero_cascade,
    inv_manifest_decoupled,
    inv_one_shot_linear,
    inv_no_duplicate_effect_exec,
    inv_journal_contiguous,
  }

  // Non-vacuity probe: verify random traces actively reach full builds + cutoffs + replays
  val reach_cutoff_probe = not(cutoffHits >= 2 and rebuildCount.get("image") >= 1)
  val reach_replay_probe = not(replayCount >= 2 and crashCount >= 1)
  val reach_early_window_probe = not(virkeImplOnlyWindow and cutoffHits >= 1)

  // ==========================================================================
  // Witness / Reachability Scenarios (`quint test`)
  // ==========================================================================

  // Witness 1: Full build -> mutate virke internals -> rebuild virke -> 0 downstream rebuilds!
  run earlyCutoffWitnessTest =
    init
      .then(buildOrCutoff("virke"))
      .then(buildOrCutoff("malm"))
      .then(buildOrCutoff("segel"))
      .then(buildOrCutoff("tern"))
      .then(buildOrCutoff("image"))
      .expect(rebuildCount.get("image") == 1)
      .then(mutateImplOnly("virke"))
      .expect(virkeImplOnlyWindow == true)
      .then(buildOrCutoff("virke"))
      .then(buildOrCutoff("malm"))
      .then(buildOrCutoff("segel"))
      .then(buildOrCutoff("tern"))
      .then(buildOrCutoff("image"))
      .expect(rebuildCount.get("virke") == 2)
      .expect(rebuildCount.get("malm") == 1)
      .expect(rebuildCount.get("segel") == 1)
      .expect(rebuildCount.get("tern") == 1)
      .expect(rebuildCount.get("image") == 1)
      .expect(cutoffHits == 4)
      .expect(downstreamRebuildsInWindow == 0)

  // Witness 2: Breaking ABI edit on virke MUST propagate and rebuild malm/segel/tern/image.
  run abiCascadeSoundnessTest =
    init
      .then(buildOrCutoff("virke"))
      .then(buildOrCutoff("malm"))
      .then(buildOrCutoff("segel"))
      .then(buildOrCutoff("tern"))
      .then(buildOrCutoff("image"))
      .then(mutateAbi("virke"))
      .then(buildOrCutoff("virke"))
      .then(buildOrCutoff("malm"))
      .then(buildOrCutoff("segel"))
      .then(buildOrCutoff("tern"))
      .then(buildOrCutoff("image"))
      .expect(rebuildCount.get("virke") == 2)
      .expect(rebuildCount.get("malm") == 2)
      .expect(rebuildCount.get("segel") == 2)
      .expect(rebuildCount.get("tern") == 2)
      .expect(rebuildCount.get("image") == 1) // image cuts off because segel/tern kept their ABIs!

  // Witness 3: Crash twice mid-workflow and resume -> every step executes ONCE, 0 duplicates!
  run durableCrashResumeWitnessTest =
    init
      .then(durableStep) // exec 0
      .then(durableStep) // exec 1
      .then(injectCrash)
      .then(restartAfterCrash)
      .then(durableStep) // replay 0
      .then(durableStep) // replay 1
      .then(durableStep) // exec 2
      .then(durableStep) // exec 3
      .then(injectCrash)
      .then(restartAfterCrash)
      .then(durableStep) // replay 0
      .then(durableStep) // replay 1
      .then(durableStep) // replay 2
      .then(durableStep) // replay 3
      .then(durableStep) // exec 4
      .then(durableStep) // exec 5
      .expect(workflowStep == 6)
      .expect(replayCount == 6)
      .expect(WorkflowSteps.forall(s => execCount.get(s) == 1))

  // Witness 4: One-shot continuation double-resume is deterministically rejected.
  run oneShotDoubleResumeRejectedTest =
    init
      .then(performEffect)
      .then(resumeEffect(0))
      .expect(lastErr == Ok and resumeCount.get(0) == 1)
      .then(resumeEffect(0))
      .expect(lastErr == ErrDoubleResume and resumeCount.get(0) == 1)
}
