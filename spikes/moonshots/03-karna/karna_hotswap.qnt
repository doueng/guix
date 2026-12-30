// KÄRNA Formal Specification: Intralingual Ring-0 Cell Hot-Swap & Fault Isolation
// Models Theseus-style state-spilling, Malm ABI schema-hash gating, seL4 capability
// reference counting (safe code-page reclamation), and atomic rollback-on-trap.

module karna_hotswap {
  // Cell image descriptors
  type CellImage = {
    version: int,      // 1 = v1:round-robin, 2 = v2:vruntime-ecore, 3 = bad-schema, 4 = faulty-trap
    schema_hash: int,  // 64-bit Malm ABI schema hash (abstracted to int tag)
    valid_inv: bool,   // whether incoming cell accepts spilled state invariants
    traps_on_init: bool
  }

  // Spilled scheduler transfer frame (isolated from live state)
  type SpillFrame = {
    active: bool,
    from_gen: int,
    from_version: int,
    saved_ticks: int,
    saved_switches: int,
    saved_checksum: int
  }

  pure val EXPECTED_SCHEMA: int = 23101
  pure val BAD_SCHEMA: int = 69620
  pure val MAX_CAP_REFS: int = 4

  pure val IMG_V1: CellImage = { version: 1, schema_hash: EXPECTED_SCHEMA, valid_inv: true,  traps_on_init: false }
  pure val IMG_V2: CellImage = { version: 2, schema_hash: EXPECTED_SCHEMA, valid_inv: true,  traps_on_init: false }
  pure val IMG_BAD_SCHEMA: CellImage = { version: 3, schema_hash: BAD_SCHEMA, valid_inv: true, traps_on_init: false }
  pure val IMG_TRAPPING: CellImage = { version: 4, schema_hash: EXPECTED_SCHEMA, valid_inv: false, traps_on_init: true }

  // Kernel Ring-0 state
  var active_version: int       // currently live scheduler cell version (1 or 2)
  var active_schema: int        // schema_hash of currently live cell
  var generation: int           // monotonic swap generation counter
  var total_ticks: int          // monotonic scheduler ticks delivered
  var expected_ticks: int       // ghost variable: total tick requests issued
  var dropped_ticks: int        // must ALWAYS remain 0
  var switches: int             // context switches preserved across swaps
  var swap_phase: str           // "IDLE" | "SPILLED" | "VERIFYING"
  var pending_img: CellImage    // candidate incoming cell
  var spill: SpillFrame         // Theseus state-spill transfer frame
  var active_refs: int          // live in-flight capability references to current generation
  var retired_refs: int         // lingering capability references to previous generation
  var retired_mapped: bool      // whether previous generation's code page is still mapped
  var swaps_succeeded: int
  var swaps_rejected: int
  var traps_rolled_back: int

  pure def compute_checksum(ticks: int, sw: int): int = ticks * 31 + sw * 7 + 17

  action init = all {
    active_version' = 1,
    active_schema' = EXPECTED_SCHEMA,
    generation' = 0,
    total_ticks' = 0,
    expected_ticks' = 0,
    dropped_ticks' = 0,
    switches' = 0,
    swap_phase' = "IDLE",
    pending_img' = IMG_V1,
    spill' = { active: false, from_gen: 0, from_version: 1, saved_ticks: 0, saved_switches: 0, saved_checksum: 17 },
    active_refs' = 0,
    retired_refs' = 0,
    retired_mapped' = false,
    swaps_succeeded' = 0,
    swaps_rejected' = 0,
    traps_rolled_back' = 0,
  }

  // Normal scheduler tick when IDLE (quiesced during SPILLED/VERIFYING)
  action tick = all {
    swap_phase == "IDLE",
    total_ticks' = total_ticks + 1,
    expected_ticks' = expected_ticks + 1,
    switches' = switches + (if (active_version == 1) 1 else (if (total_ticks % 2 == 0) 1 else 0)),
    active_version' = active_version,
    active_schema' = active_schema,
    generation' = generation,
    dropped_ticks' = dropped_ticks,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    active_refs' = active_refs,
    retired_refs' = retired_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
  }

  // Capability table: grant a live capability reference to the current cell
  action grant_cap = all {
    swap_phase == "IDLE",
    active_refs < MAX_CAP_REFS,
    active_refs' = active_refs + 1,
    active_version' = active_version,
    active_schema' = active_schema,
    generation' = generation,
    total_ticks' = total_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    retired_refs' = retired_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
  }

  // Capability table: release an active reference
  action release_active_cap = all {
    active_refs > 0,
    active_refs' = active_refs - 1,
    active_version' = active_version,
    active_schema' = active_schema,
    generation' = generation,
    total_ticks' = total_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    retired_refs' = retired_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
  }

  // Drain a lingering reference to a retired cell generation
  action release_retired_cap = all {
    retired_refs > 0,
    retired_refs' = retired_refs - 1,
    active_version' = active_version,
    active_schema' = active_schema,
    generation' = generation,
    total_ticks' = total_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    active_refs' = active_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
  }

  // Safe epoch/refcount reclamation: unmap retired cell page ONLY when retired_refs == 0
  action reclaim_retired_page = all {
    retired_mapped,
    retired_refs == 0,
    retired_mapped' = false,
    active_version' = active_version,
    active_schema' = active_schema,
    generation' = generation,
    total_ticks' = total_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    active_refs' = active_refs,
    retired_refs' = retired_refs,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
  }

  // Step 1 of Ring-0 hot-swap: gate schema_hash BEFORE spilling!
  // If schema_hash mismatches, reject immediately with zero state disturbance.
  action attempt_swap(cand: CellImage): bool = all {
    swap_phase == "IDLE",
    // Cannot start a new swap until any previously retired generation's page is reclaimed
    not(retired_mapped),
    if (cand.schema_hash != EXPECTED_SCHEMA) {
      // Immediate schema-hash rejection (zero side effects)
      all {
        swaps_rejected' = swaps_rejected + 1,
        swap_phase' = "IDLE",
        pending_img' = pending_img,
        spill' = spill,
        active_version' = active_version,
        active_schema' = active_schema,
        generation' = generation,
        total_ticks' = total_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        switches' = switches,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
        swaps_succeeded' = swaps_succeeded,
        traps_rolled_back' = traps_rolled_back,
      }
    } else {
      // Schema matches -> quiesce and spill live SchedState into isolated SpillFrame
      all {
        swap_phase' = "SPILLED",
        pending_img' = cand,
        spill' = {
          active: true,
          from_gen: generation,
          from_version: active_version,
          saved_ticks: total_ticks,
          saved_switches: switches,
          saved_checksum: compute_checksum(total_ticks, switches),
        },
        swaps_rejected' = swaps_rejected,
        active_version' = active_version,
        active_schema' = active_schema,
        generation' = generation,
        total_ticks' = total_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        switches' = switches,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
        swaps_succeeded' = swaps_succeeded,
        traps_rolled_back' = traps_rolled_back,
      }
    }
  }

  // Step 2 of Ring-0 hot-swap: validate invariants & checksum, atomic flip OR rollback-on-trap!
  action commit_or_rollback = all {
    swap_phase == "SPILLED",
    spill.active,
    val chk_ok = (compute_checksum(spill.saved_ticks, spill.saved_switches) == spill.saved_checksum)
    if (pending_img.traps_on_init or not(pending_img.valid_inv) or not(chk_ok)) {
      // Fault/trap during incoming cell init/validation -> ATOMIC ROLLBACK to pre-swap state!
      all {
        active_version' = spill.from_version,
        active_schema' = EXPECTED_SCHEMA,
        generation' = spill.from_gen,
        total_ticks' = spill.saved_ticks,
        switches' = spill.saved_switches,
        swap_phase' = "IDLE",
        spill' = { active: false, from_gen: 0, from_version: spill.from_version, saved_ticks: 0, saved_switches: 0, saved_checksum: 0 },
        traps_rolled_back' = traps_rolled_back + 1,
        swaps_rejected' = swaps_rejected + 1,
        swaps_succeeded' = swaps_succeeded,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        pending_img' = pending_img,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
      }
    } else {
      // Verified! Restore from SpillFrame, atomically flip vtable pointer, move active_refs -> retired_refs
      all {
        active_version' = pending_img.version,
        active_schema' = pending_img.schema_hash,
        generation' = generation + 1,
        total_ticks' = spill.saved_ticks,
        switches' = spill.saved_switches,
        swap_phase' = "IDLE",
        spill' = { active: false, from_gen: 0, from_version: pending_img.version, saved_ticks: 0, saved_switches: 0, saved_checksum: 0 },
        retired_refs' = active_refs,
        retired_mapped' = (active_refs > 0),
        active_refs' = 0,
        swaps_succeeded' = swaps_succeeded + 1,
        swaps_rejected' = swaps_rejected,
        traps_rolled_back' = traps_rolled_back,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        pending_img' = pending_img,
      }
    }
  }

  action step = any {
    tick,
    grant_cap,
    release_active_cap,
    release_retired_cap,
    reclaim_retired_page,
    attempt_swap(if (active_version == 1) IMG_V2 else IMG_V1),
    attempt_swap(IMG_BAD_SCHEMA),
    attempt_swap(IMG_TRAPPING),
    commit_or_rollback,
  }

  // ======================== SAFETY INVARIANTS ========================

  // 1. Zero dropped ticks across all swaps, rejections, and fault rollbacks
  val inv_zero_dropped_ticks: bool =
    dropped_ticks == 0 and total_ticks == expected_ticks

  // 2. Active scheduler cell ALWAYS has the exact verified Malm schema_hash & valid version
  val inv_schema_compat: bool =
    active_schema == EXPECTED_SCHEMA and (active_version == 1 or active_version == 2)

  // 3. Safe capability reference counting: never unmap a retired cell page while references remain!
  val inv_cap_refcount_safe: bool =
    active_refs >= 0 and retired_refs >= 0 and (retired_refs > 0 implies retired_mapped)

  // 4. Spill-buffer integrity: whenever SPILLED, transfer frame matches live state & checksum
  val inv_spill_integrity: bool =
    (swap_phase == "SPILLED") implies (
      spill.active and
      spill.saved_ticks == total_ticks and
      spill.saved_switches == switches and
      spill.saved_checksum == compute_checksum(total_ticks, switches)
    )

  // 5. Generation counter equals exact count of successful swaps
  val inv_generation_monotonic: bool =
    generation == swaps_succeeded

  val all_invariants: bool = all {
    inv_zero_dropped_ticks,
    inv_schema_compat,
    inv_cap_refcount_safe,
    inv_spill_integrity,
    inv_generation_monotonic,
  }

  // ======================== SCENARIO TESTS ========================

  run swapAndRollbackTest = {
    init
      .then(grant_cap)
      .then(tick)
      .then(tick)
      // Attempt incompatible schema -> rejected immediately
      .then(attempt_swap(IMG_BAD_SCHEMA))
      .expect(swaps_rejected == 1 and active_version == 1 and generation == 0)
      // Attempt trapping cell -> spills, detects fault, rolls back cleanly
      .then(attempt_swap(IMG_TRAPPING))
      .then(commit_or_rollback)
      .expect(traps_rolled_back == 1 and active_version == 1 and total_ticks == 2)
      // Valid v1 -> v2 swap with live cap ref -> retired page stays mapped until ref drains
      .then(attempt_swap(IMG_V2))
      .then(commit_or_rollback)
      .expect(active_version == 2 and generation == 1 and retired_mapped and retired_refs == 1)
      .then(tick)
      .then(release_retired_cap)
      .then(reclaim_retired_page)
      .expect(not(retired_mapped) and total_ticks == 3 and all_invariants)
  }

  run doubleSwapCycleTest = {
    init
      .then(tick)
      .then(attempt_swap(IMG_V2))
      .then(commit_or_rollback)
      .expect(active_version == 2 and generation == 1 and total_ticks == 1)
      .then(tick)
      .then(attempt_swap(IMG_V1))
      .then(commit_or_rollback)
      .expect(active_version == 1 and generation == 2 and total_ticks == 2 and all_invariants)
  }
}
