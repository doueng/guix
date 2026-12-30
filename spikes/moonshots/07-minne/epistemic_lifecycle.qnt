// MINNE Epistemic Lifecycle & Anti-Hallucination Provenance Quarantine Protocol (Quint)
//
// Models the stateful protocol separating untrusted LLM extractions ("slop quarantine")
// from cryptographically verified Xanadu claims, exclusive-slot supersession, source-document
// drift invalidation, exact-slice offset re-anchoring, and explicit human approval.
//
// NOTE on scope:
//   - This spec models EXCLUSIVE-SLOT contention (claims that mutate a single active belief slot).
//     Compatible coexisting claims under the same topic are modeled via explicit `contradicts` /
//     `supersedes` relations in `minne_proto.py` rather than forced single-slot eviction.
//   - `quint run` performs randomized trace simulation (NOT a formal proof). Bounded symbolic
//     model checking requires `quint verify` (Apalache) up to `--max-steps`.
//
// AUDIT FIX (M5): Previously, `promote_quarantined` only checked whether a grounded claim was
// currently `active`. After `mutate_source_doc` marked a grounded claim `drifted`, an LLM claim
// could take over that slot in 4 steps without human approval. Fixed by forbidding automatic
// promotion into ANY slot that has EVER held a grounded claim (active, superseded, OR drifted)
// unless an explicit `human_approve_quarantined` transition occurs.

module epistemic_lifecycle {
  type Slot = str
  type ClaimId = int
  type DocId = str

  // Provenance tiers:
  //   "measured"       - direct tool/telemetry/sensor output
  //   "human_authored" - user's own docs/notes/highlights
  //   "llm_extracted"  - local/cloud LLM extraction (starts QUARANTINED!)
  type Tier = str

  // Status lifecycle:
  //   "quarantined" -> "active" (automatic ONLY if xanadu_ok AND slot never grounded;
  //                              or via explicit human_approve_quarantined if xanadu_ok)
  //   "active"      -> "superseded" (when newer claim replaces exclusive slot)
  //   "active"      -> "drifted" (immediately when source doc hash mutates)
  //   "drifted"     -> "active" (only via reanchor_drifted when grounded claim matches new doc hash)
  //   "quarantined" -> "rejected" (failed Xanadu span or blocked by grounded-slot authority)
  type Status = str

  type Claim = {
    id: ClaimId,
    slot: Slot,
    doc: DocId,
    doc_hash: int,
    tier: Tier,
    status: Status,
    xanadu_ok: bool,
    approved_by_human: bool,
    valid_from: int,
    valid_to: int,   // 9999 = TS_OPEN
    tx_from: int,
    tx_to: int       // 9999 = TS_OPEN
  }

  pure val TS_OPEN: int = 9999
  pure val SLOTS: Set[Slot] = Set("m1-memory", "terminal-mux", "agent-rollover")
  pure val DOCS: Set[DocId] = Set("obs", "perf", "mmap")

  var clock: int
  var next_id: int
  var doc_hashes: DocId -> int
  var claims: Set[Claim]

  action init = all {
    clock' = 1,
    next_id' = 1,
    doc_hashes' = Map("obs" -> 100, "perf" -> 200, "mmap" -> 300),
    claims' = Set()
  }

  // 1. Ingest a measured or human-authored claim with live Xanadu hash verification.
  //    Automatically supersedes any currently open claim in the same exclusive slot.
  action ingest_grounded(slot: Slot, doc: DocId, tier: Tier): bool = all {
    slot.in(SLOTS),
    doc.in(DOCS),
    tier.in(Set("measured", "human_authored")),
    clock < 9000,
    val h = doc_hashes.get(doc)
    val t = clock
    val updated = claims.map(c =>
      if (c.slot == slot and c.status == "active") {
        { ...c, status: "superseded", valid_to: t, tx_to: t }
      } else c
    )
    val fresh: Claim = {
      id: next_id, slot: slot, doc: doc, doc_hash: h, tier: tier,
      status: "active", xanadu_ok: true, approved_by_human: true,
      valid_from: t, valid_to: TS_OPEN, tx_from: t, tx_to: TS_OPEN
    }
    all {
      claims' = updated.union(Set(fresh)),
      clock' = clock + 1,
      next_id' = next_id + 1,
      doc_hashes' = doc_hashes
    }
  }

  // 2. LLM proposes an extracted claim -> MUST enter "quarantined", NEVER "active" directly!
  action llm_propose(slot: Slot, doc: DocId, span_valid: bool): bool = all {
    slot.in(SLOTS),
    doc.in(DOCS),
    clock < 9000,
    val h = if (span_valid) doc_hashes.get(doc) else 999999
    val fresh: Claim = {
      id: next_id, slot: slot, doc: doc, doc_hash: h, tier: "llm_extracted",
      status: "quarantined", xanadu_ok: span_valid, approved_by_human: false,
      valid_from: clock, valid_to: TS_OPEN, tx_from: clock, tx_to: TS_OPEN
    }
    all {
      claims' = claims.union(Set(fresh)),
      clock' = clock + 1,
      next_id' = next_id + 1,
      doc_hashes' = doc_hashes
    }
  }

  // 3. Automatic promotion of a quarantined LLM claim:
  //    ONLY allowed if (a) Xanadu byte-span hash matches live disk AND
  //    (b) NO grounded ("measured"/"human_authored") claim has EVER existed in this slot
  //    (even if currently "drifted" or "superseded"!). Otherwise rejected without takeover.
  action promote_quarantined(cid: ClaimId): bool = {
    val matching = claims.filter(c => c.id == cid and c.status == "quarantined")
    all {
      matching.size() == 1,
      clock < 9000,
      nondet target = matching.oneOf()
      val hash_matches = target.xanadu_ok and target.doc_hash == doc_hashes.get(target.doc)
      val slot_ever_grounded = claims.exists(c =>
        c.slot == target.slot and c.tier != "llm_extracted"
      )
      if (hash_matches and not(slot_ever_grounded)) {
        val t = clock
        val updated = claims.map(c =>
          if (c.id == target.id) {
            { ...c, status: "active", valid_from: t, tx_from: t }
          } else if (c.slot == target.slot and c.status == "active") {
            { ...c, status: "superseded", valid_to: t, tx_to: t }
          } else c
        )
        all {
          claims' = updated,
          clock' = clock + 1,
          next_id' = next_id,
          doc_hashes' = doc_hashes
        }
      } else {
        // Reject hallucinated or unauthorized takeover of a grounded slot!
        val updated = claims.map(c =>
          if (c.id == target.id) { ...c, status: "rejected", tx_to: clock } else c
        )
        all {
          claims' = updated,
          clock' = clock + 1,
          next_id' = next_id,
          doc_hashes' = doc_hashes
        }
      }
    }
  }

  // 4. Explicit human approval of a quarantined LLM claim (the ONLY path that allows an
  //    LLM-extracted claim into a slot that ever held a grounded claim). Still requires
  //    live Xanadu span hash match on disk.
  action human_approve_quarantined(cid: ClaimId): bool = {
    val matching = claims.filter(c => c.id == cid and c.status == "quarantined")
    all {
      matching.size() == 1,
      clock < 9000,
      nondet target = matching.oneOf()
      val hash_matches = target.xanadu_ok and target.doc_hash == doc_hashes.get(target.doc)
      if (hash_matches) {
        val t = clock
        val updated = claims.map(c =>
          if (c.id == target.id) {
            { ...c, status: "active", approved_by_human: true, valid_from: t, tx_from: t }
          } else if (c.slot == target.slot and c.status == "active") {
            { ...c, status: "superseded", valid_to: t, tx_to: t }
          } else c
        )
        all {
          claims' = updated,
          clock' = clock + 1,
          next_id' = next_id,
          doc_hashes' = doc_hashes
        }
      } else {
        val updated = claims.map(c =>
          if (c.id == target.id) { ...c, status: "rejected", tx_to: clock } else c
        )
        all {
          claims' = updated,
          clock' = clock + 1,
          next_id' = next_id,
          doc_hashes' = doc_hashes
        }
      }
    }
  }

  // 5. Underlying source file mutates on disk -> all active claims citing old hash become "drifted"!
  action mutate_source_doc(doc: DocId): bool = all {
    doc.in(DOCS),
    clock < 9000,
    val new_hash = doc_hashes.get(doc) + 1
    val updated = claims.map(c =>
      if (c.doc == doc and c.status == "active" and c.doc_hash != new_hash) {
        { ...c, status: "drifted", tx_to: clock }
      } else c
    )
    all {
      doc_hashes' = doc_hashes.set(doc, new_hash),
      claims' = updated,
      clock' = clock + 1,
      next_id' = next_id
    }
  }

  // 6. Exact-slice offset-shift re-anchoring of a drifted grounded claim onto the current live hash
  //    (only if no other claim is currently active in that slot).
  action reanchor_drifted(cid: ClaimId): bool = {
    val matching = claims.filter(c =>
      c.id == cid and c.status == "drifted" and c.tier != "llm_extracted"
    )
    all {
      matching.size() == 1,
      clock < 9000,
      nondet target = matching.oneOf()
      all {
        not(claims.exists(c => c.slot == target.slot and c.status == "active")),
        val t = clock
        val updated = claims.map(c =>
          if (c.id == target.id) {
            { ...c, status: "active", doc_hash: doc_hashes.get(target.doc), tx_from: t, tx_to: TS_OPEN }
          } else c
        )
        all {
          claims' = updated,
          clock' = clock + 1,
          next_id' = next_id,
          doc_hashes' = doc_hashes
        }
      }
    }
  }

  action step = any {
    nondet s = SLOTS.oneOf()
    nondet d = DOCS.oneOf()
    nondet t = Set("measured", "human_authored").oneOf()
    ingest_grounded(s, d, t),

    nondet s = SLOTS.oneOf()
    nondet d = DOCS.oneOf()
    nondet ok = Set(true, false).oneOf()
    llm_propose(s, d, ok),

    nondet c = claims.oneOf()
    promote_quarantined(c.id),

    nondet c = claims.oneOf()
    human_approve_quarantined(c.id),

    nondet d = DOCS.oneOf()
    mutate_source_doc(d),

    nondet c = claims.oneOf()
    reanchor_drifted(c.id)
  }

  // ========================================================================
  // SAFETY INVARIANTS
  // ========================================================================

  // Inv 1: At most ONE active claim per exclusive epistemic slot (zero contradiction overlap).
  val inv_unique_active_per_slot = SLOTS.forall(s =>
    claims.filter(c => c.slot == s and c.status == "active").size() <= 1
  )

  // Inv 2: Every active claim is cryptographically verified against the CURRENT live doc hash
  //        (zero unverified LLM hallucinations, zero stale drifted citations!).
  val inv_active_always_xanadu_live = claims.forall(c =>
    c.status == "active" implies (c.xanadu_ok and c.doc_hash == doc_hashes.get(c.doc))
  )

  // Inv 3: Every claim preserves well-formed bitemporal bounds (valid_from <= valid_to, tx_from <= tx_to).
  val inv_bitemporal_well_formed = claims.forall(c =>
    c.valid_from <= c.valid_to and c.tx_from <= c.tx_to
  )

  // Inv 4 (STRENGTHENED): An unapproved LLM-extracted claim NEVER becomes active in ANY slot
  //        that has EVER held a grounded (measured/human_authored) claim — even after that
  //        grounded claim drifted or was superseded! Only explicit human_approve_quarantined
  //        sets approved_by_human = true.
  val inv_no_llm_slop_takeover = claims.forall(c =>
    (c.status == "active" and c.tier == "llm_extracted" and not(c.approved_by_human)) implies
      not(claims.exists(g => g.slot == c.slot and g.tier != "llm_extracted"))
  )

  // Inv 5: No rejected or unverified claim ever becomes active.
  val inv_no_unverified_llm = claims.forall(c =>
    (c.status == "active" and c.tier == "llm_extracted") implies c.xanadu_ok
  )

  val inv_all = and {
    inv_unique_active_per_slot,
    inv_active_always_xanadu_live,
    inv_bitemporal_well_formed,
    inv_no_llm_slop_takeover,
    inv_no_unverified_llm
  }
}
