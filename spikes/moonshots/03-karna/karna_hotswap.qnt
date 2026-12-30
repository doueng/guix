// KÄRNA Formal Specification: Intralingual Ring-0 Cell Hot-Swap & Fault Isolation
// Models state-transfer hot-swap, Malm ABI schema-hash gating, cryptographic Z3
// proof-manifest gating, CAP_HOTSWAP authorization, deferred timer ticks arriving
// DURING active swap phases ("SPILLED" and "VERIFYING"), independent live-vs-spill
// checksum verification (including reachable corruption rollback), and Stage-2
// capability refcount-gated retired-page reclamation.
//
// Honest Scope Note:
// - Implemented in Stage 0 kernel (`karna_kernel.zig`): CAP_HOTSWAP gate, ABI
//   schema_hash gate, HMAC-SHA256 Z3 proof-manifest gate, spill/validate/checksum,
//   atomic vtable flip, and IRQ-masked/latched virtual timer tick accounting.
// - Model-only ahead of Stage 2 dynamic loader: retired code-page reclamation
//   (`retired_refs` / `retired_mapped`) and EL1 trap-to-rollback unwinding.

module karna_hotswap {
  type CellImage = {
    version: int,         // 1 = v1:round-robin, 2 = v2:vruntime-ecore, 3 = bad-schema,
                          // 4 = faulty-trap, 5 = abi-compatible-unverified, 6 = corrupt-spill
    schema_hash: int,     // 64-bit Malm ABI schema hash (abstracted)
    proof_valid: bool,    // whether HMAC-SHA256 Z3 verification-manifest gate passes
    valid_inv: bool,      // whether incoming cell's validate() accepts spilled state
    traps_on_init: bool,  // whether incoming cell traps during verification
    corrupts_spill: bool  // whether defective incoming cell corrupts spill buffer before checksum
  }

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
  pure val MAX_CAP_REFS: int = 3
  pure val MAX_PENDING_TICKS: int = 3

  pure val IMG_V1: CellImage = {
    version: 1, schema_hash: EXPECTED_SCHEMA, proof_valid: true,
    valid_inv: true, traps_on_init: false, corrupts_spill: false
  }
  pure val IMG_V2: CellImage = {
    version: 2, schema_hash: EXPECTED_SCHEMA, proof_valid: true,
    valid_inv: true, traps_on_init: false, corrupts_spill: false
  }
  pure val IMG_BAD_SCHEMA: CellImage = {
    version: 3, schema_hash: BAD_SCHEMA, proof_valid: false,
    valid_inv: true, traps_on_init: false, corrupts_spill: false
  }
  pure val IMG_TRAPPING: CellImage = {
    version: 4, schema_hash: EXPECTED_SCHEMA, proof_valid: true,
    valid_inv: false, traps_on_init: true, corrupts_spill: false
  }
  pure val IMG_ABI_BAD: CellImage = {
    version: 5, schema_hash: EXPECTED_SCHEMA, proof_valid: false,
    valid_inv: true, traps_on_init: false, corrupts_spill: false
  }
  pure val IMG_CORRUPT_SPILL: CellImage = {
    version: 6, schema_hash: EXPECTED_SCHEMA, proof_valid: true,
    valid_inv: true, traps_on_init: false, corrupts_spill: true
  }

  // Kernel Ring-0 state
  var active_version: int       // currently live scheduler cell version (1 or 2)
  var active_schema: int        // schema_hash of currently live cell
  var active_proof_valid: bool  // proof-manifest attestation of currently live cell
  var generation: int           // monotonic swap generation counter
  var total_ticks: int          // ticks delivered to scheduler state
  var pending_ticks: int        // hardware timer ticks latched while swap_phase != "IDLE"
  var expected_ticks: int       // ghost variable: total hardware timer ticks arrived
  var dropped_ticks: int        // ticks lost (must remain 0)
  var switches: int             // context switches preserved across swaps
  var swap_phase: str           // "IDLE" | "SPILLED" | "VERIFYING"
  var pending_img: CellImage    // candidate incoming cell
  var spill: SpillFrame         // isolated state-transfer frame
  var verify_chk_ok: bool       // result of independent live-vs-spill checksum check
  var verify_inv_ok: bool       // result of incoming validate() + trap check
  var active_refs: int          // live in-flight capability references to current generation
  var retired_refs: int         // lingering capability references to previous generation
  var retired_mapped: bool      // whether previous generation's code page is still mapped
  var swaps_succeeded: int
  var swaps_rejected: int
  var traps_rolled_back: int
  var chk_rollbacks: int
  var cap_denials: int
  var proof_rejections: int
  var deferred_tick_events: int

  pure def compute_checksum(ticks: int, sw: int): int = ticks * 31 + sw * 7 + 17

  action init = all {
    active_version' = 1,
    active_schema' = EXPECTED_SCHEMA,
    active_proof_valid' = true,
    generation' = 0,
    total_ticks' = 0,
    pending_ticks' = 0,
    expected_ticks' = 0,
    dropped_ticks' = 0,
    switches' = 0,
    swap_phase' = "IDLE",
    pending_img' = IMG_V1,
    spill' = { active: false, from_gen: 0, from_version: 1, saved_ticks: 0, saved_switches: 0, saved_checksum: 17 },
    verify_chk_ok' = false,
    verify_inv_ok' = false,
    active_refs' = 0,
    retired_refs' = 0,
    retired_mapped' = false,
    swaps_succeeded' = 0,
    swaps_rejected' = 0,
    traps_rolled_back' = 0,
    chk_rollbacks' = 0,
    cap_denials' = 0,
    proof_rejections' = 0,
    deferred_tick_events' = 0,
  }

  // Hardware timer tick: CAN FIRE IN ANY SWAP PHASE ("IDLE", "SPILLED", or "VERIFYING")!
  // - When IDLE (and no backlog): delivered immediately to the live scheduler cell.
  // - When SPILLED or VERIFYING (IRQs masked during critical section): latched in
  //   hardware compare timer / pending_ticks queue and drained upon return to IDLE.
  action tick = all {
    pending_ticks < MAX_PENDING_TICKS,
    expected_ticks' = expected_ticks + 1,
    if (swap_phase == "IDLE" and pending_ticks == 0) {
      all {
        total_ticks' = total_ticks + 1,
        switches' = switches + (if (active_version == 1) 1 else (if (total_ticks % 2 == 0) 1 else 0)),
        pending_ticks' = 0,
        deferred_tick_events' = deferred_tick_events,
      }
    } else {
      all {
        total_ticks' = total_ticks,
        switches' = switches,
        pending_ticks' = pending_ticks + 1,
        deferred_tick_events' = deferred_tick_events + 1,
      }
    },
    active_version' = active_version,
    active_schema' = active_schema,
    active_proof_valid' = active_proof_valid,
    generation' = generation,
    dropped_ticks' = dropped_ticks,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    verify_chk_ok' = verify_chk_ok,
    verify_inv_ok' = verify_inv_ok,
    active_refs' = active_refs,
    retired_refs' = retired_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
    chk_rollbacks' = chk_rollbacks,
    cap_denials' = cap_denials,
    proof_rejections' = proof_rejections,
  }

  // Drain a deferred hardware timer tick once IRQs unmask in IDLE phase
  action drain_pending_tick = all {
    swap_phase == "IDLE",
    pending_ticks > 0,
    pending_ticks' = pending_ticks - 1,
    total_ticks' = total_ticks + 1,
    switches' = switches + (if (active_version == 1) 1 else (if (total_ticks % 2 == 0) 1 else 0)),
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    active_version' = active_version,
    active_schema' = active_schema,
    active_proof_valid' = active_proof_valid,
    generation' = generation,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    verify_chk_ok' = verify_chk_ok,
    verify_inv_ok' = verify_inv_ok,
    active_refs' = active_refs,
    retired_refs' = retired_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
    chk_rollbacks' = chk_rollbacks,
    cap_denials' = cap_denials,
    proof_rejections' = proof_rejections,
    deferred_tick_events' = deferred_tick_events,
  }

  action grant_cap = all {
    swap_phase == "IDLE",
    active_refs < MAX_CAP_REFS,
    active_refs' = active_refs + 1,
    active_version' = active_version,
    active_schema' = active_schema,
    active_proof_valid' = active_proof_valid,
    generation' = generation,
    total_ticks' = total_ticks,
    pending_ticks' = pending_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    verify_chk_ok' = verify_chk_ok,
    verify_inv_ok' = verify_inv_ok,
    retired_refs' = retired_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
    chk_rollbacks' = chk_rollbacks,
    cap_denials' = cap_denials,
    proof_rejections' = proof_rejections,
    deferred_tick_events' = deferred_tick_events,
  }

  action release_active_cap = all {
    active_refs > 0,
    active_refs' = active_refs - 1,
    active_version' = active_version,
    active_schema' = active_schema,
    active_proof_valid' = active_proof_valid,
    generation' = generation,
    total_ticks' = total_ticks,
    pending_ticks' = pending_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    verify_chk_ok' = verify_chk_ok,
    verify_inv_ok' = verify_inv_ok,
    retired_refs' = retired_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
    chk_rollbacks' = chk_rollbacks,
    cap_denials' = cap_denials,
    proof_rejections' = proof_rejections,
    deferred_tick_events' = deferred_tick_events,
  }

  action release_retired_cap = all {
    retired_refs > 0,
    retired_refs' = retired_refs - 1,
    active_version' = active_version,
    active_schema' = active_schema,
    active_proof_valid' = active_proof_valid,
    generation' = generation,
    total_ticks' = total_ticks,
    pending_ticks' = pending_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    verify_chk_ok' = verify_chk_ok,
    verify_inv_ok' = verify_inv_ok,
    active_refs' = active_refs,
    retired_mapped' = retired_mapped,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
    chk_rollbacks' = chk_rollbacks,
    cap_denials' = cap_denials,
    proof_rejections' = proof_rejections,
    deferred_tick_events' = deferred_tick_events,
  }

  action reclaim_retired_page = all {
    retired_mapped,
    retired_refs == 0,
    retired_mapped' = false,
    active_version' = active_version,
    active_schema' = active_schema,
    active_proof_valid' = active_proof_valid,
    generation' = generation,
    total_ticks' = total_ticks,
    pending_ticks' = pending_ticks,
    expected_ticks' = expected_ticks,
    dropped_ticks' = dropped_ticks,
    switches' = switches,
    swap_phase' = swap_phase,
    pending_img' = pending_img,
    spill' = spill,
    verify_chk_ok' = verify_chk_ok,
    verify_inv_ok' = verify_inv_ok,
    active_refs' = active_refs,
    retired_refs' = retired_refs,
    swaps_succeeded' = swaps_succeeded,
    swaps_rejected' = swaps_rejected,
    traps_rolled_back' = traps_rolled_back,
    chk_rollbacks' = chk_rollbacks,
    cap_denials' = cap_denials,
    proof_rejections' = proof_rejections,
    deferred_tick_events' = deferred_tick_events,
  }

  // Phase 1 ("IDLE" -> "SPILLED"): check CAP_HOTSWAP, ABI schema_hash, AND Z3 proof_valid
  action attempt_swap(cand: CellImage, caller_has_cap: bool): bool = all {
    swap_phase == "IDLE",
    pending_ticks == 0,
    not(retired_mapped),
    if (not(caller_has_cap)) {
      // Capability gate denial (err_code = 8)
      all {
        cap_denials' = cap_denials + 1,
        swaps_rejected' = swaps_rejected + 1,
        proof_rejections' = proof_rejections,
        swap_phase' = "IDLE",
        pending_img' = pending_img,
        spill' = spill,
        verify_chk_ok' = false,
        verify_inv_ok' = false,
        active_version' = active_version,
        active_schema' = active_schema,
        active_proof_valid' = active_proof_valid,
        generation' = generation,
        total_ticks' = total_ticks,
        pending_ticks' = pending_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        switches' = switches,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
        swaps_succeeded' = swaps_succeeded,
        traps_rolled_back' = traps_rolled_back,
        chk_rollbacks' = chk_rollbacks,
        deferred_tick_events' = deferred_tick_events,
      }
    } else if (cand.schema_hash != EXPECTED_SCHEMA) {
      // ABI schema_hash rejection (err_code = 3)
      all {
        swaps_rejected' = swaps_rejected + 1,
        cap_denials' = cap_denials,
        proof_rejections' = proof_rejections,
        swap_phase' = "IDLE",
        pending_img' = pending_img,
        spill' = spill,
        verify_chk_ok' = false,
        verify_inv_ok' = false,
        active_version' = active_version,
        active_schema' = active_schema,
        active_proof_valid' = active_proof_valid,
        generation' = generation,
        total_ticks' = total_ticks,
        pending_ticks' = pending_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        switches' = switches,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
        swaps_succeeded' = swaps_succeeded,
        traps_rolled_back' = traps_rolled_back,
        chk_rollbacks' = chk_rollbacks,
        deferred_tick_events' = deferred_tick_events,
      }
    } else if (not(cand.proof_valid)) {
      // Cryptographic Z3 proof-manifest gate rejection (err_code = 7)
      all {
        proof_rejections' = proof_rejections + 1,
        swaps_rejected' = swaps_rejected + 1,
        cap_denials' = cap_denials,
        swap_phase' = "IDLE",
        pending_img' = pending_img,
        spill' = spill,
        verify_chk_ok' = false,
        verify_inv_ok' = false,
        active_version' = active_version,
        active_schema' = active_schema,
        active_proof_valid' = active_proof_valid,
        generation' = generation,
        total_ticks' = total_ticks,
        pending_ticks' = pending_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        switches' = switches,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
        swaps_succeeded' = swaps_succeeded,
        traps_rolled_back' = traps_rolled_back,
        chk_rollbacks' = chk_rollbacks,
        deferred_tick_events' = deferred_tick_events,
      }
    } else {
      // Gates passed -> mask IRQs and spill live SchedState into isolated SpillFrame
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
        verify_chk_ok' = false,
        verify_inv_ok' = false,
        swaps_rejected' = swaps_rejected,
        cap_denials' = cap_denials,
        proof_rejections' = proof_rejections,
        active_version' = active_version,
        active_schema' = active_schema,
        active_proof_valid' = active_proof_valid,
        generation' = generation,
        total_ticks' = total_ticks,
        pending_ticks' = pending_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        switches' = switches,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
        swaps_succeeded' = swaps_succeeded,
        traps_rolled_back' = traps_rolled_back,
        chk_rollbacks' = chk_rollbacks,
        deferred_tick_events' = deferred_tick_events,
      }
    }
  }

  // Phase 2 ("SPILLED" -> "VERIFYING"): incoming validate() & independent checksum
  // Computes checksum over incoming cell's post-validate spill view (including reachable
  // corruption via IMG_CORRUPT_SPILL) and checks BOTH against live state's checksum AND
  // saved_checksum — never comparing an expression to itself!
  action verify_incoming = all {
    swap_phase == "SPILLED",
    spill.active,
    val observed_ticks = if (pending_img.corrupts_spill) spill.saved_ticks + 1 else spill.saved_ticks
    val post_chk = compute_checksum(observed_ticks, spill.saved_switches)
    val live_chk = compute_checksum(total_ticks, switches)
    all {
      swap_phase' = "VERIFYING",
      verify_chk_ok' = (post_chk == live_chk and post_chk == spill.saved_checksum),
      verify_inv_ok' = (pending_img.valid_inv and not(pending_img.traps_on_init)),
      active_version' = active_version,
      active_schema' = active_schema,
      active_proof_valid' = active_proof_valid,
      generation' = generation,
      total_ticks' = total_ticks,
      pending_ticks' = pending_ticks,
      expected_ticks' = expected_ticks,
      dropped_ticks' = dropped_ticks,
      switches' = switches,
      pending_img' = pending_img,
      spill' = spill,
      active_refs' = active_refs,
      retired_refs' = retired_refs,
      retired_mapped' = retired_mapped,
      swaps_succeeded' = swaps_succeeded,
      swaps_rejected' = swaps_rejected,
      traps_rolled_back' = traps_rolled_back,
      chk_rollbacks' = chk_rollbacks,
      cap_denials' = cap_denials,
      proof_rejections' = proof_rejections,
      deferred_tick_events' = deferred_tick_events,
    }
  }

  // Phase 3 ("VERIFYING" -> "IDLE"): atomic commit OR atomic rollback!
  // Any hardware timer ticks latched during SPILLED/VERIFYING stay in pending_ticks
  // to be drained immediately upon return to IDLE.
  action commit_or_rollback = all {
    swap_phase == "VERIFYING",
    spill.active,
    if (not(verify_inv_ok) or not(verify_chk_ok)) {
      all {
        active_version' = spill.from_version,
        active_schema' = EXPECTED_SCHEMA,
        active_proof_valid' = true,
        generation' = spill.from_gen,
        total_ticks' = spill.saved_ticks,
        switches' = spill.saved_switches,
        swap_phase' = "IDLE",
        spill' = { active: false, from_gen: 0, from_version: spill.from_version, saved_ticks: 0, saved_switches: 0, saved_checksum: 0 },
        verify_chk_ok' = false,
        verify_inv_ok' = false,
        traps_rolled_back' = traps_rolled_back + (if (not(verify_inv_ok)) 1 else 0),
        chk_rollbacks' = chk_rollbacks + (if (not(verify_chk_ok)) 1 else 0),
        swaps_rejected' = swaps_rejected + 1,
        swaps_succeeded' = swaps_succeeded,
        pending_ticks' = pending_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        pending_img' = pending_img,
        active_refs' = active_refs,
        retired_refs' = retired_refs,
        retired_mapped' = retired_mapped,
        cap_denials' = cap_denials,
        proof_rejections' = proof_rejections,
        deferred_tick_events' = deferred_tick_events,
      }
    } else {
      all {
        active_version' = pending_img.version,
        active_schema' = pending_img.schema_hash,
        active_proof_valid' = pending_img.proof_valid,
        generation' = generation + 1,
        total_ticks' = spill.saved_ticks,
        switches' = spill.saved_switches,
        swap_phase' = "IDLE",
        spill' = { active: false, from_gen: 0, from_version: pending_img.version, saved_ticks: 0, saved_switches: 0, saved_checksum: 0 },
        verify_chk_ok' = false,
        verify_inv_ok' = false,
        retired_refs' = active_refs,
        retired_mapped' = (active_refs > 0),
        active_refs' = 0,
        swaps_succeeded' = swaps_succeeded + 1,
        swaps_rejected' = swaps_rejected,
        traps_rolled_back' = traps_rolled_back,
        chk_rollbacks' = chk_rollbacks,
        pending_ticks' = pending_ticks,
        expected_ticks' = expected_ticks,
        dropped_ticks' = dropped_ticks,
        pending_img' = pending_img,
        cap_denials' = cap_denials,
        proof_rejections' = proof_rejections,
        deferred_tick_events' = deferred_tick_events,
      }
    }
  }

  action step = any {
    tick,
    drain_pending_tick,
    grant_cap,
    release_active_cap,
    release_retired_cap,
    reclaim_retired_page,
    attempt_swap(if (active_version == 1) IMG_V2 else IMG_V1, true),
    attempt_swap(if (active_version == 1) IMG_V2 else IMG_V1, false),
    attempt_swap(IMG_BAD_SCHEMA, true),
    attempt_swap(IMG_ABI_BAD, true),
    attempt_swap(IMG_TRAPPING, true),
    attempt_swap(IMG_CORRUPT_SPILL, true),
    verify_incoming,
    commit_or_rollback,
  }

  // ======================== SAFETY INVARIANTS ========================

  // 1. Every hardware timer tick (whether arrived in IDLE, SPILLED, or VERIFYING)
  //    is either already delivered to total_ticks or latched in pending_ticks!
  val inv_zero_dropped_ticks: bool =
    dropped_ticks == 0 and (total_ticks + pending_ticks == expected_ticks)

  // 2. Active scheduler cell ALWAYS has matching schema_hash, passing Z3 proof
  //    attestation, and a valid verified policy version (never bad/abi-bad/corrupt!)
  val inv_schema_and_proof: bool =
    active_schema == EXPECTED_SCHEMA and
    active_proof_valid and
    (active_version == 1 or active_version == 2)

  // 3. Safe capability reference counting: never unmap a retired cell page while refs remain
  val inv_cap_refcount_safe: bool =
    active_refs >= 0 and retired_refs >= 0 and (retired_refs > 0 implies retired_mapped)

  // 4. Spill-buffer integrity: while SPILLED or VERIFYING, spill matches live state
  val inv_spill_integrity: bool =
    (swap_phase == "SPILLED" or swap_phase == "VERIFYING") implies (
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
    inv_schema_and_proof,
    inv_cap_refcount_safe,
    inv_spill_integrity,
    inv_generation_monotonic,
  }

  // ======================== SCENARIO TESTS ========================

  run tickDuringSwapAndGatesTest = {
    init
      .then(grant_cap)
      .then(tick)
      .then(tick)
      // 1. Unauthorized caller without CAP_HOTSWAP -> rejected
      .then(attempt_swap(IMG_V2, false))
      .expect(cap_denials == 1 and active_version == 1 and generation == 0)
      // 2. Incompatible schema_hash -> rejected
      .then(attempt_swap(IMG_BAD_SCHEMA, true))
      .expect(swaps_rejected == 2 and active_version == 1)
      // 3. ABI-compatible malicious cell (matching schema_hash, proof_valid=false) -> rejected
      .then(attempt_swap(IMG_ABI_BAD, true))
      .expect(proof_rejections == 1 and swaps_rejected == 3 and active_version == 1)
      // 4. Corrupt-spill cell -> reaches VERIFYING, checksum mismatch detected, rolls back
      //    EVEN WHILE a hardware timer tick arrives during SPILLED and VERIFYING!
      .then(attempt_swap(IMG_CORRUPT_SPILL, true))
      .then(tick)
      .then(verify_incoming)
      .then(tick)
      .then(commit_or_rollback)
      .expect(chk_rollbacks == 1 and active_version == 1 and pending_ticks == 2 and deferred_tick_events == 2)
      .then(drain_pending_tick)
      .then(drain_pending_tick)
      .expect(total_ticks == 4 and expected_ticks == 4 and pending_ticks == 0 and all_invariants)
      // 5. Valid v1 -> v2 swap with a tick arriving mid-swap + live cap ref
      .then(attempt_swap(IMG_V2, true))
      .then(tick)
      .then(verify_incoming)
      .then(commit_or_rollback)
      .expect(active_version == 2 and generation == 1 and retired_mapped and retired_refs == 1 and pending_ticks == 1)
      .then(drain_pending_tick)
      .then(release_retired_cap)
      .then(reclaim_retired_page)
      .expect(not(retired_mapped) and total_ticks == 5 and expected_ticks == 5 and all_invariants)
  }

  run trapRollbackAndDoubleSwapTest = {
    init
      .then(tick)
      .then(attempt_swap(IMG_TRAPPING, true))
      .then(tick)
      .then(verify_incoming)
      .then(commit_or_rollback)
      .expect(traps_rolled_back == 1 and active_version == 1 and pending_ticks == 1)
      .then(drain_pending_tick)
      .expect(total_ticks == 2 and expected_ticks == 2)
      .then(attempt_swap(IMG_V2, true))
      .then(verify_incoming)
      .then(commit_or_rollback)
      .expect(active_version == 2 and generation == 1)
      .then(tick)
      .then(attempt_swap(IMG_V1, true))
      .then(verify_incoming)
      .then(commit_or_rollback)
      .expect(active_version == 1 and generation == 2 and total_ticks == 3 and all_invariants)
  }
}
